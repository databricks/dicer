package com.databricks.dicer.client.testing

import com.databricks.api.proto.dicer.common.DiffAssignmentP
import com.databricks.dicer.client.TestClientUtils
import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.client.TestClientUtils.FakeBlockingReadinessProvider
import com.databricks.dicer.common.{SetReadinessProviderBlockedRequestP, SetReadinessStatusRequestP}
import com.databricks.dicer.common.{
  Assignment,
  CloseSliceKeyHandleRequestP,
  CreateSliceKeyHandleRequestP,
  CreateSliceKeyHandleResponseP,
  CreateSliceletRequestP,
  CreateSliceletResponseP,
  DiffAssignment,
  GetAssignedSlicesRequestP,
  GetAssignedSlicesResponseP,
  GetLatestAssignmentRequestP,
  GetLatestAssignmentResponseP,
  GetSliceKeyHandleIsAssignedContinuouslyRequestP,
  GetSliceKeyHandleIsAssignedContinuouslyResponseP,
  GetSliceletSquidRequestP,
  GetSliceletSquidResponseP,
  GetSliceletWatchServerPortRequestP,
  GetSliceletWatchServerPortResponseP,
  IncrementSliceKeyHandleLoadByRequestP,
  SliceHelper,
  StartSliceletRequestP,
  StartSliceletResponseP,
  StopSliceletRequestP
}
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.external.{
  AppTarget,
  KubernetesTarget,
  ResourceAddress,
  Slice,
  SliceKey,
  SliceKeyHandle,
  Slicelet,
  SliceletConf,
  SliceletListener,
  Target
}
import io.grpc.Status.Code
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import scala.concurrent.{Promise}
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.control.NonFatal

import com.databricks.dicer.friend.{SliceletAccessor, Squid}
import com.databricks.caching.util.TestUtils

/**
 * A wrapper around a [[Slicelet]] to provide a common interface to both the Scala version (running
 * in the main test process) or the Rust version (running in a subprocess).
 *
 * This allows the same test suite to be run against both implementations.
 */
trait SliceletHarness extends AutoCloseable {

  /** See [[Slicelet.start]]. */
  def start(selfPort: Int, listenerOpt: Option[SliceletListener]): Unit

  /** See [[Slicelet.createHandle]]. */
  def createHandle(key: SliceKey): SliceletHarness.SliceKeyHandle

  /** See [[Slicelet.assignedSlices]]. */
  def assignedSlices: Seq[Slice]

  /** Whether this Slicelet has received any assignments yet. */
  def hasReceivedAssignment: Boolean

  /** See [[com.databricks.dicer.client.SliceletImpl.forTest.getLatestAssignmentOpt]]. */
  def latestAssignmentOpt: Option[Assignment]

  /** Transitions this Slicelet into the terminating state. */
  def setTerminatingState(): Unit

  /** See [[Slicelet.impl.squid]]. */
  def squid: Squid

  /** See [[Slicelet.forTest.resourceAddress]]. */
  def resourceAddress: ResourceAddress

  /** Returns the active port of the Slicelet's watch server. */
  def activePort: Int

  /**
   * Sets the readiness status of this Slicelet to the given `isReady` status. If true, the Slicelet
   * is considered ready to serve traffic; if false, the Slicelet is considered not ready.
   */
  def setReadinessStatus(isReady: Boolean): Unit

  /**
   * Sets the blocking state of this Slicelet's readiness provider. If `blocked` is true, the
   * `isReady` call will block indefinitely until [[setReadinessProviderBlocked]] is called with
   * `blocked` set to false.
   */
  def setReadinessProviderBlocked(blocked: Boolean): Unit

  /**
   * Stops the Slicelet (see [[Slicelet.forTest.stop]]) and releases every resource the harness
   * owns, such as the subprocess that hosts a Rust Slicelet. Call at most once, and call no other
   * method afterwards. The Slicelet's port can stay bound for a moment after `close` returns, so a
   * test that reuses the port must wait until it is free.
   *
   * A stopped Scala Slicelet is not a resource that `close` releases: it keeps sending the Assigner
   * heartbeats in the terminating state, which the Assigner ignores, until the test JVM exits. The
   * Slicelet has no way to stop them once the Assigner has its terminating notice (<internal bug>).
   */
  override def close(): Unit

