package com.databricks.dicer.client

import java.net.URI

import io.grpc.ChannelCredentials
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder

import com.databricks.api.proto.dicer.common.AssignmentServiceGrpc
import com.databricks.api.proto.dicer.common.AssignmentServiceGrpc.AssignmentServiceStub
import java.util.UUID

import com.databricks.caching.util.StatusOr
import com.databricks.dicer.common.WatchServerHelper
import com.databricks.dicer.external.Target

/**
 * Manages the creation of watch stubs for watching assignments.
 *
 * @note The config's `watchFromDataPlane`, `sourceIpOpt` and `disableMaxNumConcurrentRequests` are
 * unused but match the internal implementation signature for compatibility.
 */
class WatchStubManager private[dicer] (config: WatchStubManagerConfig) {

  /**
   * The default channel to use for watching assignments.
   * It is bound to the config's watch address provided when the class is instantiated.
   */
  private val defaultGrpcChannel: ManagedChannel = createGrpcChannel(config.watchAddress.address)

  /**
   * Creates a watch stub for watching assignments.
   *
   * @param redirectAddressOpt The address of the redirect target to create a watch stub for.
   *                           If not provided, returns a stub bound to the config's watch address.
   * @param target             Unused; present only for signature parity with the internal
   *                           implementation.
   * @param clientIdOpt        Unused; present only for signature parity with the internal
   *                           implementation.
   */
  private[dicer] def createWatchStub(
      redirectAddressOpt: Option[URI],
      target: Target,
      clientIdOpt: Option[UUID]): AssignmentServiceStub = {
    val channel: ManagedChannel = redirectAddressOpt match {
      case None => defaultGrpcChannel
      case Some(redirectAddress: URI) =>
        createGrpcChannel(redirectAddress.toString)
    }
    AssignmentServiceGrpc.stub(channel)
  }

  /** The address this manager's default stub connects to. */
  private[client] def watchAddress: WatchAddress = config.watchAddress

  /**
   * Corrects the address if it was created without a scheme. For example, if the original string
   * address was "localhost:8080", then this method interprets it as "http://localhost:8080"
   * to avoid URI parsing issues (such as "localhost" being treated as the scheme).
   */
  private def normalizeAddress(address: String): URI = {
    val normalizedAddress: String =
      if (address.contains("://")) address else "http://" + address
    new URI(normalizedAddress)
  }

  /** Creates a gRPC channel that's bound to the provided `address`. */
  private def createGrpcChannel(address: String): ManagedChannel = {
    ClientMetrics.incrementWatchChannelsCreated(config.clientName)
    val correctedUri: URI = normalizeAddress(address)

    // Use gRPC's transport-independent TLS API.
    val credentials: ChannelCredentials = config.tlsOptionsOpt match {
      case Some(tlsOptions) => tlsOptions.channelCredentials()
      case None => InsecureChannelCredentials.create()
    }

    // Create a channel builder bound to the corrected address.
    val channelBuilder: ManagedChannelBuilder[_] =
      Grpc
        .newChannelBuilderForAddress(correctedUri.getHost, correctedUri.getPort, credentials)
        .maxInboundMessageSize(WatchServerHelper.MAX_WATCH_MESSAGE_CONTENT_LENGTH_BYTES)
    // Note: Connect timeout is not configurable in gRPC's transport-independent API.
    // Connection establishment uses OS-level TCP defaults (typically 20-120 seconds depending
    // on the OS). This is by design to maintain transport independence. The RPC-level deadline
    // (WATCH_RPC_TIMEOUT) provides fail-fast behavior by timing out the entire call including
    // connection establishment, so clients will fail fast and retry if the server is unreachable.

    channelBuilder.build()
  }
}
