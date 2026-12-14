package com.databricks.dicer.common.testing

import com.databricks.caching.util.AlertOwnerTeam
import com.databricks.caching.util.AssertMacros.{iassert, ifail}
import com.databricks.caching.util.TestUtils
import com.databricks.caching.util.{
  ClusterConfigScope,
  EtcdTestEnvironment,
  SequentialExecutionContext,
  SequentialExecutionContextPool
}
import com.databricks.common.status.{
  ProbeStatus,
  ProbeStatusManager,
  ProbeStatuses,
  ProbeStatusSource
}
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy

import scala.collection.{Seq, mutable}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.Future

import com.databricks.rpc.RequestHeaders

import com.databricks.dicer.assigner.config.{
  InternalTargetConfig,
  InternalTargetConfigMap,
  TargetConfigProvider,
  TargetConfigProviderFactory
}
import com.databricks.dicer.assigner.config.TargetConfigProvider.DEFAULT_INITIAL_POLL_TIMEOUT
import com.databricks.dicer.assigner.{
  Assigner,
  InterposingEtcdPreferredAssignerDriver,
  ProposedSliceAssignment,
  TestableDicerAssignerConf
}
import com.databricks.dicer.client.{TestClientUtils, TlsFilePaths}
import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.common.{Assignment, ClientRequest, SliceletData, TargetName}
import com.databricks.dicer.common.SliceletData.SliceMetrics
import com.databricks.dicer.external.{
  Clerk,
  ClerkConf,
  HighSliceKey,
  ResourceAddress,
  Slice,
  SliceKey,
  Slicelet,
  Target
}
import com.databricks.dicer.friend.{SliceMap, Squid}
import com.databricks.caching.util.Lock.withLock
import java.net.URI
import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.{Duration, FiniteDuration}

/**
 * InternalDicerTestEnvironment encapsulates a full Dicer environment that can be used in tests
 * (currently only for internal users). It spins up a server that [[Clerk]]s and [[Slicelet]]s
 * can connect to.
 *
 * See [[InternalDicerTestEnvironment.create]] for parameter details.
 */