  /** Same as [[close]]. */
  @deprecated("Use close, which also releases the resources the harness owns.", since = "")
  final def stop(): Unit = close()
}

object SliceletHarness {

  /**
   * Disables every client feature rollout, as Rust Slicelets created with no force-enabled features
   * do, so that a Slicelet's behavior does not depend on the process-wide rollout flags.
   */
  private val ALL_FEATURES_DISABLED: DicerClientFeatureRolloutFlag =
    new DicerClientFeatureRolloutFlag {
      override def isEnabled(flagName: String, target: Target): Boolean = false
    }

  /**
   * Creates an unstarted Slicelet in `language` that watches the Assigner on
   * localhost:`assignerPort`, reports `hostname` in its address, and serves Clerks over plain HTTP
   * on `rpcPort` (any free port if 0). Slicelets in every language use the same configuration, so
   * a test can run unchanged against each language. Start the Slicelet with
   * [[SliceletHarness.start]].
   *
   * The returned harness owns everything it needs, including the subprocess that hosts a Rust
   * Slicelet, and releases it on [[SliceletHarness.close]].
   *
   * REQUIRES: For [[ClientLanguage.Rust]], the test's runfiles include
   * `//dicer/rust/testing/test_harness_server/slicelet_test_harness`.
   *
   * @param watchRpcTimeoutOpt The deadline of the Slicelet's watch requests to the Assigner, which
   *                           also bounds the interval between its heartbeats. The client default
   *                           if empty.
   */
  def create(
      language: ClientLanguage,
      assignerPort: Int,
      target: Target,
      hostname: String,
      rpcPort: Int = 0,
      watchRpcTimeoutOpt: Option[FiniteDuration] = None): SliceletHarness = {
    language match {
      case ClientLanguage.Scala =>
        ScalaSliceletHarness.create(
          assignerPort,
          target,
          hostname,
          rpcPort,
          watchRpcTimeoutOpt,
          featureRolloutFlagOpt = Some(ALL_FEATURES_DISABLED)
        )

    }
  }

  /** A wrapper around a `SliceKeyHandle`. */
  trait SliceKeyHandle extends AutoCloseable {

    /** See [[com.databricks.dicer.external.SliceKeyHandle.isAssignedContinuously]]. */
    def isAssignedContinuously: Boolean

    /** See [[com.databricks.dicer.external.SliceKeyHandle.incrementLoadBy]]. */
    def incrementLoadBy(value: Int): Unit

    /** See [[com.databricks.dicer.external.SliceKeyHandle.key]]. */
    def key: SliceKey

    /**
     * Whether calling [[close]] multiple times is allowed.
     *
     * Notably, Rust `SliceKeyHandle`s can only be closed once, because closure is done by dropping
     * them, which inherently can only be done once (as enforced by the compiler).
     */
    def canBeClosedMultipleTimes: Boolean
  }
}

/**
 * The [[SliceletHarness]] that exercises the Scala [[Slicelet]] implementation.
 *
 * @param slicelet The Scala Slicelet to wrap.
 * @param fakeReadinessProviderOpt The fake readiness provider that `slicelet` uses, if any. When
 *                                 None, [[setReadinessStatus]] and
 *                                 [[setReadinessProviderBlocked]] throw
 *                                 UnsupportedOperationException.
 */
