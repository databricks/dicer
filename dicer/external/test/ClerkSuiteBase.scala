package com.databricks.dicer.external

import com.databricks.dicer.assigner.ProposedSliceAssignment
import com.databricks.dicer.client.testing.{ClerkHarness}

import java.net.URI

import scala.concurrent.Future
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.concurrent.duration._

import com.databricks.caching.util.{AssertionWaiter, MetricUtils}
import com.databricks.caching.util.MetricUtils.ChangeTracker
import com.databricks.caching.util.TestUtils
import com.databricks.caching.util.TestUtils.TestName
import com.databricks.caching.util.WhereAmITestUtils.withLocationConfSingleton
import com.databricks.conf.Configs
import com.databricks.conf.trusted.{LocationConf, LocationConfTestUtils}
import com.databricks.dicer.assigner.conf.DicerAssignerConf
import com.databricks.rpc.DatabricksObjectMapper
import com.databricks.dicer.client.TestClientUtils
import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  assertWatchRequestRateBounded,
  assertWatchRequestRateUnbounded,
  createProposal,
  fp,
  toProposedAssignmentEntry,
  toResourceAddress,
  toSquid,
  withImmediateWatchResponses,
  `∞`
}
import com.databricks.dicer.common.{
  AssignerServiceInfo,
  Assignment,
  AssignmentMetricsSource,
  ClientType
}
import com.databricks.dicer.common.testing.{InternalDicerTestEnvironment, TestAssigner}
import com.databricks.dicer.external.ClerkSuite.RateLimitingTestCase
import com.databricks.dicer.friend.SliceMap
import com.databricks.testing.DatabricksTest
import io.prometheus.client.CollectorRegistry

import com.databricks.dicer.common.TargetHelper.TargetOps

/**
 * Enumeration for the source type of the Clerk (e.g., "Slicelet" for regular Clerks,
 * "Assigner" for direct Clerks).
 */
sealed trait WatchSourceType

/** The Clerk watches assignments directly from the Assigner (direct Clerks). */
object WatchSourceAssigner extends WatchSourceType {
  override def toString: String = "Assigner"
}

/** The Clerk watches assignments from a Slicelet (regular Clerks). */
object WatchSourceSlicelet extends WatchSourceType {
  override def toString: String = "Slicelet"
}

/**
 * Abstract base class for Clerk tests. This class contains the test cases that apply to Rust
 * and Scala Clerks.
 */
abstract class ClerkSuiteBase extends DatabricksTest with TestName {

  /** The [[URI]] of dev-cloud1-region1. We configure Dicer assigners to run here in the test. */
  protected final val URI_DEV_AWS_US_WEST_2 =
    URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01")

  /** The [[URI]] of dev-cloud1-region1-general1. */
  protected final val URI_DEV_AWS_US_WEST_2_GENERAL1 =
    URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01")

  /** A location config map that includes [[URI_DEV_AWS_US_WEST_2_GENERAL1]]. */
  protected final val LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2_GENERAL1: Map[String, String] =
    Map(
      "LOCATION" -> DatabricksObjectMapper.toJson(
        Map(
          "cloud_provider" -> "AWS",
          "cloud_provider_region" -> "AWS_US_WEST_2",
          "environment" -> "DEV",
          "kubernetes_cluster_type" -> "GENERAL",
          "kubernetes_cluster_uri" -> URI_DEV_AWS_US_WEST_2_GENERAL1.toASCIIString,
          "region_uri" -> "region:dev/cloud1/public/region1",
          "regulatory_domain" -> "PUBLIC"
        )
      )
    )

  /** A location config map that includes [[URI_DEV_AWS_US_WEST_2]]. */
  protected final val LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2: Map[String, String] =
    Map(
      "LOCATION" -> DatabricksObjectMapper.toJson(
        Map(
          "cloud_provider" -> "AWS",
          "cloud_provider_region" -> "AWS_US_WEST_2",
          "environment" -> "DEV",
          "kubernetes_cluster_type" -> "GENERAL_CLASSIC",
          "kubernetes_cluster_uri" -> URI_DEV_AWS_US_WEST_2.toASCIIString,
          "region_uri" -> "region:dev/cloud1/public/region1",
          "regulatory_domain" -> "PUBLIC"
        )
      )
    )

  /** The test environment used for all the tests. */
  protected final val testEnv: InternalDicerTestEnvironment =
    InternalDicerTestEnvironment.create(
      TestAssigner.Config.create(
        assignerConf = new DicerAssignerConf(
          Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
        ),
        assignerServiceInfoOpt = Some(ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
      ),
      assignerClusterUri = URI_DEV_AWS_US_WEST_2
    )

  /** The Assigner used for all the tests. */
  protected final def testAssigner: TestAssigner = testEnv.testAssigner

  /** A valid client branch name. */
  protected final val validClientBranch: String =
    "test_client_version_customer_2024-09-13_17.05.12Z_test-branch-name_ffff9654_1957847387"

  /** The language of the Clerk implementation for the metric label. */
  protected def clientLanguage: String

  /**
   * The `factoryContext` metric label that Clerks created by this suite carry, which identifies the
   * [[ClerkImpl]] entry point they came from.
   */
  protected def clerkFactoryContext: String = "clerk"

  /**
   * Creates a clerk for the given target, returning the clerk and the target that it is expected to
   * use.
   *
   * @param target The target to watch.
   * @param clerkLocationConfigMap The location config map for the Clerk's environment. If provided,
   *                               the Clerk will be created with this location configuration.
   * @param clientBranchOpt The optional branch name to use for client version metrics.
   * @param enableRateLimitingOverrideOpt Whether to force the Clerk's watch requests to be
   *                                      rate-limited. Leave it [[None]] to have the Clerk fall
   *                                      back to the default policy in its implementation. See
   *                                      [[ClerkImpl.create]] for more details.
   * @param enabledFeatureRolloutFlags The names of the Dicer client feature rollout flags to
   *                                   force-enable for the Clerk. Every other flag resolves as
   *                                   disabled. An empty set disables all flags in Rust;
   *                                   [[ScalaClerkSuiteBase]] uses production rollout configuration
   *                                   when the set is empty.
   * @param sliceletWatchRpcTimeoutOpt Watch RPC deadline for the Slicelet this Clerk watches, which
   *                                   the Slicelet suggests back to the Clerk. Ignored by suites
   *                                   whose Clerk watches the Assigner.
   */
  final protected def createClerk(
      target: Target,
      clerkLocationConfigMap: Option[Map[String, String]],
      clientBranchOpt: Option[String] = None,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false),
      enabledFeatureRolloutFlags: Set[String] = Set.empty,
      sliceletWatchRpcTimeoutOpt: Option[FiniteDuration] = None): (ClerkHarness, Target) = {
    val clerk: ClerkHarness = createClerkInternal(
      target,
      clerkLocationConfigMap,
      clientBranchOpt,
      enableRateLimitingOverrideOpt,
      enabledFeatureRolloutFlags,
      sliceletWatchRpcTimeoutOpt
    )
    val locationConf: LocationConf = LocationConfTestUtils.newTestLocationConfig(
      envMap = clerkLocationConfigMap.getOrElse(Map.empty)
    )
    val clusterUriOpt: Option[URI] = locationConf.location.kubernetesClusterUri.map(URI.create)
    val expectedTarget: Target = ClerkHarness.computeExpectedTargetIdentifier(target, clusterUriOpt)
    (clerk, expectedTarget)
  }

