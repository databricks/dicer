package com.databricks.dicer.client.testing

import com.databricks.caching.util.TestUtils
import com.databricks.caching.util.ExecutorUtil
import com.databricks.dicer.client.{ClerkImpl, RetryTokenImpl, TestClientUtils, WatchAddress}
import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.common.{
  Assignment,
  ClerkCheckInvariantsRequestP,
  ClerkGetAllStubsForKeyRequestP,
  ClerkGetAllStubsForKeyResponseP,
  ClerkGetNextStubForKeyRequestP,
  ClerkGetNextStubForKeyResponseP,
  ClerkGetStubForKeyRequestP,
  ClerkGetStubForKeyResponseP,
  ClerkGetStubForKeyTwoLevelRequestP,
  ClerkGetStubForKeyTwoLevelResponseP,
  ClerkReadyRequestP,
  ClerkReadyResponseP,
  ClerkSampleStubForKeyRequestP,
  ClerkSampleStubForKeyResponseP,
  CreateClerkRequestP,
  CreateClerkResponseP,
  CreateCrossClusterClerkRequestP,
  CreateCrossClusterClerkResponseP,
  CreateMultiNicClerkRequestP,
  CreateMultiNicClerkResponseP,
  Generation,
  GetClerkDebugNameRequestP,
  GetClerkDebugNameResponseP,
  GetClerkLatestGenerationRequestP,
  GetClerkLatestGenerationResponseP,
  StopClerkRequestP
}
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.friend.external.TwoLevelShardingClerkAccessor
import com.databricks.dicer.external.{
  AppTarget,
  Clerk,
  ClerkConf,
  KubernetesTarget,
  ResourceAddress,
  SliceKey,
  Target
}
import scala.concurrent.duration.Duration
import scala.concurrent.{ExecutionContext, Future}
import scala.collection.mutable
import java.net.URI

import com.databricks.dicer.common.ClerkSampleStubForKeyResponseP.ResultEntry

object ClerkHarness {

  /**
   * Disables every client feature rollout, as Rust Clerks created with no force-enabled features
   * do, so that a Clerk's behavior does not depend on the process-wide rollout flags.
   */
  private val ALL_FEATURES_DISABLED: DicerClientFeatureRolloutFlag =
    new DicerClientFeatureRolloutFlag {
      override def isEnabled(flagName: String, target: Target): Boolean = false
    }

  /**
   * Creates a Clerk in `language` for `target` that watches the Slicelet serving plain HTTP on
   * localhost:`sliceletPort`, as Slicelets from [[SliceletHarness.create]] do. Clerks in every
   * language use the same configuration, so a test can run unchanged against each language.
   *
   * The returned harness owns everything it needs, including the subprocess that hosts a Rust
   * Clerk, and releases it on [[ClerkHarness.close]].
   *
   * REQUIRES: For [[ClientLanguage.Rust]], the test's runfiles include
   * `//dicer/rust/testing/test_harness_server/clerk_test_harness`.
   */
  def create(language: ClientLanguage, target: Target, sliceletPort: Int): ClerkHarness = {
    language match {
      case ClientLanguage.Scala =>
        // This conf disables watch rate limiting by default, as the Rust branch does explicitly.
        val clerkConf: ClerkConf = TestClientUtils.createTestClerkConf(
          sliceletPort,
          clientTlsFilePathsOpt = None,
          featureRolloutFlagOpt = Some(ALL_FEATURES_DISABLED)
        )
        // Armeria assumes HTTPS when the address has no scheme, but Slicelet harnesses serve plain
        // HTTP.
        val watchAddress: WatchAddress = WatchAddress.fromAddress(s"http://localhost:$sliceletPort")
        val clerk = new Clerk[ResourceAddress](
          ClerkImpl.create(
            clerkConf,
            target,
            watchAddress,
            stubFactory = { resourceAddress: ResourceAddress =>
              resourceAddress
            },
            sourceIpOpt = None
          )
        )
        ScalaClerkHarness.create(clerk)

    }
  }

  /**
   * Computes the expected target identifier used by a Clerk internally (for sending requests and
   * metrics labeling).
   *
   * This is necessary because the Clerk public API only supports creating a [[Clerk]] with a
   * [[Target]] without a cluster URI. The cluster URI is best-effort picked up from the LOCATION
   * environment variable during the Clerk's creation process to form a fully-qualified target and
   * the fully-qualified target is used for metrics labeling internally.
   *
   * @param target The target used to create the Clerk.
   * @param clusterUriOpt The cluster URI from the location config, if provided.
   */
  def computeExpectedTargetIdentifier(target: Target, clusterUriOpt: Option[URI]): Target = {
    target match {
      case _: AppTarget => target
      case _: KubernetesTarget =>
        clusterUriOpt match {
          case Some(uri) => Target.createKubernetesTarget(uri, target.name)
          case None => target
        }
    }
  }
}