class InternalDicerTestEnvironment private (
    assignerConf: TestableDicerAssignerConf,
    val dockerizedEtcdOpt: Option[EtcdTestEnvironment],
    val tlsFilePathsOpt: Option[TlsFilePaths],
    val sliceletHostNameOpt: Option[String],
    dynamicConfigProvider: TargetConfigProvider,
    secPool: SequentialExecutionContextPool,
    assignerClusterUri: URI,
    dPageNamespaceOpt: Option[String]) {

  /** The lock used to protect all state in the test environment. */
  private val lock = new ReentrantLock()

  /** The Clerks that have been created as part of the test environment. */
  @GuardedBy("lock")
  private val clerkMap =
    new mutable.HashMap[Target, mutable.ArrayBuffer[Clerk[ResourceAddress]]]

  /** The Slicelets that have been created as part of the test environment. */
  @GuardedBy("lock")
  private val sliceletMap = new mutable.HashMap[Target, mutable.ArrayBuffer[Slicelet]]

  /**
   * Pairs a running test Assigner with the [[TestAssigner.Config]] it was created with. The conf is
   * only used if we need to restart the assigner with the same config.
   */
  private case class AssignerWithConf(assigner: TestAssigner, config: TestAssigner.Config)

  /**
   * The Assigners created as part of the test environment, along with the config used to build
   * them.
   */
  @GuardedBy("lock")
  private val assignerWithConfs: mutable.ArrayBuffer[AssignerWithConf] =
    new mutable.ArrayBuffer[AssignerWithConf]

  /**
   * Creates a Clerk that watches assignment via RPCs to the given `slicelet`.
   *
   * This is *not* equivalent to `Clerk.createFollowingSlicelet(slicelet)`, which is used to share
   * in-memory state with a collocated Slicelet.
   *
   * @param featureRolloutFlagOpt When defined, the Clerk's [[ClerkConf]] uses this flag to resolve
   *                              [[DicerClientConf.isFeatureRolloutFlagEnabled]] instead of the
   *                              process-wide singleton.
   *
   * PRECONDITION: `slicelet` has been started.
   */
  def createClerk(
      slicelet: Slicelet,
      featureRolloutFlagOpt: Option[DicerClientFeatureRolloutFlag] = None,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false)
  ): Clerk[ResourceAddress] = withLock(lock) {
    createClerkInternal(
      slicelet.impl.target,
      slicelet.impl.forTest.sliceletPort,
      featureRolloutFlagOpt,
      enableRateLimitingOverrideOpt
    )
  }

  /**
   * Like `createClerk(slicelet, featureRolloutFlagOpt, enableRateLimitingOverrideOpt)`, but the
   * Clerk watches the Slicelet on `localhost:$sliceletPort` for `target`. This allows the Clerk to
   * watch Slicelets that this environment did not create, such as a Rust Slicelet.
   *
   * PRECONDITION: A Slicelet is listening at `localhost:$sliceletPort`.
   */
  def createClerk(target: Target, sliceletPort: Int): Clerk[ResourceAddress] = withLock(lock) {
    createClerkInternal(
      target,
      sliceletPort,
      featureRolloutFlagOpt = None,
      enableRateLimitingOverrideOpt = Some(false)
    )
  }

  /**
   * Creates a clerk that directly watches assignments from the Assigner for `target`.
   *
   * As outlined in <internal link>, a clerk typically watches and syncs assignments from a
   * Slicelet, rather than the Assigner. However, in certain use cases, the Clerk needs to watch
   * the Assigner directly due to the absence of dynamic assignment and assignment sync
   * functionalities in the Rust Slicelet.
   *
   * In production, the initial watch request would be against the cluster IP address for
   * the assigner deployment and would be routed to a random assigner instance. However, for tests
   * we require the initial assigner index to be specified explicitly, rather than chosen randomly,
   * because we want to encourage test authors to write explicit tests for each of the possible
   * cases (e.g. a case where the initial assigner is preferred and other where it is a standby.)
   *
   * @param initialAssignerIndex The index of the Assigner to issue the initial watch request.
   * @param branchOpt The optional branch name to use for the Clerk.
   * @param featureRolloutFlagOpt When defined, the Clerk's [[ClerkConf]] uses this flag to resolve
   *                              [[DicerClientConf.isFeatureRolloutFlagEnabled]] instead of the
   *                              process-wide singleton.
   */
  def createDirectClerk(
      target: Target,
      initialAssignerIndex: Int,
      branchOpt: Option[String] = None,
      featureRolloutFlagOpt: Option[DicerClientFeatureRolloutFlag] = None,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false)
  ): Clerk[ResourceAddress] =
    withLock(lock) {
      val assignerPort = testAssigners(initialAssignerIndex).localUri.getPort
      val directClerkConf: ClerkConf =
        TestClientUtils.createTestDirectClerkConf(
          assignerPort,
          tlsFilePathsOpt,
          branchOpt,
          featureRolloutFlagOpt,
          enableRateLimitingOverrideOpt
        )
      val clerk: Clerk[ResourceAddress] = TestClientUtils.createClerk(target, directClerkConf)
      clerkMap.getOrElseUpdate(target, new ArrayBuffer[Clerk[ResourceAddress]]).append(clerk)
      clerk
    }

  /**
   * Creates a Slicelet for the given `target`, i.e., the set of pods that need to
   * be sharded as named by `target`, issuing the initial watch request against the Assigner with
   * the specified index.
   *
   * In production, the initial watch request would be against the cluster IP address for
   * the assigner deployment and would be routed to a random assigner instance. However, for tests
   * we require the initial assigner index to be specified explicitly, rather than chosen randomly,
   * because we want to encourage test authors to write explicit tests for each of the possible
   * cases (e.g. a case where the initial assigner is preferred and other where it is a standby.)
   *
   * See [[Slicelet.apply]] for specs of the parameters. The Slicelet MUST be started with
   * [[Slicelet.start]] before it is used.
   *
   * @param initialAssignerIndex The index of the Assigner to issue the initial watch request.
   * @param watchFromDataPlane Whether [[SliceletConf.watchFromDataPlane]] will be set to true for
   *                           the created Slicelet. When set to true, callers are responsible for
   *                           setting the "LOCATION" environment variable appropriately based on
   *                           their desired testing behaviors.
   * @param featureRolloutFlagOpt When defined, the Slicelet's [[SliceletConf]] uses this flag to
   *                              resolve [[DicerClientConf.isFeatureRolloutFlagEnabled]] instead
   *                              of the process-wide singleton.
   */
  def createSlicelet(
      target: Target,
      initialAssignerIndex: Int,
      watchFromDataPlane: Boolean,
      featureRolloutFlagOpt: Option[DicerClientFeatureRolloutFlag] = None,
      watchRpcTimeoutOpt: Option[FiniteDuration] = None,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false)): Slicelet =
    withLock(lock) {
      val initialAssignerPort: Int = testAssigners(initialAssignerIndex).localUri.getPort
      val slicelets = sliceletMap.getOrElseUpdate(target, new ArrayBuffer[Slicelet])
      val podOrdinal = slicelets.size

      val sliceletHostName: String = sliceletHostNameOpt.getOrElse {
        // Replace ':' with '-' in the slicelet host name since URI cannot parse names with ':' in
        // them.
        s"$target-$podOrdinal".replace(':', '-')
      }
      val slicelet: Slicelet = TestClientUtils.createSlicelet(
        initialAssignerPort,
        target,
        sliceletHostName,
        clientTlsFilePathsOpt = tlsFilePathsOpt,
        serverTlsFilePathsOpt = tlsFilePathsOpt,
        watchFromDataPlane,
        featureRolloutFlagOpt,
        watchRpcTimeoutOpt,
        enableRateLimitingOverrideOpt
      )
      slicelets.append(slicelet)
      slicelet
    }

  /**
   * Stops and clears all the test Assigners, Slicelets, and Clerks within this test environment;
   * clears the data in dockerized etcd if defined.
   */
  def clear(): Unit = {
    // Detach the components under the lock but stop them and reset etcd outside it, so the lock
    // is not held across shutdown and etcd I/O.
    val (clerks, slicelets, assigners): (
        Vector[Clerk[ResourceAddress]],
        Vector[Slicelet],
        Vector[TestAssigner]) = withLock(lock) {
      val clerks: Vector[Clerk[ResourceAddress]] = clerkMap.values.flatten.toVector
      clerkMap.clear()
      val slicelets: Vector[Slicelet] = sliceletMap.values.flatten.toVector
      sliceletMap.clear()
      val assigners: Vector[TestAssigner] = assignerWithConfs.map(_.assigner).toVector
      assignerWithConfs.clear()
      (clerks, slicelets, assigners)
    }

    for (clerk: Clerk[ResourceAddress] <- clerks) {
      clerk.forTest.stop()
    }
    for (slicelet: Slicelet <- slicelets) {
      slicelet.forTest.stop()
    }
    for (assigner: TestAssigner <- assigners) {
      assigner.stop(InterposingEtcdPreferredAssignerDriver.ShutdownOption.ABRUPT)
    }
    for (dockerizedEtcd: EtcdTestEnvironment <- dockerizedEtcdOpt) {
      dockerizedEtcd.deleteAll()
      dockerizedEtcd.initializeStore(Assigner.getPreferredAssignerEtcdNamespace(assignerConf))
    }
  }

  /**
   * Stops the test environment, including all the test Assigners, Slicelets, and Clerks, and
   * waits until it is fully shut down.
   */
  def stop(): Unit = {
    clear()
    for (dockerizedEtcd: EtcdTestEnvironment <- dockerizedEtcdOpt) {
      dockerizedEtcd.close()
    }
  }

  /** Returns a snapshot of current test Assigners in the test environment. */
  def testAssigners: IndexedSeq[TestAssigner] = withLock(lock) {
    assignerWithConfs.map(_.assigner).toIndexedSeq
  }

  // Convenience methods for test environments that contain only a single assigner. Because the
  // assigner index is always 0 in this case it doesn't need to be specified explicitly.

  /**
   * Returns the sole test assigner in test environments where this is exactly one Assigner. This
   * is for conciseness in tests that only have a single Assigner.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  def testAssigner: TestAssigner = withLock(lock) {
    testAssignerInternal
  }

  /**
   * Returns the local port that the sole Assigner instance is listening on.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  def getAssignerPort: Int = withLock(lock) {
    testAssignerInternal.localUri.getPort
  }

  /**
   * Sets the assignment for `target` to one with the given `proposedAssignment`. The Assigner
   * chooses a generation, which is populated in the returned assignment. Any changes to the
   * Slicelets, e.g., adding more, will have no effect on the assignment unless the caller calls
   * [[setAndFreezeAssignment]] again or calls [[unfreezeAssignment]] which resumes assignment
   * generation by Dicer.
   *
   * This is for conciseness in tests that only use a single Assigner; use the
   * [[TestAssigner.setAndFreezeAssignment]] method if there are multiple Assigners.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  def setAndFreezeAssignment(
      target: Target,
      proposedAssignment: SliceMap[ProposedSliceAssignment]): Future[Assignment] =
    withLock(lock) {
      testAssignerInternal.setAndFreezeAssignment(target, proposedAssignment)
    }

  /**
   * Unfreezes the assignment for the given `target`. If already unfrozen, this is a no-op. Yields
   * the thawed assignment, which may be `None` when the target has no assignment.
   *
   * This is for conciseness in tests that only use a single Assigner; use the
   * [[TestAssigner.unfreezeAssignment]] method if there are multiple Assigners.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  def unfreezeAssignment(target: Target): Future[Option[Assignment]] = withLock(lock) {
    testAssignerInternal.unfreezeAssignment(target)
  }

  /**
   * Returns the total attributed load reported in the latest Slicelet watch request for the given
   * target, or 0 if no watch request has been received yet.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  def getTotalAttributedLoad(target: Target): Double = withLock(lock) {
    testAssignerInternal
      .getLatestSliceletWatchRequest(target)
      .map { case (_: RequestHeaders, clientRequest: ClientRequest) => clientRequest } match {
      case None => 0.0
      case Some(clientRequest: ClientRequest) =>
        clientRequest.subscriberData match {
          case sliceletData: SliceletData =>
            sliceletData.attributedMetrics.map((_: SliceMetrics).primaryRateLoad).sum
          case _ => ifail("Found non-slicelet request in the latest slicelet watch request.")
        }
    }
  }

  /**
   * Like `createSlicelet(target, initialAssignerIndex, watchFromDataPlane, featureRolloutFlagOpt)`,
   * but uses the first Assigner instance, sets `watchFromDataPlane` to be false, and uses the
   * process-wide feature-rollout-flag singleton. To inject a test
   * [[DicerClientFeatureRolloutFlag]], call the four-arg overload directly.
   */
  def createSlicelet(target: Target): Slicelet = {
    createSlicelet(target, initialAssignerIndex = 0, watchFromDataPlane = false)
  }

  /**
   * Like `createDirectClerk(target, initialAssignerIndex, branchOpt, featureRolloutFlagOpt)`, but
   * uses the process-wide feature-rollout-flag singleton. To inject a test
   * [[DicerClientFeatureRolloutFlag]], call the four-arg overload directly.
   */
  def createDirectClerk(
      target: Target,
      initialAssignerIndex: Int,
      branchOpt: Option[String]): Clerk[ResourceAddress] = {
    createDirectClerk(target, initialAssignerIndex, branchOpt, featureRolloutFlagOpt = None)
  }

  /** Updates the dynamic configuration targets to include the given parsed `config`. */
  def putDynamicTargetConfig(targetName: TargetName, config: InternalTargetConfig): Unit = {
    assignerConf.putDynamicTargetConfig(targetName, config, overrides = Map.empty)
  }

  /** Updates the dynamic configuration targets to include the given parsed `config`. */
  def putDynamicTargetConfig(targetName: String, jsonConfig: String): Unit = {
    assignerConf.putDynamicTargetConfig(targetName, jsonConfig)
  }

  /**
   * Clears dynamic configs; Note that this does not reset the serving config by itself,
   * previously served configs may still be served depending on the config provider.
   */
  def clearDynamicConfigs(): Unit = {
    assignerConf.clearDynamicConfigs()
  }

  /** Turn on / off the dynamic config in the test environment. */
  def setDynamicConfig(enabled: Boolean): Unit = {
    assignerConf.setDynamicConfig(enabled)
  }

  /**
   * Dynamically adds a new [[TestAssigner]] to the test environment with designated `config`.
   *
   * @param config The configuration used to create the Assigner.
   * @return The tuple containing the newly added Assigner and the index of it in the test
   *         environment.
   */
  def addAssigner(config: TestAssigner.Config): (TestAssigner, Int) = {
    val newTestAssigner =
      TestAssigner.createAndStart(
        secPool,
        config,
        dynamicConfigProvider,
        preferredAssignerDriverFactoryFor(config),
        assignerClusterUri,
        dPageNamespaceOpt = dPageNamespaceOpt
      )
    // Acquire the lock only after starting the Assigner so the lock is not held across server
    // startup I/O. Startup reads only immutable constructor fields, so no guarded state is touched
    // before this point.
    withLock(lock) {
      assignerWithConfs.append(AssignerWithConf(newTestAssigner, config))
      (newTestAssigner, assignerWithConfs.length - 1)
    }
  }

  /**
   * REQUIRES: `index` is no less than 0 and less than the number of current Assigners in the test
   *           environment.
   *
   * Stops the `index`th Assigner in the test environment. If the Assigner is already stopped, it
   * does a no-op.
   *
   * @note This stop method is asynchronous, and only stops the RPC server.
   */
  def stopAssigner(index: Int): Unit = {
    withLock(lock) {
      require(0 <= index && index < assignerWithConfs.length)
      assignerWithConfs(index).assigner
        .stop(InterposingEtcdPreferredAssignerDriver.ShutdownOption.ABRUPT)
    }
  }

  /**
   * REQUIRES: `index` is no less than 0 and less than the number of current Assigners in the test
   *           environment.
   *
   * Restarts the `index`th Assigner in the test environment with `newConfig`. If the Assigner is
   * still running upon calling this function, it will be first stopped and then restarted.
   */
  def restartAssigner(index: Int, newConfig: TestAssigner.Config): Unit = withLock(lock) {
    restartAssignerInternal(index, newConfig)
  }

  /**
   * Restarts the `index`th Assigner with the same configuration as the currently running one,
   * including the Assigner port. This can be used when we want the previously created Slicelets to
   * talk to the newly started Assigner.
   */
  def restartAssignerWithSameConfig(index: Int): Unit = {
    withLock(lock) {
      val entry: AssignerWithConf = assignerWithConfs(index)
      val previousPort: Int = entry.assigner.localUri.getPort
      val oldConfig: TestAssigner.Config = entry.config
      // Reuse the original config, preserving the port so existing Slicelets can still talk to the
      // restarted Assigner.
      val newConfig = TestAssigner.Config.create(
        assignerConf = oldConfig.assignerConf,
        designatedDicerAssignerRpcPort = Some(previousPort),
        designatedPreferredAssignerRpcPort = Some(oldConfig.assignerConf.preferredAssignerRpcPort),
        preferredAssignerDriverConfig = oldConfig.preferredAssignerDriverConfig,
        preferredAssignerDriverFactoryOverride = oldConfig.preferredAssignerDriverFactoryOverride,
        assignerServiceInfoOpt = oldConfig.assignerServiceInfoOpt
      )
      restartAssignerInternal(index, newConfig)
    }
  }

  /**
   * Reads the value of the internal Dicer metric for recording the total reported load on keys that
   * were assigned at the time of load reporting.
   *
   * IMPORTANT NOTE: Since this is metrics based, it means the value is not isolated across test
   * environments. Globally unique target names must be used to avoid interference.
   */
  def getTotalAssignedLoadMetric(target: Target): Long = withLock(lock) {
    TestClientUtils.getAttributedLoadMetric(target).toLong
  }

  /**
   * Reads the value of the internal Dicer metric for recording the total reported load on keys that
   * were not assigned at the time of load reporting.
   *
   * IMPORTANT NOTE: Since this is metrics based, it means the value is not isolated across test
   * environments. Globally unique target names must be used to avoid interference.
   */
  def getTotalUnassignedLoadMetric(target: Target): Long = withLock(lock) {
    TestClientUtils.getUnattributedLoadMetric(target).toLong
  }

  /**
   * Reads the value of the internal Dicer metric for recording the total number of SliceKeyHandles
   * where [[com.databricks.dicer.external.SliceKeyHandle.close]] has not been called.
   *
   * IMPORTANT NOTE: Since this is metrics based, it means the value is not isolated across test
   * environments. Globally unique target names must be used to avoid interference.
   */
  def getSliceKeyHandlesOutstandingMetric(target: Target): Int = withLock(lock) {
    // TODO(<internal bug>): implement this without using metrics, and then move it to
    //   DicerTestEnvironment.
    TestClientUtils.getSliceKeyHandlesOutstandingMetric(target).toInt
  }

  /**
   * Reads the value of the internal Dicer metric for recording the total number of SliceKeyHandles
   * that have been created.
   *
   * IMPORTANT NOTE: Since this is metrics based, it means the value is not isolated across test
   * environments. Globally unique target names must be used to avoid interference.
   */
  def getSliceKeyHandlesCreatedMetric(target: Target): Int = withLock(lock) {
    TestClientUtils.getSliceKeyHandlesCreatedMetric(target).toInt
  }

  /**
   * Creates a new [[SequentialExecutionContext]] from the test environment's pool.
   *
   * @param contextName The name for the execution context (for debugging).
   * @return A new [[SequentialExecutionContext]] from the pool.
   */
  private[dicer] def createExecutionContext(contextName: String): SequentialExecutionContext = {
    secPool.createExecutionContext(contextName)
  }

  /**
   * Returns the sole test Assigner in the test environment.
   *
   * PRECONDITION: There is exactly one test Assigner.
   */
  @GuardedBy("lock")
  private def testAssignerInternal: TestAssigner = {
    iassert(lock.isHeldByCurrentThread, "lock must be held")
    iassert(
      assignerWithConfs.length == 1,
      "testAssigner can only be used if there is exactly one assigner."
    )
    assignerWithConfs.head.assigner
  }

  // Resolves the driver factory for `config`: a test-injected override, else the conf-derived
  // default bound to this environment's dockerized etcd (which only the environment owns).
  private def preferredAssignerDriverFactoryFor(
      config: TestAssigner.Config): TestAssigner.PreferredAssignerDriverFactory =
    config.preferredAssignerDriverFactoryOverride.getOrElse(
      TestAssigner.defaultPreferredAssignerDriverFactory(
        config.assignerConf,
        config.preferredAssignerDriverConfig,
        dockerizedEtcdOpt
      )
    )

  /**
   * Creates a Clerk for `target` that watches the Slicelet on `localhost:$sliceletPort`, and
   * records it so that [[clear]] stops it. See [[createClerk]] for the other parameters.
   */
  @GuardedBy("lock")
  private def createClerkInternal(
      target: Target,
      sliceletPort: Int,
      featureRolloutFlagOpt: Option[DicerClientFeatureRolloutFlag],
      enableRateLimitingOverrideOpt: Option[Boolean]): Clerk[ResourceAddress] = {
    iassert(lock.isHeldByCurrentThread, "lock must be held")
    val clerkConf: ClerkConf = TestClientUtils.createTestClerkConf(
      sliceletPort,
      tlsFilePathsOpt,
      featureRolloutFlagOpt,
      enableRateLimitingOverrideOpt
    )
    val clerk: Clerk[ResourceAddress] = TestClientUtils.createClerk(target, clerkConf)
    val clerks = clerkMap.getOrElseUpdate(target, new ArrayBuffer[Clerk[ResourceAddress]])
    clerks.append(clerk)
    clerk
  }

  /** See [[InternalDicerTestEnvironment.restartAssigner]]. */
  @GuardedBy("lock")
  private def restartAssignerInternal(index: Int, newConfig: TestAssigner.Config): Unit = {
    iassert(lock.isHeldByCurrentThread, "lock must be held")
    require(0 <= index && index < assignerWithConfs.length)

    // We await the asynchronous shutdown to complete, ensuring the new Assigner starts only after
    // the port is released. This is necessary because the stop and start are on different `sec`s,
    // and the start might execute before the stop. If that happens and the restart is configured
    // to be on the same URI, the RPC server will fail to bind to the port.
    val oldAssigner: TestAssigner = assignerWithConfs(index).assigner
    TestUtils.awaitReady(
      oldAssigner.stop(InterposingEtcdPreferredAssignerDriver.ShutdownOption.ABRUPT),
      Duration.Inf
    )

    val newAssigner: TestAssigner = TestAssigner.createAndStart(
      secPool,
      newConfig,
      dynamicConfigProvider,
      preferredAssignerDriverFactoryFor(newConfig),
      assignerClusterUri,
      dPageNamespaceOpt = dPageNamespaceOpt
    )
    assignerWithConfs(index) = AssignerWithConf(newAssigner, newConfig)
  }
}