  /**
   * The core logic of creating a Clerk.
   *
   * See [[createClerk]] for full documentation of the parameters.
   */
  protected def createClerkInternal(
      target: Target,
      clerkLocationConfigMap: Option[Map[String, String]],
      clientBranchOpt: Option[String] = None,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false),
      enabledFeatureRolloutFlags: Set[String] = Set.empty,
      sliceletWatchRpcTimeoutOpt: Option[FiniteDuration] = None): ClerkHarness

  /**
   * Creates a clerk using [[CrossClusterClerkAccessor]] for cross-cluster subscriptions.
   *
   * @param target The target to watch.
   * @param targetClusterUri The cluster URI of the target.
   * @param slicelet The Slicelet to connect to.
   * @param clerkLocationConfigMap The location config map for the Clerk's local cluster.
   * @param clientBranchOpt The optional branch name to use for client version metrics.
   * @return A [[ClerkHarness]] wrapping the created Clerk.
   */
  protected def createCrossClusterClerk(
      target: Target,
      targetClusterUri: URI,
      slicelet: Slicelet,
      clerkLocationConfigMap: Option[Map[String, String]],
      clientBranchOpt: Option[String] = None): ClerkHarness = {
    throw new UnsupportedOperationException(
      "createCrossClusterClerk is not supported by this ClerkSuiteBase implementation"
    )
  }

  /** Returns the watch source for the Clerk. */
  protected def getWatchSource: WatchSourceType

  /**
   * Reads and returns the value of the Prometheus metric with the given name and labels. Returns
   * zero if the metric has never been recorded with this set of label values.
   *
   * For histograms, append "_count" or "_sum" to the metric name as needed.
   *
   * @note labels a vector of (label name, label value) pairs. This is a vector because Rust
   *       test harness does a rudimentary string matching to get the metric values from the info
   *       service page. The order must match the Rust struct field declaration order.
   */
  protected def readPrometheusMetric(metricName: String, labels: Vector[(String, String)]): Double

  override def beforeEach(): Unit = {
    super.beforeEach()
    // Note that LocationConfTestUtils.newTestLocationConfig() not only creates but also internally
    // sets the LocationConf. To avoid confusing behavior and ensure the isolation of
    // tests, clean up the LocationConf before each test case.
    LocationConf.restoreSingletonForTest()
  }

  override def afterAll(): Unit = {
    testEnv.stop()
  }

  /** Used to generate unique target names. */
  private var targetSequenceNumber: Int = 0

  /** Returns a unique target name each time the method is called. */
  protected def getUniqueTargetName: String = {
    targetSequenceNumber += 1
    "target" + targetSequenceNumber.toString
  }

  test("Clerk ready()") {
    // Test plan: Create a Clerk and test assigner. Verify that the Clerk's `ready` future
    // completes only after it receives an initial assignment. Also verify that the method
    // is idempotent. Also verify that getStubForKey returns None before ready and returns
    // the correct resource after ready.

    val target = Target(getUniqueTargetName)
    // Block assignment before creating the clerk to prevent the assigner generating an assignment;
    // racing with the assert below.
    testAssigner.blockAssignment(target)
    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))

    // Verify that the Clerk is not ready. We add a short delay here, because the Rust Clerk harness
    // observes the readiness via RPC. If we immediately check the readiness, there is a greater
    // chance that the ClerkReady RPC is still in-flight, causing false positives.
    val readyFuture: Future[Unit] = clerk.ready
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    assert(!readyFuture.isCompleted)

    // Verify that keys are not assigned before ready.
    assert(clerk.getStubForKey(fp("Fili")).isEmpty)

    testAssigner.unblockAssignment(target)
    // Now set an assignment in the test assigner that should propagate to the client.
    val proposal = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    testAssigner.setAndFreezeAssignment(target, proposal)

    // The Clerk's ready future should complete once it receives an assignment.
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    // Ensure that the clerk has some assignment after ready.
    assert(clerk.getStubForKey(fp("Fili")).isDefined)

    // Ensure it is eventually updated to the assignment defined by `proposal` above.
    AssertionWaiter("Await for latest assignment").await {
      val filiResource: Option[ResourceAddress] = clerk.getStubForKey(fp("Fili"))
      // Use `filiResource.contains` rather than `filiResource.get ==` for this assertion so that
      // the assertion prettifier gives a more useful error message when the resource is not
      // defined.
      assert(filiResource.contains(ResourceAddress(new URI("Pod1"))))
    }

    // Idempotency check: calling ready again and it should return a completed future.
    TestUtils.awaitResult(clerk.ready, Duration.Inf)
  }

  test("getStubForKey") {
    // Test plan: Create a Clerk and assigner. Provide the assigner with one assignment and ensure
    // that the Clerk receives the assignment. Check some keys with getStubForKey calls.
    val target = Target(getUniqueTargetName)
    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))

    val proposal = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )

    val assignment: Assignment =
      TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal), Duration.Inf)
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    val sliceKey: SliceKey = fp("Nori")
    // Use `lookupResource.contains` rather than `lookupResource.get ==` for this assertion so
    // that the assertion prettifier gives a more useful error message when the resource is not
    // defined.
    AssertionWaiter("await frozen assignment").await {
      val lookupResource: Option[ResourceAddress] = clerk.getStubForKey(sliceKey)
      val assignmentResource: ResourceAddress =
        assignment.sliceMap.entries(4).resourcesSet.head.resourceAddress
      assert(lookupResource.contains(assignmentResource))
    }

    // Now do a lookup synchronously since the assignment is now available.
    assert(
      clerk
        .getStubForKey(SliceKey.MIN)
        .contains(assignment.sliceMap.entries.head.resourcesSet.head.resourceAddress)
    )
  }

  test("getAllStubsForKey returns an empty sequence before the Clerk has an assignment") {
    // Test plan: Verify that getAllStubsForKey returns empty before the Clerk has an assignment.
    // Block assignments before creating the Clerk, then call the method.
    val target = Target(getUniqueTargetName)
    testAssigner.blockAssignment(target)
    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    assert(clerk.getAllStubsForKey(SliceKey.MIN).isEmpty)
  }

  test("getAllStubsForKey returns every replica in varying orders and tracks assignment changes") {
    // Test plan: Verify that getAllStubsForKey returns every replica in varying orders and tracks
    // assignment changes. Assign slices to one, two, and three Slicelets, and check boundary and
    // interior keys. Call 20 times for a three-replica key and check that the results come in more
    // than one order. Replace the assignment and check that calls return only the new replicas.
    // Check that a result from the first assignment keeps its original contents.
    val target = Target(getUniqueTargetName)
    val proposal = createProposal(
      ("" -- fp("Fili")) -> Seq("Pod0", "Pod1"),
      (fp("Fili") -- fp("Nori")) -> Seq("Pod0", "Pod1", "Pod2"),
      (fp("Nori") -- ∞) -> Seq("Pod0")
    )
    TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal), Duration.Inf)
    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    val expectedResourcesByKey: Map[SliceKey, Set[ResourceAddress]] = Map(
      SliceKey.MIN -> Set("Pod0", "Pod1"),
      fp("Dori") -> Set("Pod0", "Pod1"),
      fp("Fili") -> Set("Pod0", "Pod1", "Pod2"),
      fp("Kili") -> Set("Pod0", "Pod1", "Pod2"),
      fp("Nori") -> Set("Pod0"),
      fp("Ori") -> Set("Pod0")
    )
    for (entry: (SliceKey, Set[ResourceAddress]) <- expectedResourcesByKey) {
      val (key, expected): (SliceKey, Set[ResourceAddress]) = entry
      val stubs: Seq[ResourceAddress] = clerk.getAllStubsForKey(key)
      assert(stubs.toSet == expected)
      assert(stubs.size == expected.size)
    }
    // Three replicas have six orders. A uniform shuffle gives the same order on all 20 calls with
    // probability (1/6)^19, which is below 1e-14.
    val replicatedKey: SliceKey = fp("Kili")
    val orders: Set[Seq[ResourceAddress]] = (1 to 20).map { _: Int =>
      clerk.getAllStubsForKey(replicatedKey)
    }.toSet
    assert(orders.size > 1)
    val previousStubs: Seq[ResourceAddress] = clerk.getAllStubsForKey(SliceKey.MIN)

    val updatedProposal = createProposal(("" -- ∞) -> Seq("Pod1", "Pod2"))
    val updatedAssignment: Assignment = TestUtils.awaitResult(
      testAssigner.setAndFreezeAssignment(target, updatedProposal),
      Duration.Inf
    )
    AssertionWaiter("Clerk receives the updated assignment").await {
      assert(clerk.getLatestGenerationOpt.contains(updatedAssignment.generation))
    }
    for (key: SliceKey <- expectedResourcesByKey.keys) {
      val stubs: Seq[ResourceAddress] = clerk.getAllStubsForKey(key)
      assert(stubs.toSet == Set(ResourceAddress(new URI("Pod1")), ResourceAddress(new URI("Pod2"))))
      assert(stubs.size == 2)
    }
    assert(previousStubs.toSet == expectedResourcesByKey(SliceKey.MIN))
  }

  test("Randomly and uniformly get resources from multiple Slice replicas") {
    // Test plan: Verify that when there are multiple resources assigned for a key, getStubForKey()
    // will randomly return any assigned resource in uniform distribution. Verify this by
    // supplying a test assignment with multiple replicas to the test assigner, then call
    // Clerk.getStubForKey() for a large number of times. Verify that for each key, all the
    // resources returned by getStubForKey() makes up exactly the set of assigned resources for that
    // key in the test assignment, and each resource appears in the result set with almost same
    // frequency.

    val target = Target(getUniqueTargetName)
    // Setup: Test assignment with multiple replicas for some Slices. Freeze the assignment before
    // slicelet and clerk are running to avoid flakiness.
    val proposal = createProposal(
      ("" -- fp("Fili")) -> Seq("Pod0", "Pod1"),
      (fp("Fili") -- fp("Nori")) -> Seq("Pod0", "Pod1", "Pod2", "Pod3", "Pod4"),
      (fp("Nori") -- ∞) -> Seq("Pod0")
    )
    TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal), Duration.Inf)

    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    // Setup: Hardcode the expected set of resources for some test key.
    val expectedResourcesByKeys: Map[SliceKey, Set[ResourceAddress]] = Map(
      fp("Dori") -> Set("Pod0", "Pod1"), // Within ["", Fili).
      fp("Fili") -> Set("Pod0", "Pod1", "Pod2", "Pod3", "Pod4"),
      fp("Kili") -> Set("Pod0", "Pod1", "Pod2", "Pod3", "Pod4"), // Within [Fili, Nori).
      fp("Ori") -> Set("Pod0") // Within [Nori, ∞).
    )

    for (sliceKey: SliceKey <- expectedResourcesByKeys.keys) {
      // Setup: Sample getStubForKey() for a large number of times, and record how many times each
      // resource is returned.
      val numTotalCalls: Int = 10000
      val hitCounts: Map[ResourceAddress, Int] = clerk.sampleStubForKey(sliceKey, numTotalCalls)

      // Verify: The result set of getStubForKey() is exactly the assigned resources.
      assert(hitCounts.keySet == expectedResourcesByKeys(sliceKey))

      // Sanity check.
      assert(hitCounts.values.sum == numTotalCalls)

      // Setup: Calculate the expectation and standard deviation of hit count per resource.
      val hitProbabilityPerResource: Double = 1.0 / expectedResourcesByKeys(sliceKey).size
      val hitCountExpectationPerResource: Double =
        numTotalCalls.toDouble * hitProbabilityPerResource
      val hitCountStandardDeviation: Double =
        Math.sqrt(numTotalCalls * hitProbabilityPerResource * (1 - hitProbabilityPerResource))

      // Verify: Each resource appears in returned results for similar frequency: deviating from
      // the expectation for no more than 5 times of standard deviation.
      // Note: Chi-square test may be more appropriate here because it focuses on the overall
      // distribution, but we look at each resource here for simplicity.
      for (hitCount: Int <- hitCounts.values) {
        assert(hitCount <= hitCountExpectationPerResource + 5 * hitCountStandardDeviation)
        assert(hitCount >= hitCountExpectationPerResource - 5 * hitCountStandardDeviation)
      }
    }
  }

  test("Clerk debug name") {
    // Test plan: Check that the Clerk's debug name contains the target name.
    val target = Target(getUniqueTargetName)
    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    assert(clerk.getDebugName.contains(target.name))
  }

  /**
   * Returns the histogram count for client request proto sizes for the given target
   * and client type.
   */
  protected def getClientRequestSizeCount(
      targetIdentifier: Target,
      clientType: ClientType): Double = {
    readPrometheusMetric(
      "dicer_client_request_proto_size_bytes_histogram_count",
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "clientType" -> clientType.toString
      )
    )
  }

  /**
   * Returns the histogram sum for client request proto sizes for the given target
   * and client type.
   */
  protected def getClientRequestSizeSum(
      targetIdentifier: Target,
      clientType: ClientType): Double = {
    readPrometheusMetric(
      "dicer_client_request_proto_size_bytes_histogram_sum",
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "clientType" -> clientType.toString
      )
    )
  }

  /**
   * Returns the value of a Clerk metric for the given target, filtered to the factoryContext label
   * that [[clerkFactoryContext]] names, since Clerk metrics are labeled by the entry point the
   * Clerk was created from.
   */
  private def getClerkMetric(metricName: String, targetIdentifier: Target): Double = {
    readPrometheusMetric(
      metricName,
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "factoryContext" -> clerkFactoryContext
      )
    )
  }

  /**
   * Returns the number of times Clerk.getStubForKey was called for the given target without a
   * secondary SliceKey being provided.
   */
  private def getClerkGetStubForKeyCallCount(targetIdentifier: Target): Double = {
    readPrometheusMetric(
      "dicer_clerk_getstubforkey_call_count_total",
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "factoryContext" -> clerkFactoryContext,
        "secondaryKeyProvided" -> "false"
      )
    )
  }

  /** Returns the number of Clerk instances created for the given target. */
  private def getClerkCreatedCount(targetIdentifier: Target): Double = {
    getClerkMetric("dicer_clerk_created_total", targetIdentifier)
  }

  /**
   * Returns the latest assignment generation number for the given target and assigner service
   * info.
   *
   * @param targetIdentifier The target the assignment was generated for.
   * @param assignerServiceInfo The service info of the Assigner that generated the assignment.
   */
  private def getLatestGenerationNumber(
      targetIdentifier: Target,
      assignerServiceInfo: AssignerServiceInfo): Double = {
    readPrometheusMetric(
      "dicer_assignment_latest_generation_number",
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "source" -> AssignmentMetricsSource.Clerk.toString,
        "assignerName" -> assignerServiceInfo.name,
        "assignerInstanceId" -> assignerServiceInfo.instanceId
      )
    )
  }

  /**
   * Returns the latest assignment store incarnation for the given target and assigner service
   * info.
   *
   * @param targetIdentifier The target the assignment was generated for.
   * @param assignerServiceInfo The service info of the Assigner that generated the assignment.
   */
  private def getLatestIncarnationNumber(
      targetIdentifier: Target,
      assignerServiceInfo: AssignerServiceInfo): Double = {
    readPrometheusMetric(
      "dicer_assignment_latest_store_incarnation",
      Vector(
        "targetCluster" -> targetIdentifier.getTargetClusterLabel,
        "targetName" -> targetIdentifier.getTargetNameLabel,
        "targetInstanceId" -> targetIdentifier.getTargetInstanceIdLabel,
        "source" -> AssignmentMetricsSource.Clerk.toString,
        "assignerName" -> assignerServiceInfo.name,
        "assignerInstanceId" -> assignerServiceInfo.instanceId
      )
    )
  }

  test("Clerk records creation and getStubForKey call count metrics") {
    // Test plan: Verify that the Clerk records (1) one creation event in dicer_clerk_created_total
    // when constructed, and (2) one increment in dicer_clerk_getstubforkey_call_count_total for
    // each getStubForKey invocation, including while not yet ready. Verify this by creating a
    // Clerk and asserting the creation counter is 1 for its target, then calling getStubForKey 10
    // times and asserting that counter is 10. Then set and freeze an assignment, wait for the
    // Clerk to become ready, call getStubForKey 10 more times, and assert the counter is 20.
    //
    // Note that in test setups where creating a Clerk creates a Slicelet as well, the second
    // phase races with Clerk readiness, as the Slicelet to which the Clerk is connected will
    // induce assignment generation. However in some test setups the Clerk is a direct Clerk that
    // connects directly to the Assigner, in which case the second phase does not race with clerk
    // readiness, and we need to explicitly set and freeze an assignment in the third phase in
    // order for the Clerk to become ready. For the former case which races, this is OK because
    // erroneous metric behavior in the non-ready case will still surface as test flakiness.
    val target = Target(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))

    AssertionWaiter("Wait for Clerk creation metric to be recorded").await {
      assert(
        getClerkCreatedCount(expectedTarget) == 1.0,
        "Expected Clerk creation count to be 1, " +
        s"but was ${getClerkCreatedCount(expectedTarget)}"
      )
    }

    val callCountTracker: ChangeTracker[Double] =
      ChangeTracker(() => getClerkGetStubForKeyCallCount(expectedTarget))

    for (_ <- 0 until 10) {
      clerk.getStubForKey(fp("some-key"))
    }

    AssertionWaiter("Wait for getStubForKey call count metric to be updated").await {
      assert(
        callCountTracker.totalChange() == 10.0,
        "Expected getStubForKey call count to increase by 10, " +
        s"but totalChange was ${callCountTracker.totalChange()}"
      )
    }

    // Setup: In setups where the Clerk is a direct Clerk connecting directly to the assigner, we
    // need to explicitly set and freeze an assignment in order to get the Clerk to become ready,
    // and test that the metric works correctly for ready clerks.
    val proposal: SliceMap[ProposedSliceAssignment] = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal), Duration.Inf)
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    for (_ <- 0 until 10) {
      clerk.getStubForKey(fp("some-key"))
    }

    AssertionWaiter("Wait for getStubForKey call count metric to be updated again").await {
      assert(
        callCountTracker.totalChange() == 20.0,
        "Expected getStubForKey call count to increase by 10, " +
        s"but totalChange was ${callCountTracker.totalChange()}"
      )
    }
  }

  test("Clerk tracks generation and incarnation") {
    // Test plan: Verify that the clerk tracks assignment metrics correctly. Verify this by creating
    // a clerk and an assigner, creating an initial assignment, verifying metrics are updated
    // correctly, creating a second, different assignment, waiting for the clerk to receive the
    // assignment, and verifying that the metrics are updated correctly.

    def getNumNewGenerations(source: AssignmentMetricsSource, target: Target): Double = {
      readPrometheusMetric(
        "dicer_assignment_number_new_generations_total",
        Vector(
          "targetCluster" -> target.getTargetClusterLabel,
          "targetName" -> target.getTargetNameLabel,
          "targetInstanceId" -> target.getTargetInstanceIdLabel,
          "source" -> source.toString,
          "assignerName" -> ClerkSuite.TEST_ASSIGNER_SERVICE_INFO.name,
          "assignerInstanceId" -> ClerkSuite.TEST_ASSIGNER_SERVICE_INFO.instanceId
        )
      )
    }

    val target = Target(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    val clerkSource: AssignmentMetricsSource = AssignmentMetricsSource.Clerk
    val proposal1: SliceMap[ProposedSliceAssignment] = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )

    // Track changes in the number of new generations metric
    val newGenerationsTracker: ChangeTracker[Double] =
      ChangeTracker(() => getNumNewGenerations(clerkSource, expectedTarget))

    val assignment1: Assignment =
      TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal1), Duration.Inf)
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    // Incarnation and generation metric should eventually be updated to the assignment just set
    AssertionWaiter("Awaiting metric update").await {
      assert(
        getLatestGenerationNumber(expectedTarget, ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
        == assignment1.generation.number.value
      )
      assert(
        getLatestIncarnationNumber(expectedTarget, ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
        == assignment1.generation.incarnation.value
      )
      // Don't check for an exact value, because multiple assignments can be delivered (e.g.,
      //creating a Slicelet in `createClerk` generates an assignment, and we also inject a
      // separate assignment).
      assert(getNumNewGenerations(clerkSource, expectedTarget) >= 1)
    }

    val proposal2: SliceMap[ProposedSliceAssignment] = createProposal(
      ("" -- fp("Fili")) -> Seq("Pod2"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    val assignment2: Assignment =
      TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal2), Duration.Inf)
    AssertionWaiter("Awaiting new assignment").await {
      assert(
        getLatestGenerationNumber(expectedTarget, ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
        == assignment2.generation.number.value
      )
      assert(
        getLatestIncarnationNumber(expectedTarget, ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
        == assignment2.generation.incarnation.value
      )
      assert(newGenerationsTracker.totalChange() >= 1)
    }
  }

  test("Clerk removes gauges for a target after assigner service info change") {
    // Test plan: Verify that the Clerk removes gauges for a target after the assigner service info
    // changes. Verify this by recording metrics for one target under an initial assigner service
    // info, restarting the Assigner with a different assigner service info, and checking that the
    // stale metrics are removed.
    val initialServiceInfo =
      AssignerServiceInfo(name = "test-assigner-1", instanceId = "test-instance-1")
    val changedServiceInfo =
      AssignerServiceInfo(name = "test-assigner-2", instanceId = "test-instance-2")
    val assignerPort: Int = testEnv.getAssignerPort
    var sliceletOpt: Option[Slicelet] = None
    var clerkOpt: Option[ClerkHarness] = None

    try {
      // Setup: Initialize the assigner with the initial service info.
      testEnv.restartAssigner(
        index = 0,
        TestAssigner.Config.create(
          assignerConf = new DicerAssignerConf(
            Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
          ),
          designatedDicerAssignerRpcPort = Some(assignerPort),
          assignerServiceInfoOpt = Some(initialServiceInfo)
        )
      )

      val target = Target(getUniqueTargetName)
      // Direct Clerks also need a live Slicelet to trigger assignment generation.
      val slicelet: Slicelet = testEnv.createSlicelet(target)
      sliceletOpt = Some(slicelet)
      slicelet.start(selfPort = 1234, listenerOpt = None)
      val (clerk, expectedTarget): (ClerkHarness, Target) =
        createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
      clerkOpt = Some(clerk)

      AssertionWaiter("Clerk records initial Assigner metrics").await {
        assert(getLatestGenerationNumber(expectedTarget, initialServiceInfo) > 0)
        assert(getLatestIncarnationNumber(expectedTarget, initialServiceInfo) == 1)
      }

      // Setup: Restart the assigner with a different assigner service info.
      testEnv.restartAssigner(
        index = 0,
        TestAssigner.Config.create(
          assignerConf = new DicerAssignerConf(
            Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
          ),
          designatedDicerAssignerRpcPort = Some(assignerPort),
          assignerServiceInfoOpt = Some(changedServiceInfo)
        )
      )

      AssertionWaiter("Clerk records new metrics and removes old gauges").await {
        assert(getLatestGenerationNumber(expectedTarget, changedServiceInfo) > 0)
        assert(getLatestIncarnationNumber(expectedTarget, changedServiceInfo) == 1)
        assert(getLatestGenerationNumber(expectedTarget, initialServiceInfo) == 0)
        assert(getLatestIncarnationNumber(expectedTarget, initialServiceInfo) == 0)
      }
    } finally {
      // Cleanup: Stop running clients and reset test assigner to original state.
      clerkOpt.foreach((_: ClerkHarness).stop())
      sliceletOpt.foreach((_: Slicelet).forTest.stop())
      testEnv.restartAssigner(
        index = 0,
        TestAssigner.Config.create(
          assignerConf = new DicerAssignerConf(
            Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
          ),
          designatedDicerAssignerRpcPort = Some(assignerPort),
          assignerServiceInfoOpt = Some(ClerkSuite.TEST_ASSIGNER_SERVICE_INFO)
        )
      )
    }
  }

  test("Clerk records request size metrics when sending watch requests") {
    // Test plan: Verify that the Clerk records request size metrics when sending watch
    // requests to its assignment source (either Slicelet or Assigner directly).

    val target = Target(getUniqueTargetName)
    // Pre-compute the expected target identifier for metrics.
    val expectedTarget: Target =
      ClerkHarness.computeExpectedTargetIdentifier(target, Some(URI_DEV_AWS_US_WEST_2))

    // Set up an assignment before creating the Clerk to ensure it's the first assignment
    // received by the Clerk.
    val proposal: SliceMap[ProposedSliceAssignment] = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq("Pod1"),
      (fp("Kili") -- fp("Nori")) -> Seq("Pod0"),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    TestUtils.awaitResult(testAssigner.setAndFreezeAssignment(target, proposal), Duration.Inf)

    // Trackers to verify Clerk records request size metrics.
    val countTracker = ChangeTracker[Double](
      () => getClientRequestSizeCount(expectedTarget, ClientType.Clerk)
    )
    val sumTracker = ChangeTracker[Double](
      () => getClientRequestSizeSum(expectedTarget, ClientType.Clerk)
    )

    val (clerk, _): (ClerkHarness, _) =
      createClerk(target, Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2))
    TestUtils.awaitResult(clerk.ready, Duration.Inf)

    val sourceDebugName: String = getWatchSource.toString

    // Verify that the Clerk recorded request size metrics when sending to the assignment source.
    assert(
      countTracker.totalChange() >= 1.0,
      s"Clerk should have recorded at least 1 request size when connecting to $sourceDebugName"
    )
    assert(
      sumTracker.totalChange() > 0.0,
      s"Clerk should have recorded positive request sizes when connecting to $sourceDebugName"
    )
  }

  gridTest("Clerk records valid client version")(
    Seq(Target(_: String), Target.createAppTarget(_: String, "instance-id"))
  ) { (targetFactory: String => Target) =>
    // Test plan: Verify that the client versions are reported for a Clerk with a valid branch.

    // Setup: create a Clerk with a conf that has a valid branch.
    val target: Target = targetFactory(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) = createClerk(
      target,
      Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
      clientBranchOpt = Some(validClientBranch)
    )

    // Verify: the client version is reported correctly for a valid branch.
    AssertionWaiter("Dicer client build info is populated").await {
      // Wrapped in an AssertionWaiter to allow some time for Rust Clerk to emit metrics.
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString,
            "commitTimestamp" -> "2024-09-13_17.05.12Z",
            "language" -> clientLanguage
          )
        ) == 1
      )
      assert(
        readPrometheusMetric(
          "dicer_client_commit_timestamp",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString
          )
        ) == 1726247112000L
      )
    }
  }

  /** An invalid client branch name (missing valid timestamp). */
  protected final val invalidClientBranch: String =
    "test_client_version_invalid_customer_2024-09-13_ff^f9654_1957847387"

  test("Clerk records client version before its first assignment") {
    // Test plan: Verify that a Clerk exports `dicer_client_build_info` with its target and source
    // labels as soon as it is constructed, before it has received any assignment. Monitoring
    // identifies running Clerks by this series, so it must not depend on an assignment having
    // arrived. Block the assigner before creating the Clerk, check the series while the
    // Clerk is still not ready, then release the assignment and confirm the Clerk becomes ready.
    val target = Target(getUniqueTargetName)
    // Await the block so it is in place before the Clerk's watch can reach the assigner.
    TestUtils.awaitResult(testAssigner.blockAssignment(target), Duration.Inf)
    val (clerk, expectedTarget): (ClerkHarness, Target) = createClerk(
      target,
      Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
      clientBranchOpt = Some(validClientBranch)
    )
    // Taken before the metric check so that, for the Rust harness, the readiness RPC has had the
    // whole wait to come back before `isCompleted` is read.
    val readyFuture: Future[Unit] = clerk.ready

    // Verify: build info is present while the Clerk is still waiting for its first assignment.
    AssertionWaiter("Dicer client build info is populated before the first assignment").await {
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString,
            "commitTimestamp" -> "2024-09-13_17.05.12Z",
            "language" -> clientLanguage
          )
        ) == 1
      )
    }
    assert(!readyFuture.isCompleted)

    // Release the assignment and verify the Clerk still becomes ready as usual.
    TestUtils.awaitResult(testAssigner.unblockAssignment(target), Duration.Inf)
    testAssigner.setAndFreezeAssignment(target, createProposal(("" -- ∞) -> Seq("Pod0")))
    TestUtils.awaitResult(clerk.ready, Duration.Inf)
    clerk.stop()
  }

  gridTest("Clerk records invalid client version")(
    Seq(Target(_: String), Target.createAppTarget(_: String, "instance-id"))
  ) { (targetFactory: String => Target) =>
    // Test plan: Verify that the client versions are reported for a Clerk with an invalid branch.

    // Setup: create a Clerk with a conf that has an invalid branch.
    val target: Target = targetFactory(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) = createClerk(
      target,
      Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
      clientBranchOpt = Some(invalidClientBranch)
    )

    // Verify: the client version is reported correctly for an invalid branch.
    AssertionWaiter("Dicer client build info is populated").await {
      // Wrapped in an AssertionWaiter to allow some time for Rust Clerk to emit metrics.
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString,
            "commitTimestamp" -> "unknown",
            "language" -> clientLanguage
          )
        ) == 1
      )
      assert(
        readPrometheusMetric(
          "dicer_client_commit_timestamp",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString
          )
        ) == 0L
      )
    }
  }

  test("Clerk picks up WhereAmI cluster URI if available") {
    // Test plan: Verify that Clerks created with cluster-unqualified target will pick up cluster
    // URI from environment variable. Verify this by simulating the case where the Clerk, Slicelet
    // and assigner are running in the same cluster with WhereAmI being
    // `LOCATION_CONFIG_DEV_AWS_US_WEST_2` (note that `testEnv` is created with `assignerClusterUri`
    // being `URI_DEV_AWS_US_WEST_2`), creating a clerk using a cluster-unqualified target, and
    // verifying the WhereAmI URI is picked up internally by the clerk and the metrics from the
    // clerk are correctly labeled with this URI.
    val clusterUnqualifiedTarget: Target = Target(getUniqueTargetName)
    // Setup: Set and freeze an arbitrary assignment so the clerk can observe it and emit metrics.
    testEnv.setAndFreezeAssignment(
      clusterUnqualifiedTarget,
      createProposal("" -- ∞ -> Seq("pod0"))
    )
    // Create clerk with location configuration to test that it picks up the cluster URI.
    val (clerk, expectedTarget): (ClerkHarness, Target) =
      createClerk(
        clusterUnqualifiedTarget,
        Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
        clientBranchOpt = Some(validClientBranch)
      )

    // Verify: Clerk can receive (the frozen) assignment.
    TestUtils.awaitResult(clerk.ready, Duration.Inf)
    assert(clerk.getStubForKey(SliceKey.MIN).get.toString == "pod0")

    AssertionWaiter("Verify: Metrics are emitted with targetCluster correctly labeled.").await {
      assert(
        readPrometheusMetric(
          "dicer_assignment_number_new_generations_total",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> "Clerk"
          )
        ).toLong == 1
      )
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> expectedTarget.getTargetClusterLabel,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString,
            "commitTimestamp" -> "2024-09-13_17.05.12Z",
            "language" -> clientLanguage
          )
        ) == 1
      )
    }
    clerk.stop()
  }

  test("CrossClusterClerk ignores the cluster URI from the environment variable") {
    // Test plan: Verify that Clerks created with cluster-qualified target will ignore the cluster
    // URI from environment variable. Verify this by simulating a case where a Cross-Cluster-Clerk
    // is in the general cluster (URI_DEV_AWS_US_WEST_2_GENERAL1) but subscribing to a target in an
    // HGCP cluster (URI_DEV_AWS_US_WEST_2), and the clerk is created with a Target qualified by
    // `URI_DEV_AWS_US_WEST_2`. Verify the clerk emits metrics labeled with `URI_DEV_AWS_US_WEST_2`
    // rather than `URI_DEV_AWS_US_WEST_2_GENERAL1`. Note that this test is only applicable to
    // Clerks that subscribe to assignments from a Slicelet, so it's skipped for direct Clerks.

    // Setup: A cluster-unqualified Target passed to slicelet factory method. Use unqualified
    // Target to create slicelet just to align with production.
    val clusterUnqualifiedTarget: Target = Target(getUniqueTargetName)

    // Setup: A Slicelet in the general cluster.
    val slicelet: Slicelet = withLocationConfSingleton(
      LocationConfTestUtils.newTestLocationConfig(
        envMap = LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2_GENERAL1
      )
    ) {
      testEnv.createSlicelet(clusterUnqualifiedTarget).start(selfPort = 1234, listenerOpt = None)
    }

    // Setup: A Clerk in general cluster using CrossClusterClerkAccessor.
    // Skip the test if CrossClusterClerkAccessor is not supported (e.g., direct clerks).
    val clerkOpt: Option[ClerkHarness] = try {
      Some(
        createCrossClusterClerk(
          clusterUnqualifiedTarget,
          URI_DEV_AWS_US_WEST_2,
          slicelet,
          clerkLocationConfigMap = Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2_GENERAL1),
          clientBranchOpt = Some(validClientBranch)
        )
      )
    } catch {
      case _: UnsupportedOperationException =>
        // Skip the test if CrossClusterClerkAccessor is not supported.
        None
    }

    clerkOpt.map { clerk: ClerkHarness =>
      // For cross-cluster clerks, the target is expected to be fully qualified.
      val expectedTarget: Target =
        Target.createKubernetesTarget(URI_DEV_AWS_US_WEST_2, clusterUnqualifiedTarget.name)

      // Verify: Clerk can receive assignments.
      TestUtils.awaitResult(clerk.ready, Duration.Inf)
      assertResult(slicelet.forTest.resourceAddress)(clerk.getStubForKey(SliceKey.MIN).get)

      AssertionWaiter("Verify: Metrics are emitted with targetCluster correctly labeled.").await {
        assert(
          readPrometheusMetric(
            "dicer_assignment_number_new_generations_total",
            Vector(
              "targetCluster" -> expectedTarget.getTargetClusterLabel,
              "targetName" -> expectedTarget.getTargetNameLabel,
              "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
              "source" -> "Clerk"
            )
          ).toLong == 1
        )
        assert(
          readPrometheusMetric(
            "dicer_client_build_info",
            Vector(
              "targetCluster" -> expectedTarget.getTargetClusterLabel,
              "targetName" -> expectedTarget.getTargetNameLabel,
              "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
              "source" -> AssignmentMetricsSource.Clerk.toString,
              "commitTimestamp" -> "2024-09-13_17.05.12Z",
              "language" -> clientLanguage
            )
          ) == 1
        )
      }

      // Verify: There are no metrics labeled with the cluster URI in the WhereAmI env var.
      assert(
        readPrometheusMetric(
          "dicer_assignment_number_new_generations_total",
          Vector(
            "targetCluster" -> URI_DEV_AWS_US_WEST_2_GENERAL1.toString,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> "Clerk"
          )
        ).toLong == 0
      )
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> URI_DEV_AWS_US_WEST_2_GENERAL1.toString,
            "targetName" -> expectedTarget.getTargetNameLabel,
            "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
            "source" -> AssignmentMetricsSource.Clerk.toString,
            "commitTimestamp" -> "2024-09-13_17.05.12Z",
            "language" -> clientLanguage
          )
        ) == 0
      )
    }
    slicelet.forTest.stop()
    clerkOpt.map((_: ClerkHarness).stop())
  }

  test("Clerk can be created when WhereAmI isn't available") {
    // Test plan: Verify that Clerks created with cluster-unqualified target can proceed normally
    // even if the WhereAmI environment variable is not defined. Verify this by simulating the
    // case where the Clerk, Slicelet and assigner are running in the same cluster where WhereAmI
    // env var is not available, creating a clerk using a cluster-unqualified target, and verifying
    // the WhereAmI URI is not picked up by the clerk and the metrics from the clerk are not
    // labeled with any cluster URI, but the clerk is still working normally.
    val clusterUnqualifiedTarget: Target = Target(getUniqueTargetName)
    // Setup: Set and freeze an arbitrary assignment so the clerk can observe it and emit metrics.
    testEnv.setAndFreezeAssignment(
      clusterUnqualifiedTarget,
      createProposal("" -- ∞ -> Seq("pod1"))
    )
    // Setup and verify: Clerk can be successfully created even if WhereAmI env var is not
    // available. Pass None to indicate no location configuration.
    val (clerk, _): (ClerkHarness, _) =
      createClerk(clusterUnqualifiedTarget, clerkLocationConfigMap = None)

    // Verify: Clerk can receive (the frozen) assignment.
    TestUtils.awaitResult(clerk.ready, Duration.Inf)
    assert(clerk.getStubForKey(SliceKey.MIN).get.toString == "pod1")

    AssertionWaiter("Verify: Metrics are emitted with no targetCluster labeled.").await {
      assert(
        readPrometheusMetric(
          "dicer_assignment_number_new_generations_total",
          Vector(
            "targetCluster" -> "",
            "targetName" -> clusterUnqualifiedTarget.name,
            "targetInstanceId" -> clusterUnqualifiedTarget.getTargetInstanceIdLabel,
            "source" -> "Clerk"
          )
        ).toLong == 1
      )
      assert(
        readPrometheusMetric(
          "dicer_client_build_info",
          Vector(
            "targetCluster" -> "",
            "targetName" -> clusterUnqualifiedTarget.name,
            "targetInstanceId" -> clusterUnqualifiedTarget.getTargetInstanceIdLabel,
            "source" -> "Clerk"
          )
        ).toLong == 1
      )
    }
    clerk.stop()
  }

  namedGridTest("Rate limiting bounds the Clerk's watch request rate")(
    Seq[(String, RateLimitingTestCase)](
      (
        "conf override",
        RateLimitingTestCase(
          enableRateLimitingOverrideOpt = Some(true),
          enabledFeatureRolloutFlags = Set.empty
        )
      ),
      (
        "rollout flag",
        RateLimitingTestCase(
          enableRateLimitingOverrideOpt = None,
          enabledFeatureRolloutFlags =
            Set(DicerClientFeatureRolloutFlag.CLERK_WATCH_RATE_LIMITING_FLAG_NAME)
        )
      )
    )
  ) { testCase: RateLimitingTestCase =>
    // Test plan: Verify that a Clerk whose rate limiting is enabled, by the conf override or by the
    // watch rate-limiting rollout flag through which rate limiting reaches production Clerks, keeps
    // its watch traffic under the rate bound while it keeps making progress. Have the test
    // environment answer the Clerk's watch requests as fast as it can send them, then measure the
    // rate over a short window.
    // Setup: Create a Clerk with the given rate-limiting source. Keep the Slicelet's hanging gets
    // short, at the 500ms floor `validateWatchRpcTimeout` enforces, so a watch arriving between
    // assignment changes still turns over quickly.
    val target: Target = Target(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) = createClerk(
      target,
      Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
      enableRateLimitingOverrideOpt = testCase.enableRateLimitingOverrideOpt,
      enabledFeatureRolloutFlags = testCase.enabledFeatureRolloutFlags,
      sliceletWatchRpcTimeoutOpt = Some(500.milliseconds)
    )

    try {
      // A Slicelet-watching Clerk only gets a response once the assignment actually changes, so it
      // needs the assignment churn; an Assigner-watching Clerk is served by a canned reply that
      // skips the Assigner's watch handling entirely.
      withImmediateWatchResponses(
        testEnv,
        target,
        useAssignmentChurn = getWatchSource == WatchSourceSlicelet
      ) {
        // Verify: The Clerk keeps watching but stays under the rate bound.
        assertWatchRequestRateBounded(
          clientDescription = "Clerk",
          getWatchRequestCount = () => getWatchRequestCount(expectedTarget)
        )
      }
    } finally {
      clerk.stop()
    }
  }

  namedGridTest("Clerk watch rate limiting can be disabled")(
    Seq[(String, RateLimitingTestCase)](
      (
        "conf override disables an enabled rollout flag",
        RateLimitingTestCase(
          enableRateLimitingOverrideOpt = Some(false),
          enabledFeatureRolloutFlags =
            Set(DicerClientFeatureRolloutFlag.CLERK_WATCH_RATE_LIMITING_FLAG_NAME)
        )
      )
    )
  ) { testCase: RateLimitingTestCase =>
    // Test plan: Verify that a Clerk is not rate limited when an explicit false conf override wins
    // over an enabled rollout flag. Verify this by requiring more watches within the measurement
    // window than the token bucket admits even with a full initial burst.
    // Setup: Create a Clerk with the given override and rollout flag.
    val target: Target = Target(getUniqueTargetName)
    val (clerk, expectedTarget): (ClerkHarness, Target) = createClerk(
      target,
      Some(LOCATION_CONFIG_MAP_DEV_AWS_US_WEST_2),
      enableRateLimitingOverrideOpt = testCase.enableRateLimitingOverrideOpt,
      enabledFeatureRolloutFlags = testCase.enabledFeatureRolloutFlags,
      sliceletWatchRpcTimeoutOpt = Some(500.milliseconds)
    )

    try {
      withImmediateWatchResponses(
        testEnv,
        target,
        useAssignmentChurn = getWatchSource == WatchSourceSlicelet
      ) {
        // Verify: The Clerk's watch traffic exceeds the rate-limiting ceiling.
        assertWatchRequestRateUnbounded(
          clientDescription = "Clerk",
          getWatchRequestCount = () => getWatchRequestCount(expectedTarget)
        )
      }
    } finally {
      clerk.stop()
    }
  }

  /** Returns how many watch requests the Clerk for `expectedTarget` has sent successfully. */
  protected final def getWatchRequestCount(expectedTarget: Target): Long = {
    readPrometheusMetric(
      "dicer_client_watch_requests_total",
      Vector(
        "targetCluster" -> expectedTarget.getTargetClusterLabel,
        "targetName" -> expectedTarget.getTargetNameLabel,
        "targetInstanceId" -> expectedTarget.getTargetInstanceIdLabel,
        "clientType" -> ClientType.Clerk.getMetricLabel,
        "status" -> "success",
        "grpc_status" -> "OK"
      )
    ).toLong
  }
}