/**
 * A wrapper around a [[Clerk]] to provide a common interface to both the Scala version (running
 * in the main test process) or the Rust version (running in a subprocess).
 *
 * This allows the same test suite to be run against both implementations.
 */
trait ClerkHarness extends AutoCloseable {

  /** See [[Clerk.ready]]. */
  def ready: Future[Unit]

  /** See [[Clerk.getStubForKey]]. */
  def getStubForKey(key: SliceKey): Option[ResourceAddress]

  /** See [[Clerk.getAllStubsForKey]]. */
  def getAllStubsForKey(key: SliceKey): Seq[ResourceAddress]

  /**
   * Two-level sharding variant of [[getStubForKey]]. See
   * [[com.databricks.dicer.friend.external.TwoLevelShardingClerkAccessor.getStubForKey]].
   */
  def getStubForKey(primaryKey: SliceKey, secondaryKey: SliceKey): Option[ResourceAddress]

  /**
   * See [[com.databricks.dicer.client.ClerkImpl.getNextStubForKey]]. Returns `None` when the Clerk
   * has no assignment.
   */
  def getNextStubForKey(
      key: SliceKey,
      tokenOpt: Option[RetryTokenImpl]): Option[(ResourceAddress, RetryTokenImpl)]

  /** See [[ClerkImpl.forTest.checkInvariants]]. */
  def checkInvariants(): Unit

  /**
   * Samples `getStubForKey` multiple times and returns a map of results.
   *
   * This method exists because the Rust Clerk runs in a subprocess, and each `getStubForKey` call
   * requires an RPC round-trip. For tests that need samples, the per-call RPC adds significant
   * overhead.
   *
   * @param key The slice key to look up.
   * @param sampleCount The number of times to sample.
   * @return A map from resource address to hit count.
   */
  def sampleStubForKey(key: SliceKey, sampleCount: Int): Map[ResourceAddress, Int]

  /**
   * Stops the Clerk (see [[Clerk.forTest.stop]]) and releases every resource the harness owns, such
   * as the subprocess that hosts a Rust Clerk. Call at most once, and call no other method
   * afterwards.
   */
  override def close(): Unit

  /** Same as [[close]]. */
  @deprecated("Use close, which also releases the resources the harness owns.", since = "")
  final def stop(): Unit = close()

  /** Gets the debug name for the Clerk. */
  def getDebugName: String

  /** Returns the generation of the latest assignment known to the Clerk. */
  def getLatestGenerationOpt: Option[Generation]
}

/**
 * The [[ClerkHarness]] that exercises the Scala [[Clerk]] implementation.
 *
 * @param clerk The Scala Clerk instance.
 */
class ScalaClerkHarness private (clerk: Clerk[ResourceAddress]) extends ClerkHarness {

  override def ready: Future[Unit] = clerk.ready

  override def getStubForKey(key: SliceKey): Option[ResourceAddress] = clerk.getStubForKey(key)

  override def getAllStubsForKey(key: SliceKey): Seq[ResourceAddress] =
    clerk.getAllStubsForKey(key)

  override def getStubForKey(
      primaryKey: SliceKey,
      secondaryKey: SliceKey): Option[ResourceAddress] =
    TwoLevelShardingClerkAccessor.getStubForKey(clerk, primaryKey, secondaryKey)

  override def getNextStubForKey(
      key: SliceKey,
      tokenOpt: Option[RetryTokenImpl]): Option[(ResourceAddress, RetryTokenImpl)] =
    clerk.impl.getNextStubForKey(key, tokenOpt)

  override def checkInvariants(): Unit = clerk.impl.forTest.checkInvariants()

  override def sampleStubForKey(key: SliceKey, sampleCount: Int): Map[ResourceAddress, Int] = {
    val hitCounts = mutable.Map[ResourceAddress, Int]().withDefaultValue(0)
    for (_ <- 0 until sampleCount) {
      clerk
        .getStubForKey(key)
        .map((addr: ResourceAddress) => {
          hitCounts(addr) += 1
        })
    }
    hitCounts.toMap
  }

  // The Clerk's dedicated executor threads stay alive, idle, until the JVM exits:
  // `SequentialExecutionContext` has no way to shut down its pool, and so `ClerkImpl` cannot.
  override def close(): Unit = clerk.forTest.stop()

  override def getDebugName: String = clerk.impl.toString

  override def getLatestGenerationOpt: Option[Generation] =
    clerk.impl.forTest.getLatestAssignmentOpt.map((assignment: Assignment) => assignment.generation)
}

/** Factory for [[ScalaClerkHarness]]. */
object ScalaClerkHarness {

  /**
   * Creates a [[ScalaClerkHarness]] that forwards every call to `clerk`.
   *
   * @param clerk The Scala Clerk to wrap.
   */
  def create(clerk: Clerk[ResourceAddress]): ScalaClerkHarness = {
    new ScalaClerkHarness(clerk)
  }
}