/** Companion object to provide a factory method for creating a test Dicer Assigner. */
object InternalDicerTestEnvironment {

  // Configure a default app identifier for the test process so that internal Slicelet behavior
  // that depends on the existence of an app identifier works correctly in customer tests, even
  // when the tests do not explicitly configure an app identifier. For example, the Assigner
  // rejects watch requests from Slicelets for a target that has `use_alternative_target` enabled
  // when the watch requests have no alternative target populated (which is internally populated
  // from the process app identifier). Thus, flipping `use_alternative_target` to enabled would
  // break existing customer tests unless the test suites configure an app identifier for the test
  // process.
  // Only a test process gets this default. Another process that runs the environment, such as a
  // server that serves it to remote clients, keeps the app identifier from its environment, if
  // any. That identifier populates the alternative target in the same way.
  // TODO(<internal bug>): We can remove this once the migration to AppTarget is complete and we remove
  //   the code that internally populates an alternative target for a Slicelet based on its app
  //   identifier.
  DicerAppIdentifierTestUtils.configureIfTestProcess(
    name = "test-app",
    instanceId = "test-instance"
  )

  /**
   * ProbeStatusManager poll interval used in tests. Kept short so readiness changes
   * are re-polled and observed by Slicelets promptly, rather than after the multi-second
   * production default.
   */
  private val TEST_PROBE_STATUS_MANAGER_POLL_INTERVAL_MS = 50L