object ClerkSuite {

  /** The Assigner's service info used in the Clerk suite. */
  val TEST_ASSIGNER_SERVICE_INFO: AssignerServiceInfo = AssignerServiceInfo(
    name = "test-assigner",
    instanceId = "test-instance-id"
  )

  /**
   * How a rate-limiting test case configures its Clerk. Each field is passed to the
   * [[ClerkSuiteBase.createClerk]] parameter of the same name.
   */
  private[external] case class RateLimitingTestCase(
      enableRateLimitingOverrideOpt: Option[Boolean],
      enabledFeatureRolloutFlags: Set[String])
}

/** Abstract base class for Scala Clerk tests. */
abstract class ScalaClerkSuiteBase extends ClerkSuiteBase {

  override protected def clientLanguage: String = "Scala"

  override protected def readPrometheusMetric(
      metricName: String,
      labels: Vector[(String, String)]): Double = {
    MetricUtils.getMetricValue(CollectorRegistry.defaultRegistry, metricName, labels.toMap)
  }

  /**
   * Returns the [[DicerClientFeatureRolloutFlag]] that `createClerk` injects for
   * `enabledFeatureRolloutFlags`, or [[None]] if it is empty.
   * The flag reports enabled, for every target, only for the flag names in
   * `enabledFeatureRolloutFlags`, so a Clerk querying any other flag name still fails in rollout
   * tests.
   */
  protected final def featureRolloutFlagOpt(
      enabledFeatureRolloutFlags: Set[String]): Option[DicerClientFeatureRolloutFlag] = {
    if (enabledFeatureRolloutFlags.isEmpty) {
      None
    } else {
      Some(TestClientUtils.createFeatureRolloutFlag(enabledFeatures = enabledFeatureRolloutFlags))
    }
  }
}
