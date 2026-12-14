package com.databricks.dicer.assigner

import java.net.URI
import java.util.UUID

import scala.collection.Seq
import scala.concurrent.Future
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

import com.databricks.caching.util.EtcdClient
import com.databricks.caching.util.EtcdClient.{
  DeleteResponse,
  NamespaceReadResponse,
  Version,
  VersionedValue,
  WriteResponse
}
import com.databricks.caching.util.Pipeline
import com.databricks.caching.util.Pipeline.InlinePipelineExecutor
import com.google.protobuf.ByteString
import com.databricks.dicer.assigner.EtcdAssignerMembershipStore.AssignerMembershipSnapshot
import io.grpc.Status

/**
 * An etcd-backed store for tracking assigner membership. Each row contains the assigner's UUID
 * and URI as the key and an empty value. Row modifications (creations, updates, deletions) are
 * all conditioned on the row's version.
 */
final class EtcdAssignerMembershipStore private (client: EtcdClient) {

  /**
   * Attempts one write at the supplied `version`. Successfully creates a row when
   * `previousVersionOpt` is None and the row does not yet exist, or successfully replaces
   * the row when `previousVersionOpt` is Some and the row exists and matches the supplied version
   * exactly. `version` must exceed the supplied predecessor, or `Version.MIN` for a creation.
   *
   * Returns the client's complete response, including the current row version and namespace
   * watermark on OCC failure. See [`EtcdClient.write`] for more details on potential outcomes.
   */
  @throws[IllegalArgumentException](
    "via the future if version does not exceed the predecessor, or Version.MIN for a creation"
  )
  def write(
      assignerInfo: AssignerInfo,
      version: Version,
      previousVersionOpt: Option[Version]): Future[WriteResponse] =
    Try {
      val lowerBound: Version = previousVersionOpt.getOrElse(Version.MIN)
      require(version > lowerBound, s"Version $version must exceed $lowerBound")
      client.write(
        encodeKey(assignerInfo),
        version,
        // The value is empty as we are only interested in the row's key and version.
        ByteString.EMPTY,
        previousVersionOpt
      )
    } match {
      case Success(response: Future[WriteResponse]) => response
      case Failure(exception: Throwable) => Future.failed(exception)
    }

  /**
   * Attempts one deletion that succeeds only if the row's current version is exactly
   * `expectedVersion`. Returns the client's complete response: an absent row and a row at another
   * version are reported separately, and a conflicting row is preserved with its current version.
   * Client errors fail the returned future. This method never retries against a different version.
   */
  def delete(assignerInfo: AssignerInfo, expectedVersion: Version): Future[DeleteResponse] =
    Try {
      client.delete(encodeKey(assignerInfo), expectedVersion)
    } match {
      case Success(response: Future[DeleteResponse]) => response
      case Failure(exception: Throwable) => Future.failed(exception)
    }

  /**
   * Reads every membership row in the namespace in one request. The returned revision defines an
   * ordering among snapshots from the same store history; see [[EtcdClient.NamespaceReadResponse]].
   *
   * Malformed keys or rows with other than one value fail the future with DATA_LOSS rather than
   * returning a partial view. Only this store writes membership rows, so such a row indicates
   * corruption that a partial view would hide.
   */
  def readMemberships(): Future[AssignerMembershipSnapshot] =
    Try {
      client.readNamespace()
    } match {
      case Success(response: Future[NamespaceReadResponse]) =>
        // The namespace is small, and decoding is stateless and nonblocking.
        Pipeline
          .fromFuture(response)
          .map(decodeSnapshot)(InlinePipelineExecutor)
          .toFuture
      case Failure(exception: Throwable) => Future.failed(exception)
    }

  /** Encodes UUID and URI as `uuid/uri`; EtcdClient escapes separators in physical keys. */
  private def encodeKey(assignerInfo: AssignerInfo): String =
    s"${assignerInfo.uuid}/${assignerInfo.uri}"

  /**
   * Inverts [[encodeKey]]. The UUID contains no `/`, so the first separator splits the key even
   * though URIs contain `/` themselves. Malformed keys fail with DATA_LOSS.
   */
  private def decodeKey(key: String): AssignerInfo = {
    val separatorIndex: Int = key.indexOf('/')
    try {
      require(separatorIndex >= 0, "missing separator")
      val uuid: UUID = UUID.fromString(key.substring(0, separatorIndex))
      val uri: URI = new URI(key.substring(separatorIndex + 1))
      AssignerInfo(uuid, uri)
    } catch {
      case NonFatal(ex) =>
        throw Status.DATA_LOSS
          .withDescription(s"Malformed assigner membership key: $key")
          .withCause(ex)
          .asException()
    }
  }

  /** Decodes a namespace snapshot into memberships keyed by identity; see [[readMemberships]]. */
  private def decodeSnapshot(response: NamespaceReadResponse): AssignerMembershipSnapshot = {
    val memberships: Map[AssignerInfo, Version] = response.values.map {
      entry: (String, Seq[VersionedValue]) =>
        val (key, values): (String, Seq[VersionedValue]) = entry
        val version: Version = values match {
          case Seq(value) => value.version
          case _ =>
            throw Status.DATA_LOSS
              .withDescription(s"Assigner membership key has ${values.size} values: $key")
              .asException()
        }
        decodeKey(key) -> version
    }
    AssignerMembershipSnapshot(response.revision, memberships)
  }
}

object EtcdAssignerMembershipStore {

  /**
   * Membership rows read at a single namespace revision.
   *
   * @param revision The etcd revision of the snapshot; see [[EtcdClient.NamespaceReadResponse]].
   * @param memberships The row version of each assigner present at `revision`.
   */
  case class AssignerMembershipSnapshot(revision: Long, memberships: Map[AssignerInfo, Version])

  /** Creates a stateless store using the client's namespace. */
  def create(client: EtcdClient): EtcdAssignerMembershipStore =
    new EtcdAssignerMembershipStore(client)
}