class ScalaSliceletHarness(
    val slicelet: Slicelet,
    fakeReadinessProviderOpt: Option[FakeBlockingReadinessProvider])
    extends SliceletHarness {

  override def start(selfPort: Int, listenerOpt: Option[SliceletListener]): Unit = {
    slicelet.start(selfPort, listenerOpt)
  }

  override def createHandle(key: SliceKey): SliceletHarness.SliceKeyHandle = {
    val handle: SliceKeyHandle = slicelet.createHandle(key)
    new SliceletHarness.SliceKeyHandle {
      override def isAssignedContinuously: Boolean = handle.isAssignedContinuously
      override def incrementLoadBy(value: Int): Unit = handle.incrementLoadBy(value)
      override def key: SliceKey = handle.key
      override def close(): Unit = handle.close()
      override def canBeClosedMultipleTimes: Boolean = true
    }
  }

  override def assignedSlices: Seq[Slice] = slicelet.assignedSlices

  override def hasReceivedAssignment: Boolean = latestAssignmentOpt.isDefined

  override def latestAssignmentOpt: Option[Assignment] = {
    slicelet.impl.forTest.getLatestAssignmentOpt
  }

  override def setTerminatingState(): Unit = slicelet.impl.forTest.setTerminatingState()

  override def squid: Squid = slicelet.impl.squid

  override def resourceAddress: ResourceAddress = SliceletAccessor.resourceAddress(slicelet)

  override def activePort: Int = slicelet.impl.forTest.sliceletPort

  override def setReadinessStatus(isReady: Boolean): Unit = {
    fakeReadinessProviderOpt match {
      case Some(fakeReadinessProvider: FakeBlockingReadinessProvider) =>
        fakeReadinessProvider.setReady(isReady)
      case None =>
        throw new UnsupportedOperationException(
          "SliceletHarness was not initialized with a fake readiness provider, so its " +
          "readiness status cannot be manually modified."
        )
    }
  }

  override def setReadinessProviderBlocked(blocked: Boolean): Unit = {
    fakeReadinessProviderOpt match {
      case Some(fakeReadinessProvider: FakeBlockingReadinessProvider) =>
        if (blocked) {
          fakeReadinessProvider.blockForever()
        } else {
          fakeReadinessProvider.unblock()
        }
      case None =>
        throw new UnsupportedOperationException(
          "SliceletHarness was not initialized with a fake readiness provider, so its " +
          "blocking state cannot be manually modified."
        )
    }
  }

  // `forTest.stop` sends the Assigner a terminating notice, so that the Assigner promptly
  // reassigns the Slicelet's Slices. The Slicelet then keeps heartbeating as terminating, which
  // the Assigner ignores (<internal bug>).
  // `forTest.cancel` would end the heartbeats too, but without the notice the Assigner keeps the
  // Slicelet assigned until its health times out, and existing callers rely on the notice.
  override def close(): Unit = slicelet.forTest.stop()

  override def toString: String = slicelet.impl.squid.toString
}

object ScalaSliceletHarness {

  /**
   * Creates an unstarted Scala Slicelet that watches the Assigner on localhost:`assignerPort` and
   * serves Clerks on `rpcPort` (any free port if 0). It serves without TLS, like Rust Slicelets in
   * tests, so Clerks in either language can connect to it.
   *
   * @param featureRolloutFlagOpt When defined, decides the Slicelet's client feature rollouts in
   *                              place of the process-wide rollout flags.
   */
  def create(
      assignerPort: Int,
      target: Target,
      hostname: String,
      rpcPort: Int = 0,
      watchRpcTimeoutOpt: Option[FiniteDuration] = None,
      featureRolloutFlagOpt: Option[DicerClientFeatureRolloutFlag] = None): ScalaSliceletHarness = {
    val conf: SliceletConf = TestClientUtils.createTestSliceletConf(
      assignerPort,
      sliceletHost = hostname,
      clientTlsFilePathsOpt = None,
      serverTlsFilePathsOpt = None,
      watchFromDataPlane = false,
      featureRolloutFlagOpt = featureRolloutFlagOpt,
      watchRpcTimeoutOpt = watchRpcTimeoutOpt,
      enableRateLimitingOverrideOpt = Some(false),
      sliceletRpcPort = rpcPort
    )
    new ScalaSliceletHarness(Slicelet(conf, target), fakeReadinessProviderOpt = None)
  }
}