  /**
   * Test-only wrapper that makes [[getClusterScoped]] return a default config for targets absent
   * from the underlying map. Only this lookup has that behavior; size, targetNames, and iterator
   * reflect only the underlying map. Used when tests need arbitrary targets without configuring
   * them.
   *
   * @param targetConfigMap The underlying target config map.
   */
  private[dicer] class InternalTargetConfigMapWithDefault(targetConfigMap: InternalTargetConfigMap)
      extends InternalTargetConfigMap {
    val clusterConfigScopeOpt: Option[ClusterConfigScope] = targetConfigMap.clusterConfigScopeOpt

    override def size: Int = targetConfigMap.size

    override def targetNames: Set[TargetName] = targetConfigMap.targetNames

    override def iterator: Iterator[(TargetName, InternalTargetConfig)] =
      targetConfigMap.iterator

    override def getClusterScoped(targetName: TargetName): Option[InternalTargetConfig] =
      targetConfigMap
        .getClusterScoped(targetName)
        .orElse(Some(InternalTargetConfig.forTest.DEFAULT))
  }

  /**
   * REQUIRES: `numAssigners` >= 0.
   *
   * Returns an internal test environment with a low initial assignment delay to ensure that
   * assignments are generated quickly in a test. The test environment will initially have
   * `numAssigners` test Assigners with the configuration specified by `config`.
   *
   * Dynamic config is disabled by default.
   *
   * @param config The configuration for the test Assigners created by this test environment.
   * @param targetConfigMap The map of target configs for the test environment. If
   *                        `withDefaultTargetConfig` is set to true, the test environment will
   *                        return a default target config for all targets that do not have a config
   *                        in this map.
   * @param tlsFilePathsOpt When specified, the keystore/truststore paths used by Clerks and
   *                        Slicelets to connect to Slicelets and Assigners respectively. When not
   *                        configured, default test TLS options are used. This is configurable to
   *                        simulation platform tests.
   * @param sliceletHostNameOpt When specified, this host name is used by all Slicelets started by
   *                            this test environment. If not defined, a default name consisting of
   *                            the pod and the target name is used.
   * @param enableDynamicConfig Whether the test environment should have dynamic target config
   *                            enabled.
   * @param numAssigners The number of test Assigners to initially create in the test environment.
   * @param allowEtcdMode Whether the test environment creates a dockerized etcd and threads it
   *                      into its test assigners. The assigners only actually use etcd when
   *                      `conf.preferredAssignerEnabled` is also true.
   * @param withDefaultTargetConfig Whether the test environment should have a default target config
   *                                for all targets. By default, this is set to true. This means
   *                                that, unlike in production, if a target does not have a config,
   *                                the test environment will return a default target config.
   *                                If this is set to false, the test environment will behave like
   *                                the production environment, where the Assigner will reject any
   *                                assignment requests for targets that do not have a config
   *                                (unless `allowDefaultTargetConfigForExperimentalTargets` is
   *                                enabled).  TODO(<internal bug>): Remove this parameter and replace
   *                                with use of `allowDefaultTargetConfigForExperimentalTargets` on
   *                                the [[TestAssigner.Config]].
   * @param secPool The [[SequentialExecutionContextPool]] used by this test environment. The caller
   *                can provide a [[FakeSequentialExecutionContextPool]] to make all Assigners and
   *                their state machine components in the test environment share the same fake
   *                clock.
   * @param assignerClusterUri The URI of the kubernetes cluster that the assigners created in the
   *                           test environment will run in (see <internal link>).
   *                           Defaults to "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01"
   * @param dPageNamespaceOpt When specified, this namespace is used for DPage registration.
   *                          Each assigner instance uses this to register under a unique DAction
   *                          name. When None, each assigner's UUID is used as the namespace.
   * @param readinessSourceOpt The process-wide readiness source to register when starting
   *                           ProbeStatusManager. If absent, preserves an existing source, or
   *                           defaults to always-OK if ProbeStatusManager is not started. Tests
   *                           that need readiness transitions must supply and control this source.
   *                           Creation never waits for readiness.
   *
   * PRECONDITION: If `readinessSourceOpt` is supplied, ProbeStatusManager must not already be
   *               started.
   * PRECONDITION: ProbeStatusManager is not concurrently started or reset while this method
   *               executes, and is not reset while an environment is in use.
   */
  def create(
      config: TestAssigner.Config = TestAssigner.Config.create(),
      targetConfigMap: InternalTargetConfigMap = InternalTargetConfigMap
        .create(clusterConfigScopeOpt = None, Map.empty),
      tlsFilePathsOpt: Option[TlsFilePaths] = None,
      sliceletHostNameOpt: Option[String] = None,
      enableDynamicConfig: Boolean = false,
      numAssigners: Int = 1,
      allowEtcdMode: Boolean = false,
      withDefaultTargetConfig: Boolean = true,
      secPool: SequentialExecutionContextPool = SequentialExecutionContextPool.create(
        poolName = "testEnvPool",
        numThreads = 10,
        alertOwnerTeam = AlertOwnerTeam.CACHING_TEAM_NAME
      ),
      assignerClusterUri: URI = new URI("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01"),
      dPageNamespaceOpt: Option[String] = None,
      readinessSourceOpt: Option[ProbeStatusSource] = None
  ): InternalDicerTestEnvironment = {
    require(numAssigners >= 0)
    // Standalone tests default to ready so Slicelets can receive assignments without requiring
    // a service to drive readiness.
    if (ProbeStatusManager.isStarted) {
      iassert(
        readinessSourceOpt.isEmpty,
        "Cannot replace an existing ProbeStatusManager readiness source"
      )
    } else {
      val alwaysOk: ProbeStatusSource = new ProbeStatusSource {
        override def getStatus: ProbeStatus = ProbeStatuses.ok("dicer-test")
      }
      ProbeStatusManager.withPollIntervalMsForTesting(TEST_PROBE_STATUS_MANAGER_POLL_INTERVAL_MS) {
        ProbeStatusManager.start(
          startup = alwaysOk,
          readiness = readinessSourceOpt.getOrElse(alwaysOk),
          liveness = alwaysOk
        )
      }
    }

    val assignerConf: TestableDicerAssignerConf = config.assignerConf
    assignerConf.setDynamicConfig(enableDynamicConfig)

    val configMap: InternalTargetConfigMap = if (withDefaultTargetConfig) {
      new InternalTargetConfigMapWithDefault(targetConfigMap)
    } else {
      targetConfigMap
    }

    // Initialize and start the dynamic target config provider.
    // TODO(<internal bug>): Make each assigner has individual dynamic config provider.
    val dynamicConfigProvider: TargetConfigProvider =
      TargetConfigProviderFactory.createBlocking(
        staticTargetConfigMap = configMap,
        assignerConf,
        DEFAULT_INITIAL_POLL_TIMEOUT
      )

    val dockerizedEtcdOpt: Option[EtcdTestEnvironment] =
      if (allowEtcdMode) {
        val dockerizedEtcd = EtcdTestEnvironment.create()
        dockerizedEtcd.initializeStore(Assigner.getPreferredAssignerEtcdNamespace(assignerConf))
        Some(dockerizedEtcd)
      } else {
        None
      }

    val internalDicerTestEnvironment = new InternalDicerTestEnvironment(
      assignerConf,
      dockerizedEtcdOpt,
      tlsFilePathsOpt,
      sliceletHostNameOpt,
      dynamicConfigProvider,
      secPool,
      assignerClusterUri,
      dPageNamespaceOpt
    )

    for (_ <- 0 until numAssigners) {
      internalDicerTestEnvironment.addAssigner(config)
    }

    internalDicerTestEnvironment
  }

  /** The address of the resource to which all unassigned keys are routed. */
  private[dicer] val BLACKHOLE_RESOURCE: Squid = Squid(
    ResourceAddress(URI.create("http://192.0.2.0:8080")),
    creationTimeMillis = Instant.EPOCH.toEpochMilli,
    new UUID(0, 0)
  )

  /**
   * Completes the input sorted [[ProposedSliceAssignment]]s. Any keys that have
   * not been added will be assigned to http://192.0.2.0:8080, which is a black hole
   * (documentation only) address.
   *
   * Unit tests in DicerTestEnvironmentSuite.
   * Tested via DicerTestEnvironment.TestAssignment.build().
   */
  @throws[IllegalArgumentException]("if any slice assignments reference overlapping keys")
  private[dicer] def sliceAssigmentsToSliceMap(
      sliceAssignments: Seq[ProposedSliceAssignment]
  ): SliceMap[ProposedSliceAssignment] = {
    // Sort the slice assignments so that we can easily identify overlaps and fill gaps in the
    // assignment.
    val sorted: Seq[ProposedSliceAssignment] = sliceAssignments.sortBy {
      sliceAssignment: ProposedSliceAssignment =>
        sliceAssignment.slice
    }
    // Create slice assignments in a sorted array by iterating through the sorted slice
    // assignments. All unassigned slices are mapped to BLACKHOLE_RESOURCE_ADDRESS.
    //
    // For example, given slice assignments:
    //    [A,B)=>res0
    //    [C,D)=>res1
    //    [E,E\0)=>res0 # Singleton slice including just E
    // The filled out assignment is:
    //    ["",A)=>BLACKHOLE_RESOURCE
    //    [A,B)=>res0
    //    [B,C)=>BLACKHOLE_RESOURCE
    //    [C,D)=>res1
    //    [D,E)=>BLACKHOLE_RESOURCE
    //    [E,E\0)=>res0
    //    [E\0,∞)=>BLACKHOLE_RESOURCE
    val completeSliceAssignments = Vector.newBuilder[ProposedSliceAssignment]
    var previousHigh: HighSliceKey = SliceKey.MIN
    for (sliceAssignment: ProposedSliceAssignment <- sorted) {
      val low: SliceKey = sliceAssignment.slice.lowInclusive
      previousHigh match {
        case previousHigh: SliceKey if previousHigh < low =>
          // Fill in gap between the previous Slice and the current Slice.
          completeSliceAssignments += ProposedSliceAssignment(
            Slice(previousHigh, low),
            resources = Set(BLACKHOLE_RESOURCE),
            primaryRateLoadOpt = None
          )
        case _ =>
          if (previousHigh > low) {
            throw new IllegalArgumentException(
              s"Slices must not overlap: $previousHigh > $low"
            )
          }
      }
      completeSliceAssignments += sliceAssignment
      previousHigh = sliceAssignment.slice.highExclusive
    }
    // Last slice high value must be ∞.
    if (previousHigh.isFinite) {
      val previousLow: SliceKey = previousHigh.asFinite
      completeSliceAssignments += ProposedSliceAssignment(
        Slice.atLeast(previousLow),
        resources = Set(BLACKHOLE_RESOURCE),
        primaryRateLoadOpt = None
      )
    }
    val proposedAssignment: SliceMap[ProposedSliceAssignment] =
      ProposedSliceAssignment.createSliceMap(completeSliceAssignments.result())

    proposedAssignment
  }
}
