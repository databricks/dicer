package com.databricks.dicer.external

import com.databricks.dicer.client.testing.{ScalaSliceletHarness}

import com.databricks.dicer.client.testing.{SliceletHarness}

import com.databricks.dicer.friend.SliceMap

import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.locks.ReentrantLock

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration._
import scala.concurrent.{Future, Promise}
import scala.util.Using
import scala.util.matching.Regex
import io.prometheus.client.CollectorRegistry

import com.databricks.caching.util.TestUtils.{TestName, assertThrow, loadTestData}
import com.databricks.caching.util.{
  AssertionWaiter,
  CachingErrorCode,
  FakeSequentialExecutionContext,
  FakeTypedClock,
  HyperLogLog,
  MetricUtils,
  Severity,
  TestUtils,
  UnixTimeVersion,
  WatchValueCell
}
import com.databricks.caching.util.MetricUtils.ChangeTracker
import com.databricks.conf.Config
import com.databricks.dicer.common.ClientType
import com.databricks.rpc.RequestHeaders
import com.databricks.api.proto.dicer.common.ClientRequestP.SliceletDataP
import com.google.protobuf.ByteString
import com.databricks.conf.Configs
import com.databricks.conf.trusted.ProjectConfByName
import com.databricks.conf.trusted.LocationConf
import com.databricks.conf.trusted.LocationConfTestUtils
import com.databricks.dicer.client.{
  RealBlockingReadinessProvider,
  SliceletImpl,
  TestClientUtils,
  WatchAddress
}
import com.databricks.dicer.client.TestClientUtils.FakeBlockingReadinessProvider
import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  assertWatchRequestRateBounded,
  createProposal,
  fp,
  identityKey,
  toProposedAssignmentEntry,
  toSliceKey,
  toSquid,
  withImmediateWatchResponses,
  `∞`
}
import com.databricks.dicer.common.{
  AssignerServiceInfo,
  Assignment,
  AssignmentMetricsSource,
  ClerkData,
  ClientRequest,
  Generation,
  Incarnation,
  SliceSetImpl,
  SliceletData,
  SliceletState
}
import com.databricks.dicer.common.testing.{
  DicerAppIdentifierTestUtils,
  InternalDicerTestEnvironment,
  TestAssigner,
  SliceTestUtils
}
import com.databricks.caching.util.Lock.withLock
import com.databricks.common.status.{ProbeStatus, ProbeStatuses, ProbeStatusSource}
import com.databricks.dicer.assigner.{ProposedSliceAssignment, TargetMetricsUtils}
import com.databricks.dicer.assigner.conf.DicerAssignerConf
import com.databricks.dicer.assigner.config.InternalTargetConfig.HealthWatcherTargetConfig
import com.databricks.dicer.assigner.config.{InternalTargetConfig, InternalTargetConfigMap}
import com.databricks.dicer.common.TargetName
import com.databricks.dicer.common.test.SliceletTestDataP
import com.databricks.dicer.common.test.SliceletTestDataP.SliceletDebugNameTestCaseP
import com.databricks.dicer.external.SliceletSuite.ASSIGNER_CLUSTER_URI
import com.databricks.dicer.friend.Squid
import com.databricks.rpc.tls.TLSOptions
import com.databricks.rpc.testing.TestTLSOptions
import com.databricks.testing.DatabricksTest

/**
 * Abstract class for Slicelet tests. This class contains the test cases that apply to both the
 * Scala and Rust implementations. It should be extended with a trait for cluster location and
 * location information (see, e.g., [[SliceletSuiteWithLocalKnownCluster]]), and with the class for
 * the implementation type.
 *
 * See also [[com.databricks.dicer.assigner.AssignerSuite]] for tests involving multiple Slicelets
 * with and without location info.
 */
abstract class SliceletSuiteBase extends DatabricksTest with TestName {

  /** Language-neutral Slicelet test data shared with the Rust tests, such as debug-name cases. */
  private val TEST_DATA: SliceletTestDataP =
    loadTestData[SliceletTestDataP]("dicer/common/test/data/slicelet_test_data.textproto")

  /** A UUID unique to this test case in this test process. */
  private var testCaseUuid: UUID = _

  /**
   * Whether [[SliceletConf.watchFromDataPlane]] should be set to true or false for the Slicelets.
   */
  protected val watchFromDataPlane: Boolean

  /**
   * The cluster URI that WhereAmI is expected to report for Slicelets in this suite, or "" if
   * unknown.
   */
  protected val expectedWhereAmIClusterUri: String

  /**
   * The client language (e.g. "Scala", "Rust") the implementation under test is expected to report
   * in the `language` label of `dicer_client_build_info`.
   */
  protected def expectedClientLanguage: String

  /** The value to set for the `LOCATION` environment variable to indicate the cluster location. */
  protected def locationEnvVarJson: String

  /** Assigner config used by all test environments in this suite. */
  private val sharedSliceletTestAssignerConfig: TestAssigner.Config =
    SliceletSuiteBase.sharedSliceletTestAssignerConfig

  /** Readiness shared by Slicelet suite variants running in the same process. */
  protected val readinessStatus: WatchValueCell[ProbeStatus] = SliceletSuiteBase.readinessStatus

  /** Shared environment; each test uses a unique target name for isolation. */
  protected val testEnv: InternalDicerTestEnvironment = SliceletSuiteBase.testEnv

  /** The number of Slicelets that have been created in the current test case. */
  private var numSlicelets: Int = 0

  override def beforeEach(): Unit = {
    testCaseUuid = UUID.randomUUID()
    numSlicelets = 0
    // Restore readiness to OK before each test, since a prior test may have flipped it to
    // not-ready.
    readinessStatus.setValue(ProbeStatuses.ok("dicer-test"))
  }

  /**
   * Configures the process-wide App Identifier source to return an App Identifier with the given
   * `name` and `instanceId`.
   *
   * The configured identifier is not restored afterwards, so it stays visible to every test case
   * that runs later in this process.
   */
  // TODO(<internal bug>): AppConf only exposes a process-global test seam, which creates a
  // structural mismatch with how app identifiers are used in production. In production a Slicelet's
  // app instance corresponds to its target, but this seam sets a single app instance for the whole
  // process, while each test case deliberately uses a unique target to isolate target-specific
  // state. We therefore cannot emulate that correspondence here: the configured app instance is a
  // fixed constant unrelated to any test's target. Once AppConf supports scoped test utilities,
  // this can configure an app identifier scoped to the calling test, and that test can set an app
  // instance matching its target.
  protected def configureAppIdentifierForTest(name: String, instanceId: String): Unit

  /**
   * Configures the process-wide App Identifier source to yield no App Identifier, as is the case
   * for an unassigned warmpool pod or a process without the app-metadata mount.
   *
   * See the note on [[configureAppIdentifierForTest]] about the process-global seam.
   */
  protected def clearAppIdentifierForTest(): Unit

  /**
   * The default collection of extra environment variables (in addition to the current process's
   * environment variables) to provide to the Slicelet.
   */
  protected def defaultExtraEnvVars: Map[String, String] = {
    Map("LOCATION" -> locationEnvVarJson)
  }

  /**
   * Returns a unique and safe Target name for each test case.
   */
  override def getSafeName: String = {
    // We append a random suffix to avoid interference between runs of the same test case in
    // different processes. See <internal bug> for more detail.
    getSuffixedSafeName(s"${testCaseUuid.toString.take(5)}")
  }

  /**
   * Creates and returns a Slicelet in the given `internalTestEnv` with the given configuration
   * parameters.
   *
   * @param enableRateLimitingOverrideOpt Whether to force the Slicelet's watch requests to be
   *                                      rate-limited. Leave it [[None]] to have the Slicelet fall
   *                                      back to the default policy in its implementation.
   * @param enableRateLimitingFeatureRollout Whether the Slicelet's watch rate-limiting rollout flag
   *                                         resolves as enabled for its target. When false, the
   *                                         Slicelet resolves the process-wide flag.
   */
  // The test environment is in a separate parameter list so that default values in the second
  // list (e.g. extraDbConfFlags) can reference it. Scala does not allow default expressions of
  // an abstract method to reference earlier parameters in the same parameter list.
  protected def createSlicelet(internalTestEnv: InternalDicerTestEnvironment)(
      sliceletHostname: Option[String] = Some(generateSliceletHostname()),
      sliceletUuid: Option[String] = Some(UUID.randomUUID().toString),
      sliceletKubernetesNamespace: Option[String] = Some("localhost-namespace"),
      branch: Option[String] = None,
      extraDbConfFlags: Map[String, Any] = Map(
        "databricks.dicer.assigner.host" -> "localhost",
        "databricks.dicer.assigner.rpc.port" -> internalTestEnv.getAssignerPort
      ),
      extraEnvVars: Map[String, String] = defaultExtraEnvVars,
      useFakeReadinessProvider: Boolean = false,
      enableRateLimitingOverrideOpt: Option[Boolean] = Some(false),
      enableRateLimitingFeatureRollout: Boolean = false): SliceletHarness

  /** Generates a unique hostname to use for a Slicelet. */
  protected def generateSliceletHostname(): String = {
    // Replace ':' with '-' in the slicelet host name since URI cannot parse names with ':' in them.
    val hostname: String = s"$defaultTarget-$numSlicelets".replace(':', '-')
    numSlicelets += 1
    hostname
  }

  /** Returns the expected resource address for the given port. */
  protected def createTestSquid(selfPort: Int): Squid = {
    SliceTestUtils.createTestSquid(s"https://localhost:$selfPort")
  }

  /** Returns whether `slicelet` believes `key` is currently assigned to it. */
  protected def isAssigned(slicelet: SliceletHarness, key: SliceKey): Boolean = {
    Using.resource(slicelet.createHandle(key))(
      (_: SliceletHarness.SliceKeyHandle).isAssignedContinuously
    )
  }

  /**
   * Factory that creates a target with the given optional cluster URI and name. Used in this suite
   * to create a [[defaultTarget]] for each test case.
   */
  protected def targetFactory: (Option[URI], String) => Target

  /**
   * (Default) Target identifier to use for Slicelets for each test. This is the Target identifier
   * that would be created via the public API (and thus, not have any cluster URI information).
   */
  protected def defaultTarget: Target = targetFactory(None, getSafeName)

  /**
   * Returns the expected Target identifier that the Slicelet uses internally for the
   * [[defaultTarget]].
   *
   * This is useful for tests which e.g. check Slicelet metrics and need to supply the expected
   * Target identifier that the Slicelet is using for itself.
   */
  protected def expectedSliceletTargetIdentifier: Target

  /**
   * Returns the expected Target identifier that the Assigner uses internally to reference the
   * [[defaultTarget]]. Assigners canonicalize target identifiers to omit the cluster URI if the
   * cluster URI is the same as the Assigner's, and include the cluster URI otherwise.
   *
   * This is useful when performing operations like freezing assignments in the Assigner, where
   * tests need to refer to the target in the same way that the Assigner does.
   */
  protected def expectedAssignerCanonicalizedTargetIdentifier: Target

  /**
   * Sets the readiness status that the Slicelet under test observes. Each implementation drives its
   * own readiness source, so the change is picked up asynchronously; tests assert Slicelet state
   * with a waiter.
   */
  protected def setReadinessProbeStatusSource(status: ProbeStatus): Unit

  /**
   * Helper to set and freeze the assignment at the Assigner in the given `internalTestEnv` for the
   * [[defaultTarget]] which uses the correct Assigner canonicalized Target identifier.
   */
  protected def setAndFreezeAssignment(
      internalTestEnv: InternalDicerTestEnvironment,
      proposal: SliceMap[ProposedSliceAssignment]): Future[Assignment] = {
    internalTestEnv.testAssigner
      .setAndFreezeAssignment(expectedAssignerCanonicalizedTargetIdentifier, proposal)
  }

  /**
   * Helper to get the latest slicelet watch request of the Assigner in the given `internalTestEnv`
   * for the [[defaultTarget]].
   */
  protected def getLatestSliceletWatchRequest(
      internalTestEnv: InternalDicerTestEnvironment): Option[ClientRequest] = {
    internalTestEnv.testAssigner
      .getLatestSliceletWatchRequest(expectedAssignerCanonicalizedTargetIdentifier)
      .map {
        case (_: RequestHeaders, req: ClientRequest) => req
      }
  }

  /**
   * Helper to get the latest slicelet watch request of the Assigner in the given `internalTestEnv`
   * for the [[defaultTarget]] and `squid`.
   */
  protected def getLatestSliceletWatchRequest(
      internalTestEnv: InternalDicerTestEnvironment,
      squid: Squid): Option[ClientRequest] = {
    internalTestEnv.testAssigner
      .getLatestSliceletWatchRequest(expectedAssignerCanonicalizedTargetIdentifier, squid)
      .map {
        case (_: RequestHeaders, req: ClientRequest) => req
      }
  }

  /**
   * Reads and returns the value of the Prometheus metric with the given name and labels.
   *
   * For histograms, append "_count" or "_sum" to the metric name as needed.
   *
   * Returns zero if the metric has never been recorded with this set of label values.
   */
  protected def readPrometheusMetric(metricName: String, labels: Vector[(String, String)]): Double

  /**
   * Returns the latest assignment generation number for [[expectedSliceletTargetIdentifier]] and
   * the given assigner service info.
   *
   * @param assignerServiceInfo The service info of the Assigner that generated the assignment.
   */
  private def getLatestGenerationNumber(assignerServiceInfo: AssignerServiceInfo): Double = {
    readPrometheusMetric(
      "dicer_assignment_latest_generation_number",
      targetAndSourceMetricLabels ++ Vector(
        "assignerName" -> assignerServiceInfo.name,
        "assignerInstanceId" -> assignerServiceInfo.instanceId
      )
    )
  }

  /**
   * Returns the latest assignment store incarnation for [[expectedSliceletTargetIdentifier]] and
   * the given assigner service info.
   *
   * @param assignerServiceInfo The service info of the Assigner that generated the assignment.
   */
  private def getLatestIncarnationNumber(assignerServiceInfo: AssignerServiceInfo): Double = {
    readPrometheusMetric(
      "dicer_assignment_latest_store_incarnation",
      targetAndSourceMetricLabels ++ Vector(
        "assignerName" -> assignerServiceInfo.name,
        "assignerInstanceId" -> assignerServiceInfo.instanceId
      )
    )
  }

  /** Reads the value of the `dicer_slicelet_slicekeyhandles_created_total` metric for `target`. */
  def getSliceKeyHandlesCreatedMetric: Double = {
    readPrometheusMetric("dicer_slicelet_slicekeyhandles_created_total", targetMetricLabels)
  }

  /** Reads the value of the `dicer_slicelet_slicekeyhandles_outstanding` metric for `target`. */
  def getSliceKeyHandlesOutstandingMetric: Double = {
    readPrometheusMetric("dicer_slicelet_slicekeyhandles_outstanding", targetMetricLabels)
  }

  /** Returns the expected labels for Prometheus metrics broken down by target. */
  protected def targetMetricLabels: Vector[(String, String)] = {
    Vector(
      "targetCluster" -> expectedSliceletTargetIdentifier.getTargetClusterLabel,
      "targetName" -> expectedSliceletTargetIdentifier.getTargetNameLabel,
      "targetInstanceId" -> expectedSliceletTargetIdentifier.getTargetInstanceIdLabel
    )
  }

  /** Returns the expected labels for Prometheus metrics broken down by target and source. */
  protected def targetAndSourceMetricLabels: Vector[(String, String)] = {
    targetMetricLabels :+ ("source" -> AssignmentMetricsSource.Slicelet.toString)
  }

  /** Returns the counter value for this `state`. */
  protected def getSliceletStateCount(state: SliceletDataP.State): Double = {
    readPrometheusMetric(
      "dicer_slicelet_current_state_total",
      targetMetricLabels :+ ("state" -> state.toString)
    )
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

  /** Waits for an assignment to be delivered to `slicelet` in which it is assigned `key`. */
  def waitForAssignment(slicelet: SliceletHarness, key: SliceKey): Unit = {
    AssertionWaiter("Waiting for assignment").await {
      assert(slicelet.assignedSlices.exists(_.contains(key)))
    }
  }

  /** Waits for an assignment to be delivered to `slicelet` in which it is not assigned `key`. */
  def waitForUnassigned(slicelet: SliceletHarness, key: SliceKey): Unit = {
    AssertionWaiter(s"Waiting for key $key being unassigned on $slicelet").await {
      assert(!slicelet.assignedSlices.exists(_.contains(key)))
    }
  }

  /**
   * Waits for an assignment with generation at least `generation` to be delivered to `slicelet`.
   */
  def waitForGenerationAtLeast(slicelet: SliceletHarness, generation: Generation): Unit = {
    AssertionWaiter(s"Waiting for an assignment with generation at least $generation").await {
      val assignmentOpt: Option[Assignment] = slicelet.latestAssignmentOpt
      assert(assignmentOpt.exists { assignment: Assignment =>
        assignment.generation >= generation
      })
    }
  }

  /**
   * Gets the [[Squid]] with the given port if one exists in the assignment for the
   * [[defaultTarget]] generated by the Assigner in the given `internalTestEnv`.
   */
  private def getSquidWithPort(internalTestEnv: InternalDicerTestEnvironment, port: Int): Squid = {
    val squids: Set[Squid] = TestUtils
      .awaitResult(
        internalTestEnv.testAssigner
          .getAssignment(expectedAssignerCanonicalizedTargetIdentifier),
        Duration.Inf
      )
      .get
      .assignedResources
    val squidOpt = squids.find(_.resourceAddress.uri.getPort == port)
    assert(squidOpt.nonEmpty, s"Could not find Squid with port $port")
    squidOpt.get
  }

  /**
   * Waits for a SQUID with the given port number to exist in the assignment for the
   * [[defaultTarget]] generated by the Assigner in the given `internalTestEnv`, and returns it.
   */
  protected def waitForSquidWithPort(
      internalTestEnv: InternalDicerTestEnvironment,
      port: Int): Squid = {
    AssertionWaiter(s"Wait for assignment to contain SQUID with port $port").await {
      getSquidWithPort(internalTestEnv, port)
    }
  }

  /**
   * Waits for any SQUID to exist in the assignment for the [[defaultTarget]] generated by the
   * Assigner in the given `internalTestEnv`, and returns it.
   */
  protected def waitForAnySquid(internalTestEnv: InternalDicerTestEnvironment): Squid = {
    AssertionWaiter(s"Wait for assignment to contain any SQUID").await {
      val squidOpt: Option[Squid] = allSquidsInAssignment(internalTestEnv).headOption
      assert(squidOpt.nonEmpty)
      squidOpt.get
    }
  }

  /**
   * Returns all SQUIDs in the current assignment for the [[defaultTarget]] generated by the
   * Assigner in the given `internalTestEnv`.
   */
  private def allSquidsInAssignment(internalTestEnv: InternalDicerTestEnvironment): Set[Squid] = {
    TestUtils
      .awaitResult(
        internalTestEnv.testAssigner
          .getAssignment(expectedAssignerCanonicalizedTargetIdentifier),
        Duration.Inf
      )
      .get
      .assignedResources
  }

  /**
   * Waits for the Slicelet with the given [[Squid]] in the given `internalTestEnv` to report the
   * expected state.
   */
  private def awaitSliceletReported(
      internalTestEnv: InternalDicerTestEnvironment,
      squid: Squid,
      expectedState: SliceletState): Unit = {
    AssertionWaiter(s"Wait for $squid to report $expectedState state").await {
      val requestOpt: Option[ClientRequest] =
        getLatestSliceletWatchRequest(internalTestEnv, squid)
      assert(requestOpt.nonEmpty)
      requestOpt.get.subscriberData match {
        case sliceletData: SliceletData =>
          assert(sliceletData.state == expectedState)
        case other =>
          fail(s"Expected SliceletData but got ${other.getClass.getSimpleName}")
      }
    }
  }

  /**
   * Waits for the Slicelets identified by the given `squids` in the given `internalTestEnv` to be
   * part of an assignment.
   */
  private def assertAndWaitForSliceletsToBeAssigned(
      internalTestEnv: InternalDicerTestEnvironment,
      squids: Set[Squid]): Unit = {
    AssertionWaiter(s"Wait for Slicelets in $squids to be assigned").await {
      val assignmentOpt: Option[Assignment] =
        TestUtils.awaitResult(
          internalTestEnv.testAssigner
            .getAssignment(expectedAssignerCanonicalizedTargetIdentifier),
          Duration.Inf
        )
      assert(assignmentOpt.nonEmpty)
      assert(
        assignmentOpt.get.assignedResources == squids,
        s"Expected all Slicelets in $squids to be assigned, but got " +
        s"${assignmentOpt.get.assignedResources}"
      )
    }
  }

  test("Slicelet records valid client version") {
    // Test plan: Verify that the client versions are reported for a Slicelet.

    // Setup: create a Slicelet with a conf that has a valid branch.
    createSlicelet(testEnv)(
      branch = Some(
        "test_client_version_customer_2024-09-13_17.05.12Z_test-branch-name_ffff9654_1957847387"
      )
    )

    val buildInfoMetricLabels: Vector[(String, String)] =
      targetAndSourceMetricLabels :+ ("language" -> expectedClientLanguage)

    // Verify: the client version is reported correctly for a valid branch.
    assert(readPrometheusMetric("dicer_client_build_info", buildInfoMetricLabels) == 1)
    assert(
      readPrometheusMetric("dicer_client_commit_timestamp", targetAndSourceMetricLabels) ==
      1726247112000L
    )
  }

  test("Slicelet records invalid client version") {
    // Test plan: Verify that the client versions are reported for a Slicelet.

    // Setup: create a Slicelet with a conf that has an invalid branch.
    createSlicelet(testEnv)(
      branch = Some("test_client_version_invalid_customer_2024-09-13_ff^f9654_1957847387")
    )

    val buildInfoMetricLabels: Vector[(String, String)] =
      targetAndSourceMetricLabels :+ ("language" -> expectedClientLanguage)

    // Verify: the client version is reported correctly for an invalid branch.
    assert(readPrometheusMetric("dicer_client_build_info", buildInfoMetricLabels) == 1)
    assert(readPrometheusMetric("dicer_client_commit_timestamp", targetAndSourceMetricLabels) == 0L)
  }

  test("Test debug name") {
    // Test plan: Check that the slicelet debug name is extracted as expected with a few examples.

    // Figure out the current Slicelet number, since the debug name for every Slicelet is prefixed
    // with "S$num-" for a sequential `num` value.
    val debugNamePattern: Regex = """^S(\d+)-.*$""".r
    val debugName: String = SliceletImpl.getDebugName(Target("foo"), hostName = "bar")
    var num: Long = debugName match {
      case debugNamePattern(num: String) => num.toLong
    }

    val target = Target("test-target")
    for (testCase: SliceletDebugNameTestCaseP <- TEST_DATA.sliceletDebugNameTestCases) {
      num += 1
      assert(
        SliceletImpl.getDebugName(target, hostName = testCase.getHostname)
        == s"S$num${testCase.getExpectedDebugNameSuffix}"
      )
    }
  }

  test("SliceletConf without host name") {
    // Test plan: Verify that an IllegalArgumentException is thrown when attempting to create a
    // Slicelet using a configuration without a host name.
    assertThrow[IllegalArgumentException]("Unable to determine Slicelet host name.") {
      createSlicelet(testEnv)(sliceletHostname = None)
    }
  }

  test("SliceletConf without UUID") {
    // Test plan: Verify that an IllegalArgumentException is thrown when attempting to create a
    // Slicelet using a configuration without a UID.

    // Create Slicelet without UID.
    assertThrow[IllegalArgumentException]("Unable to determine Slicelet UUID") {
      createSlicelet(testEnv)(sliceletUuid = None)
    }
  }

  test("SliceletConf without Kubernetes namespace") {
    // Test plan: Verify that an IllegalArgumentException is thrown when attempting to create a
    // Slicelet using a configuration without a Kubernetes namespace.

    // Create Slicelet without kubernetes namespace.
    assertThrow[IllegalArgumentException](
      "Unable to determine Kubernetes namespace"
    ) {
      createSlicelet(testEnv)(sliceletKubernetesNamespace = None)
    }
  }

  test("SliceletConf with hostname from POD_IP environment variable") {
    // Test plan: Verify that the hostname is taken from the POD_IP environment variable if not
    // explicitly specified.
    val slicelet: SliceletHarness = createSlicelet(testEnv)(
      sliceletHostname = None,
      extraEnvVars = defaultExtraEnvVars ++ Map("POD_IP" -> "12.34.56.78")
    )
    slicelet.start(selfPort = 1234, listenerOpt = None)

    val squid: Squid = waitForAnySquid(testEnv)
    assert(squid.resourceAddress.uri.getHost == "12.34.56.78")

    slicelet.stop()
  }

  test("SliceletConf with UUID from POD_UID environment variable") {
    // Test plan: Verify that the UUID is taken from the POD_UID environment variable if not
    // explicitly specified.
    val uuid: UUID = UUID.randomUUID()
    val slicelet: SliceletHarness = createSlicelet(testEnv)(
      sliceletUuid = None,
      extraEnvVars = defaultExtraEnvVars ++ Map("POD_UID" -> uuid.toString)
    )
    slicelet.start(selfPort = 1234, listenerOpt = None)

    val squid: Squid = waitForAnySquid(testEnv)
    assert(squid.resourceUuid == uuid)

    slicelet.stop()
  }

  test("SliceletConf with Kubernetes namespace from NAMESPACE environment variable") {
    // Test plan: Verify that the Kubernetes namespace is taken from the NAMESPACE environment
    // variable if not explicitly specified.
    val slicelet: SliceletHarness = createSlicelet(testEnv)(
      sliceletKubernetesNamespace = None,
      extraEnvVars = defaultExtraEnvVars ++ Map("NAMESPACE" -> "namespace-from-env-var")
    )
    slicelet.start(selfPort = 1234, listenerOpt = None)

    waitForAnySquid(testEnv)
    val request: ClientRequest = getLatestSliceletWatchRequest(testEnv).get
    val sliceletData: SliceletData = request.subscriberData match {
      case data: SliceletData => data
      case ClerkData => fail(s"Expected SliceletData, got ClerkData: $request")
    }
    assert(sliceletData.kubernetesNamespace == "namespace-from-env-var")

    slicelet.stop()
  }

  test("SliceletConf with SSL argument overrides") {
    // Test plan: Verify that the SliceletConf correctly overrides the SSL arguments. Verify this
    // by creating a SliceletConf with overridden SSL arguments and checking that the overridden
    // SSL arguments are used.

    val rawConf: Config = TestClientUtils.createAllowMultipleClientsConfig()
    val sliceletConf = new ProjectConfByName("test", rawConf) with SliceletConf {
      override protected def dicerTlsOptions: Option[TLSOptions] =
        TestTLSOptions.clientTlsOptionsOpt

      // Override the ssl arguments.
      override protected def dicerClientTlsOptions: Option[TLSOptions] = Some(
        TestTLSOptions.clientWithServiceIdentityTlsOptions
      )

      override protected def dicerServerTlsOptions: Option[TLSOptions] = Some(
        TestTLSOptions.serverWithServiceIdentityTlsOptions
      )
    }
    assertResult(Some(TestTLSOptions.clientWithServiceIdentityTlsOptions))(
      sliceletConf.getDicerClientTlsOptions
    )
    assertResult(Some(TestTLSOptions.serverWithServiceIdentityTlsOptions))(
      sliceletConf.getDicerServerTlsOptions
    )
  }

  test("Slicelet reports terminating on shutdown") {
    // Test plan: Create two Slicelets. Provide the assigner with an assignment and ensure that both
    // the Slicelet receives the assignment. Simulate a shutdown trigger ie. set TERMINATING state
    // in slicelet1 and verify eventually slicelet2 has the assignment for a key previously assigned
    // to slicelet1.
    val slicelet1: SliceletHarness = createSlicelet(testEnv)()
    slicelet1.start(selfPort = 1111, listenerOpt = None)
    val slicelet2: SliceletHarness = createSlicelet(testEnv)()
    slicelet2.start(selfPort = 2222, listenerOpt = None)

    // Look up the SQUIDs for the two Slicelets.
    val squid1: Squid = waitForSquidWithPort(testEnv, 1111)
    val squid2: Squid = waitForSquidWithPort(testEnv, 2222)

    // Wait for both slicelets to receive an assignment.
    AssertionWaiter("Wait for both slicelets to receive an assignment").await {
      assert(slicelet1.hasReceivedAssignment)
      assert(slicelet2.hasReceivedAssignment)
    }

    // Simulate a shutdown on slicelet1.
    logger.info(s"Terminating $slicelet1")
    slicelet1.setTerminatingState()

    // Eventually the status reported in slicelet1 should be TERMINATING.
    AssertionWaiter("Wait for the termination of slicelet1").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid1)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }

      assert(sliceletData.squid == squid1)
      assert(sliceletData.state == SliceletState.Terminating)
    }

    // slicelet2 should now own all the assignments.
    AssertionWaiter("Wait for slicelet2 to be assigned all Slices").await {
      val assignmentOpt1: Option[Assignment] =
        TestUtils.awaitResult(
          testEnv.testAssigner.getAssignment(expectedAssignerCanonicalizedTargetIdentifier),
          Duration.Inf
        )
      assert(assignmentOpt1.nonEmpty)
      assert(assignmentOpt1.get.assignedResources == Set(squid2))

      val assignmentOpt2: Option[Assignment] = slicelet2.latestAssignmentOpt
      assert(assignmentOpt2.nonEmpty)
      assert(assignmentOpt2.get.assignedResources == Set(squid2))
    }

    slicelet1.stop()
    slicelet2.stop()
  }

  test("Slicelet removes gauges for a target after assigner service info change") {
    // Test plan: Verify that the Slicelet removes gauges for a target after the assigner service
    // info changes. Verify this by recording metrics for one target under an initial assigner
    // service info, restarting the Assigner with a different assigner service info, and checking
    // that the stale metrics are removed.

    // Setup: Initialize an assigner with the initial service info and create a slicelet.
    val initialServiceInfo =
      AssignerServiceInfo(name = "test-assigner-1", instanceId = "test-instance-1")
    val changedServiceInfo =
      AssignerServiceInfo(name = "test-assigner-2", instanceId = "test-instance-2")
    var localTestEnvOpt: Option[InternalDicerTestEnvironment] = None
    var sliceletOpt: Option[SliceletHarness] = None

    try {
      val localTestEnv = InternalDicerTestEnvironment.create(
        TestAssigner.Config.create(
          assignerConf = new DicerAssignerConf(
            Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
          ),
          assignerServiceInfoOpt = Some(initialServiceInfo)
        ),
        assignerClusterUri = ASSIGNER_CLUSTER_URI
      )
      localTestEnvOpt = Some(localTestEnv)
      val slicelet: SliceletHarness = createSlicelet(localTestEnv)()
      sliceletOpt = Some(slicelet)
      slicelet.start(selfPort = 1234, listenerOpt = None)

      AssertionWaiter("Slicelet records initial Assigner metrics").await {
        assert(getLatestGenerationNumber(initialServiceInfo) > 0)
        assert(getLatestIncarnationNumber(initialServiceInfo) == 1)
      }

      // Setup: Restart the assigner with a different assigner service info.

      localTestEnv.restartAssigner(
        index = 0,
        TestAssigner.Config.create(
          assignerConf = new DicerAssignerConf(
            Configs.parseMap("databricks.dicer.assigner.storeIncarnation" -> 1L)
          ),
          designatedDicerAssignerRpcPort = Some(localTestEnv.getAssignerPort),
          assignerServiceInfoOpt = Some(changedServiceInfo)
        )
      )

      AssertionWaiter("Slicelet records new metrics and removes old gauges").await {
        assert(getLatestGenerationNumber(changedServiceInfo) > 0)
        assert(getLatestIncarnationNumber(changedServiceInfo) == 1)
        assert(getLatestGenerationNumber(initialServiceInfo) == 0)
        assert(getLatestIncarnationNumber(initialServiceInfo) == 0)
      }
    } finally {
      // Cleanup: Stop the slicelet and test environment.
      sliceletOpt.foreach((_: SliceletHarness).stop())
      localTestEnvOpt.foreach((_: InternalDicerTestEnvironment).stop())
    }
  }

  test("Slicelet tracks generation and incarnation") {
    // Test plan: Verify that the slicelet tracks latest generation and incarnation correctly, and
    // that the assigner service info is correctly propagated to the metrics. Verify this by
    // creating an initial assignment, verifying the initial values, updating the assignment, and
    // verifying the metrics are updated correctly.
    val assignmentMetricLabels: Vector[(String, String)] =
      targetAndSourceMetricLabels ++ Vector(
        "assignerName" -> SliceletSuite.TEST_ASSIGNER_SERVICE_INFO.name,
        "assignerInstanceId" -> SliceletSuite.TEST_ASSIGNER_SERVICE_INFO.instanceId
      )

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze).
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    val initialAssignment =
      TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)

    AssertionWaiter("Slicelet has recorded generation of initial assignment").await {
      assert(
        Incarnation(
          getLatestIncarnationNumber(SliceletSuite.TEST_ASSIGNER_SERVICE_INFO).toLong
        ) == initialAssignment.generation.incarnation
      )
      assert(
        UnixTimeVersion(
          getLatestGenerationNumber(SliceletSuite.TEST_ASSIGNER_SERVICE_INFO).toLong
        ) == initialAssignment.generation.number
      )
      assert(
        readPrometheusMetric(
          "dicer_assignment_number_new_generations_total",
          assignmentMetricLabels
        ) == 1
      )
    }

    // Look up the SQUID for the Slicelet.
    val squid: Squid = waitForAnySquid(testEnv)

    // Create a second proposal to ensure the metrics are updated correctly.
    val secondProposal = createProposal(
      ("" -- "Dori") -> Seq("Pod2"),
      ("Dori" -- "Kili") -> Seq("Pod0"),
      ("Kili" -- "Nori") -> Seq(squid),
      ("Nori" -- "Ori") -> Seq(squid),
      ("Ori" -- ∞) -> Seq("Pod3")
    )
    val waitForAssignment =
      TestUtils.awaitResult(setAndFreezeAssignment(testEnv, secondProposal), Duration.Inf)

    AssertionWaiter("Slicelet has recorded generation of new assignment").await {
      assert(
        UnixTimeVersion(
          getLatestGenerationNumber(SliceletSuite.TEST_ASSIGNER_SERVICE_INFO).toLong
        ) == waitForAssignment.generation.number
      )
      assert(
        readPrometheusMetric(
          "dicer_assignment_number_new_generations_total",
          assignmentMetricLabels
        ) == 2
      )
    }
  }

  test("Calling start multiple times fails") {
    // Test plan: Verify that the Slicelet can only be started once.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    assertThrow[IllegalStateException]("must be stopped to start") {
      try {
        slicelet.start(selfPort = 1234, listenerOpt = None)
      } catch {
        case e: CompletionException => throw e.getCause
      }
    }
  }

  test("First assignment with Slicelet") {
    // Test plan: Create a Slicelet and assigner. Provide the assigner with a single assignment
    // and ensure that the Slicelet receives the assignment. Check a key with isAffinitizedKey.
    // Also, check that onChangedSlices was correctly called.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()

    val listener = new LoggingListener(slicelet)
    slicelet.start(selfPort = 1234, Some(listener))
    val address: Squid = waitForSquidWithPort(testEnv, 1234)
    val proposal = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq(address),
      (fp("Kili") -- fp("Nori")) -> Seq(address),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    val assignment: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(testEnv, proposal),
      Duration.Inf
    )

    // Wait for the assignment to show up.
    waitForAssignment(slicelet, fp("Kili"))
    logger.info(s"Received assignment $slicelet")

    // Check the log.
    listener.waitForEntry(SliceSetImpl(fp("Fili") -- fp("Nori")))

    // Check the state.
    val currentSlices: Seq[Slice] = slicelet.assignedSlices
    logger.info(s"Current slices = $currentSlices")
    assert(slicelet.latestAssignmentOpt.contains(assignment))
    assert(
      SliceSetImpl(currentSlices) == SliceSetImpl(
        assignment.sliceMap.entries(2).slice,
        assignment.sliceMap.entries(3).slice
      )
    )
    slicelet.stop()
  }

  test("Determine changed slices") {
    // Test plan: Create some existing and new Slices and check that the determination of added and
    // removed slices is done correctly.

    val existingSlices = SliceSetImpl(20 -- 40, 60 -- 80)

    /**
     * Checks that given `existingSlices` and `newSlices`, `determineChangedSlices` computes
     * the added and removed ranges correctly as `expectedAddedSlices` and `expectedRemovedSlices`,
     * respectively.
     */
    def checkChangedSlices(
        newSlices: SliceSetImpl,
        expectedAddedSlices: SliceSetImpl,
        expectedRemovedSlices: SliceSetImpl): Unit = {
      val (removed, added): (SliceSetImpl, SliceSetImpl) =
        SliceSetImpl.diff(existingSlices, newSlices)
      logger.info(s"Added: $added, Removed: $removed")
      assert(expectedAddedSlices == added)
      assert(expectedRemovedSlices == removed)
    }

    // Same slices.
    val newSlices1 = SliceSetImpl(20 -- 40, 60 -- 80)
    checkChangedSlices(newSlices1, SliceSetImpl.empty, SliceSetImpl.empty)

    // New slices are not intersecting on high or low.
    val newSlices2 = SliceSetImpl(10 -- 15, 85 -- 90)
    checkChangedSlices(
      newSlices2,
      SliceSetImpl(10 -- 15, 85 -- 90),
      SliceSetImpl(20 -- 40, 60 -- 80)
    )

    // Intersects at low and high end.
    val newSlices3 = SliceSetImpl(15 -- 25, 70 -- 85)
    checkChangedSlices(
      newSlices3,
      SliceSetImpl(15 -- 20, 80 -- 85),
      SliceSetImpl(25 -- 40, 60 -- 70)
    )

    // Subsumed or subsumes slice.
    val newSlices4 = SliceSetImpl(25 -- 35, 55 -- 85)
    checkChangedSlices(
      newSlices4,
      SliceSetImpl(55 -- 60, 80 -- 85),
      SliceSetImpl(20 -- 25, 35 -- 40)
    )
  }

  test("Multiple assignments") {
    // Test plan: Create a Slicelet and assigner. Provide the assigner with a single assignment
    // and ensure that the Slicelet receives the assignment. Check a key with isAffinitizedKey.
    // Also, check that onChangedSlices was correctly called. Then change the assignment and check
    // again.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    val listener = new LoggingListener(slicelet)
    slicelet.start(selfPort = 1234, Some(listener))
    val squid: Squid = slicelet.squid
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- fp("Ori")) -> Seq(squid),
      (fp("Ori") -- ∞) -> Seq("Pod3")
    )
    val assignment1: Assignment =
      TestUtils.awaitResult(setAndFreezeAssignment(testEnv, proposal1), Duration.Inf)

    // Wait for the assignment to show up.
    waitForGenerationAtLeast(slicelet, assignment1.generation)
    logger.info(s"Received assignment $slicelet")

    // Now do some isAssigned checks synchronously since the assignment is now available.
    assert(isAssigned(slicelet, fp("Kili")))
    assert(!isAssigned(slicelet, fp("Ori")))

    // Check the log.
    listener.waitForEntry(SliceSetImpl(fp("Kili") -- fp("Ori")))

    // Change the assignment.
    val proposal2 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq(squid),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    val assignment2: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(testEnv, proposal2),
      Duration.Inf
    )

    // Wait for the assignment to show up.
    waitForAssignment(slicelet, fp("Fili"))
    listener.waitForEntry(SliceSetImpl(fp("Fili") -- fp("Nori")))

    // Check the internal state.
    val currentSlices: Seq[Slice] = slicelet.assignedSlices
    logger.info(s"Current slices = $currentSlices")
    assert(slicelet.latestAssignmentOpt.contains(assignment2))
    assert(
      SliceSetImpl(currentSlices) == SliceSetImpl(
        assignment2.sliceMap.entries(2).slice,
        assignment2.sliceMap.entries(3).slice
      )
    )
    slicelet.stop()
  }

  test("Assignments with multiple replicas") {
    // Test plan: Verify that the Slicelet can accept assignments where each Slice has more than 1
    // replica, and its public APIs behave correctly based on the multi-replica assignment. In
    // addition, verify this with 2 different multi-replica assignments.

    // Setup: 3 Slicelets to involve in the test.
    val slicelet0: SliceletHarness = createSlicelet(testEnv)()
    val slicelet1: SliceletHarness = createSlicelet(testEnv)()
    val slicelet2: SliceletHarness = createSlicelet(testEnv)()

    // Setup: 3 LoggingListeners for the 3 Slicelets respectively.
    val listener0 = new LoggingListener(slicelet0)
    val listener1 = new LoggingListener(slicelet1)
    val listener2 = new LoggingListener(slicelet2)

    slicelet0.start(selfPort = 2345, Some(listener0))
    slicelet1.start(selfPort = 1234, Some(listener1))
    slicelet2.start(selfPort = 3456, Some(listener2))

    val squid0: Squid = waitForSquidWithPort(testEnv, 2345)
    val otherSquid: Squid = waitForSquidWithPort(testEnv, 1234)
    val squid2: Squid = waitForSquidWithPort(testEnv, 3456)

    // Setup: Create and freeze an assignment that contains Slices with multiple replicas.
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq(squid0, otherSquid, squid2),
      (fp("Dori") -- fp("Kili")) -> Seq(squid0, otherSquid),
      (fp("Kili") -- fp("Nori")) -> Seq(otherSquid, squid2),
      (fp("Nori") -- fp("Ori")) -> Seq(squid2, squid0),
      (fp("Ori") -- ∞) -> Seq(squid0)
    )
    setAndFreezeAssignment(testEnv, proposal1)

    // Verify: Wait for all the Slicelets to receive the assignment with replicas. Check whether the
    // Slicelets received the assignments by checking `isAssigned()` for individual keys.
    AssertionWaiter("All Slicelets received assignment with replicas").await {
      assert(isAssigned(slicelet0, ""))
      assert(isAssigned(slicelet1, ""))
      assert(isAssigned(slicelet2, ""))

      assert(isAssigned(slicelet0, fp("Dori")))
      assert(isAssigned(slicelet1, fp("Dori")))
      assert(!isAssigned(slicelet2, fp("Dori")))

      assert(isAssigned(slicelet0, fp("Fili")))
      assert(isAssigned(slicelet1, fp("Fili")))
      assert(!isAssigned(slicelet2, fp("Fili")))

      assert(!isAssigned(slicelet0, fp("Kili")))
      assert(isAssigned(slicelet1, fp("Kili")))
      assert(isAssigned(slicelet2, fp("Kili")))

      assert(isAssigned(slicelet0, fp("Ori")))
      assert(!isAssigned(slicelet1, fp("Ori")))
      assert(!isAssigned(slicelet2, fp("Ori")))
    }

    // Verify: Check the log.
    listener0.waitForEntry(SliceSetImpl("" -- fp("Kili"), fp("Nori") -- ∞))
    listener1.waitForEntry(SliceSetImpl("" -- fp("Nori")))
    listener2.waitForEntry(SliceSetImpl("" -- fp("Dori"), fp("Kili") -- fp("Ori")))

    // Setup: Change the assignment.
    val proposal2 = createProposal(
      ("" -- ∞) -> Seq(squid0, otherSquid, squid2)
    )
    setAndFreezeAssignment(testEnv, proposal2)

    // Verify: Check the new log.
    listener0.waitForEntry(SliceSetImpl("" -- ∞))
    listener1.waitForEntry(SliceSetImpl("" -- ∞))
    listener2.waitForEntry(SliceSetImpl("" -- ∞))

    slicelet0.stop()
    slicelet1.stop()
    slicelet2.stop()
  }

  test("isAssignedContinuously simple") {
    // Test plan: Create an assigner and block assignments. Create a Slicelet and verify that
    // `isAssignedContinuously` returns false with no assignment. Provide the assigner with a single
    // assignment and ensure that the Slicelet receives it. Verify that isAssignedContinuously
    // returns true for a key that is assigned to Slicelet, and false for a key that isn't. This
    // test doesn't really exercise the "continuously" check.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze). Using `blockAssignment` is insufficient in this
    // case because the initial assignment will be queued and can still assign the entire key range
    // to the slicelet. This assignment will pass all `waitForAssignment(slicelet, key)` calls and
    // fail any `!handle.isAssignedContinuously` check before the next assignment arrives.
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    slicelet.start(selfPort = 1234, listenerOpt = None)
    Using.resource(slicelet.createHandle(fp("Nori"))) { handle =>
      assert(!handle.isAssignedContinuously)
    }

    val squid: Squid = slicelet.squid
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- fp("Ori")) -> Seq(squid),
      (fp("Ori") -- ∞) -> Seq("Pod3")
    )
    setAndFreezeAssignment(testEnv, proposal1)
    waitForAssignment(slicelet, fp("Kili"))
    Using.resource(slicelet.createHandle(fp("Nori"))) { handle =>
      assert(handle.isAssignedContinuously)
    }
    Using.resource(slicelet.createHandle(fp(""))) { handle =>
      assert(!handle.isAssignedContinuously)
    }
    slicelet.stop()
  }

  test("isAssignedContinuously true and false") {
    // Test plan:
    // 1. Create a Slicelet and assigner.
    // 2. Provide the assigner with a single assignment and ensure that the Slicelet receives the
    // assignment. Get a handle for a key assigned to Slicelet.
    // 3. Update the assignment but not for the handle's key. Ensure the Slicelet receives the
    // assignment and that `isAssignedContinuously` returns true.
    // 4. Update the assignment, this time for the handle's key. Ensure the Slicelet receives the
    // assignment and that `isAssignedContinuously` now returns false.

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze).
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)

    val squid: Squid = slicelet.squid
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- fp("Ori")) -> Seq(squid),
      (fp("Ori") -- ∞) -> Seq("Pod3")
    )
    setAndFreezeAssignment(testEnv, proposal1)
    waitForAssignment(slicelet, fp("Kili"))
    Using.resource(slicelet.createHandle(fp("Kili"))) { handle =>
      assert(handle.isAssignedContinuously)

      // Dori-Kili reassigned to `resource`, Nori-Ori reassigned to Pod0.
      val proposal2 = createProposal(
        ("" -- fp("Dori")) -> Seq("Pod2"),
        (fp("Dori") -- fp("Kili")) -> Seq(squid),
        (fp("Kili") -- fp("Nori")) -> Seq(squid),
        (fp("Nori") -- fp("Ori")) -> Seq("Pod0"),
        (fp("Ori") -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal2)
      waitForAssignment(slicelet, fp("Dori"))
      assert(handle.isAssignedContinuously)

      // Kili-Nori reassigned to Pod1, Nori-Ori reassigned to resource (the latter is just so that
      // we can use it in `waitForAssignment`).
      val proposal3 = createProposal(
        ("" -- fp("Dori")) -> Seq("Pod2"),
        (fp("Dori") -- fp("Kili")) -> Seq(squid),
        (fp("Kili") -- fp("Nori")) -> Seq("Pod1"),
        (fp("Nori") -- fp("Ori")) -> Seq(squid),
        (fp("Ori") -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal3)
      waitForAssignment(slicelet, fp("Nori"))
      assert(!handle.isAssignedContinuously)
    }
    slicelet.stop()
  }

  test("isAssignedContinuously is false even with assigning back") {
    // Test plan: Create a Slicelet and assigner. Provide the assigner with a single assignment and
    // ensure that the Slicelet receives the assignment. Get a handle for a key assigned to
    // Slicelet. Update the assignment for handle's key, then update it again to assign back to the
    // Slicelet. Verify that `isAssignedContinuously` returns false.

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze).
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = slicelet.squid
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- fp("Ori")) -> Seq(squid),
      (fp("Ori") -- ∞) -> Seq("Pod3")
    )
    setAndFreezeAssignment(testEnv, proposal1)
    waitForAssignment(slicelet, fp("Kili"))
    Using.resource(slicelet.createHandle(fp("Nori"))) { handle =>
      assert(handle.isAssignedContinuously)

      // Nori-Ori reassigned to Pod0.
      val proposal2 = createProposal(
        ("" -- fp("Dori")) -> Seq("Pod2"),
        (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
        (fp("Kili") -- fp("Nori")) -> Seq(squid),
        (fp("Nori") -- fp("Ori")) -> Seq("Pod0"),
        (fp("Ori") -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal2)
      // Nori-Ori assigned back to resource, Dori-Kili reassigned to resource (the latter is just so
      // that we can use it in `waitForAssignment`).
      val proposal3 = createProposal(
        ("" -- fp("Dori")) -> Seq("Pod2"),
        (fp("Dori") -- fp("Kili")) -> Seq(squid),
        (fp("Kili") -- fp("Nori")) -> Seq(squid),
        (fp("Nori") -- fp("Ori")) -> Seq(squid),
        (fp("Ori") -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal3)
      waitForAssignment(slicelet, "Dori")
      assert(!handle.isAssignedContinuously)
    }
    slicelet.stop()
  }

  test("isAssignedContinuously assignment splits") {
    // Test plan: Create a Slicelet and assigner. Provide the assigner with a single assignment and
    // ensure that the Slicelet receives the assignment. Get two handles for two keys assigned to
    // Slicelet. Split the assignment, with one of the keys kept on the same Slicelet, and another
    // moved to a different one. Verify that `isAssignedContinuously` returns true for the former
    // and false for the latter.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = waitForSquidWithPort(testEnv, 1234)
    val proposal1 = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
      (fp("Kili") -- ∞) -> Seq(squid)
    )
    setAndFreezeAssignment(testEnv, proposal1)
    waitForAssignment(slicelet, fp("Kili"))
    Using.Manager { use =>
      val noriHandle = use(slicelet.createHandle(fp("Nori")))
      val oriHandle = use(slicelet.createHandle(fp("Ori")))
      assert(noriHandle.isAssignedContinuously)
      assert(oriHandle.isAssignedContinuously)

      // [Kili, ∞) split into [Kili, Ori) with same resource, and [Ori, ∞) with
      // different resource.
      val proposal2 = createProposal(
        ("" -- fp("Dori")) -> Seq("Pod2"),
        (fp("Dori") -- fp("Kili")) -> Seq("Pod0"),
        (fp("Kili") -- fp("Ori")) -> Seq(squid),
        (fp("Ori") -- ∞) -> Seq("Pod0")
      )
      setAndFreezeAssignment(testEnv, proposal2)
      waitForUnassigned(slicelet, fp("Ori"))
      assert(noriHandle.isAssignedContinuously)
      assert(!oriHandle.isAssignedContinuously)
    }.get
    slicelet.stop()
  }

  test("isAssignedContinuously with assignments containing multiple replicas") {
    // Test plan: Verify that isAssignedContinuously() returns correct results for assignments
    // that map each Slice to multiple resources.

    // Setup: Create the Slicelet being tested.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = slicelet.squid

    // Setup: Initial assignment.
    val proposal1 = createProposal(
      ("" -- fp("Fili")) -> Seq("OtherPod0"), // Unassigned.
      (fp("Fili") -- fp("Nori")) -> Seq(squid, "OtherPod0", "OtherPod1"), // Assigned
      (fp("Nori") -- ∞) -> Seq(squid, "OtherPod0") // Assigned.
    )
    val assignment1: Assignment =
      TestUtils.awaitResult(setAndFreezeAssignment(testEnv, proposal1), Duration.Inf)
    waitForGenerationAtLeast(slicelet, assignment1.generation)

    Using.Manager { use =>
      val doriHandle: SliceletHarness.SliceKeyHandle =
        use(slicelet.createHandle(fp("Dori"))) // In ["", Fili).
      val kiliHandle: SliceletHarness.SliceKeyHandle =
        use(slicelet.createHandle(fp("Kili"))) // In [Fili, Nori).
      val oriHandle: SliceletHarness.SliceKeyHandle =
        use(slicelet.createHandle(fp("Ori"))) // In [Nori, ∞).

      // Verify: based on proposal1.
      assert(!doriHandle.isAssignedContinuously)
      assert(kiliHandle.isAssignedContinuously)
      assert(oriHandle.isAssignedContinuously)

      // Setup: Second assignment.
      val proposal2 = createProposal(
        ("" -- fp("Fili")) -> Seq("OtherPod1"), // Unassigned.
        (fp("Fili") -- fp("Nori")) -> Seq(squid, "OtherPod3"), // Continuously Assigned.
        (fp("Nori") -- ∞) -> Seq("OtherPod0", "OtherPod1") // Become unassigned.
      )
      setAndFreezeAssignment(testEnv, proposal2)
      waitForUnassigned(slicelet, fp("Nori"))

      assert(!doriHandle.isAssignedContinuously) // Continuously unassigned.
      assert(kiliHandle.isAssignedContinuously) // Continuously assigned.
      assert(!oriHandle.isAssignedContinuously) // Become unassigned.

      // Setup: Third assignment.
      val proposal3 = createProposal(
        ("" -- fp("Fili")) -> Seq("OtherPod2"), // Unassigned.
        (fp("Fili") -- fp("Nori")) -> Seq(squid), // Continuously Assigned.
        (fp("Nori") -- ∞) -> Seq(squid, "OtherPod1") // Assigned back.
      )
      setAndFreezeAssignment(testEnv, proposal3)
      waitForAssignment(slicelet, fp("Nori"))

      assert(!doriHandle.isAssignedContinuously) // Continuously unassigned.
      assert(kiliHandle.isAssignedContinuously) // Continuously assigned.
      assert(!oriHandle.isAssignedContinuously) // Though assigned back, not assigned continuously.
    }.get

    slicelet.stop()
  }

  test("Slicelet correctly tracks SliceKeyHandle metrics") {
    // Test plan: Verify that the Slicelet maintains handle metrics correctly. Verify this by
    // creating two slicelets with the same target name, creating and closing SliceKeyHandles, and
    // verifying the counts.
    val slicelet1: SliceletHarness = createSlicelet(testEnv)()
    val slicelet2: SliceletHarness = createSlicelet(testEnv)()
    slicelet1.start(selfPort = 1234, listenerOpt = None)
    slicelet2.start(selfPort = 1234, listenerOpt = None)
    val initialCreatedCount: Double = getSliceKeyHandlesCreatedMetric
    val initialOutstandingCount: Double = getSliceKeyHandlesOutstandingMetric
    Using.Manager { use =>
      use(slicelet1.createHandle("Dori"))
      use(slicelet1.createHandle("Kili"))
      use(slicelet1.createHandle("Ori"))
      use(slicelet2.createHandle("Nori"))
      assert(getSliceKeyHandlesCreatedMetric == initialCreatedCount + 4)
      // Ensure the number of handles outstanding is the number of created -- no handles were closed
      assert(getSliceKeyHandlesOutstandingMetric == initialOutstandingCount + 4)
      assert(getSliceKeyHandlesOutstandingMetric == initialCreatedCount + 4)
    }.get
    assert(getSliceKeyHandlesOutstandingMetric == initialOutstandingCount)

    // Verify that outstanding is negative if a handle is closed twice
    val noriHandle = slicelet2.createHandle("Nori")
    noriHandle.close()
    if (noriHandle.canBeClosedMultipleTimes) {
      noriHandle.close()
      assert(getSliceKeyHandlesCreatedMetric == initialCreatedCount + 5)
      assert(getSliceKeyHandlesOutstandingMetric == initialOutstandingCount - 1)
    }
  }

  test("Slicelet counts load increment calls independently of load values") {
    // Test plan: verify that each load increment call counts once, including nonpositive
    // increments, while creating and closing handles does not change the counter. Exercise the
    // public increment API on reused handles for assigned and unassigned keys.
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val proposal = createProposal(
      ("" -- "Kili") -> Seq(slicelet.squid),
      ("Kili" -- ∞) -> Seq("other_pod")
    )
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, proposal), Duration.Inf)
    waitForAssignment(slicelet, "Dori")

    val metricName = "dicer_slicelet_load_increment_calls_total"
    Using.Manager { use =>
      val assignedHandle = use(slicelet.createHandle("Dori"))
      val unassignedHandle = use(slicelet.createHandle("Nori"))
      assert(assignedHandle.isAssignedContinuously)
      assert(!unassignedHandle.isAssignedContinuously)
      assert(readPrometheusMetric(metricName, targetMetricLabels) == 0)

      assignedHandle.incrementLoadBy(10)
      assignedHandle.incrementLoadBy(20)
      unassignedHandle.incrementLoadBy(1000)
      assert(readPrometheusMetric(metricName, targetMetricLabels) == 3)

      assignedHandle.incrementLoadBy(0)
      unassignedHandle.incrementLoadBy(-1)
      assert(readPrometheusMetric(metricName, targetMetricLabels) == 5)
    }.get
    assert(readPrometheusMetric(metricName, targetMetricLabels) == 5)
  }

  test("SliceKeyHandle.incrementLoadBy") {
    // Test plan: supply positive incremental load to SliceKeyHandle for both assigned and
    // unassigned Slices. Verify that watch requests include the expected load measurements. Note
    // that because of decay from the EWMA counters used internally by the Slicelet, the load
    // measurements received by the Assigner will be less than the supplied load.

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze).
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = slicelet.squid
    val proposal1 = createProposal(
      ("" -- "Kili") -> Seq(squid),
      ("Kili" -- "Nori") -> Seq("Pod0"),
      ("Nori" -- ∞) -> Seq(squid)
    )
    setAndFreezeAssignment(testEnv, proposal1)
    waitForAssignment(slicelet, "")
    Using.Manager { use =>
      // Create handles for two assigned keys (Fili and Ori) and one unassigned key (Kili).
      val doriHandle = use(slicelet.createHandle("Dori"))
      val kiliHandle = use(slicelet.createHandle("Kili"))
      val oriHandle = use(slicelet.createHandle("Ori"))

      assert(doriHandle.key == toSliceKey("Dori"))
      assert(kiliHandle.key == toSliceKey("Kili"))
      assert(oriHandle.key == toSliceKey("Ori"))

      assert(doriHandle.isAssignedContinuously)
      assert(!kiliHandle.isAssignedContinuously)
      assert(oriHandle.isAssignedContinuously)

      // Report load for each handle.
      doriHandle.incrementLoadBy(10)
      kiliHandle.incrementLoadBy(20)
      oriHandle.incrementLoadBy(30)
    }.get
    // Wait for a load report containing non-zero load for both the assigned slices and unassigned
    // load.
    AssertionWaiter("Wait for load report").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv)
      assert(requestOpt.isDefined)
      val request: ClientRequest = requestOpt.get
      val sliceletData: SliceletData = request.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: $request")
      }

      // Verify that the SliceletData includes load attributed to the two Slices assigned to the
      // Slicelet.
      assert(sliceletData.attributedMetrics.size == 2)
      val attributed1: SliceletData.SliceMetrics = sliceletData.attributedMetrics.head
      val attributed2: SliceletData.SliceMetrics = sliceletData.attributedMetrics.last
      assert(attributed1.primaryRateLoad > 0)
      assert(attributed1.slice == ("" -- "Kili"))
      assert(attributed2.primaryRateLoad > 0)
      assert(attributed2.slice == ("Nori" -- ∞))

      // Verify that the SliceletData includes unattributed load.
      assert(sliceletData.unattributedMetricsOpt.isDefined)
      assert(sliceletData.unattributedMetricsOpt.get.primaryRateLoad > 0)
    }
    slicelet.stop()
  }

  test("Slicelet load reporting for multiple replicas") {
    // Test plan: Verify that Slicelets can report load correctly for multi-replica assignments.
    // Verify this by injecting a multi-replica assignment to the Slicelet that contains some
    // historical load, and then calling incrementLoadBy() to supply some new load, verifying that
    // the Slicelet will send watch request containing expected load values and number of replicas.

    // Setup: Create an initial proposal to freeze the assignment before starting the Slicelet
    // (otherwise starting the Slicelet first would trigger initial assignment generation, which
    // would then race with any subsequent assignment freeze).
    val otherSquid: Squid = createTestSquid(11451)
    val initialProposal = createProposal(("" -- ∞) -> Seq(otherSquid))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = slicelet.squid

    // Setup: Create and freeze a multi-replica assignment with historical load.
    val proposal = createProposal(
      (("" -- "Fili") -> Seq(squid, otherSquid)).copy(primaryRateLoadOpt = Some(200.0)),
      (("Fili" -- "Kili") -> Seq(squid)).copy(primaryRateLoadOpt = Some(100.0)),
      (("Kili" -- "Nori") -> Seq(otherSquid)).copy(primaryRateLoadOpt = Some(100.0)),
      (("Nori" -- ∞) -> Seq(squid, otherSquid)).copy(primaryRateLoadOpt = Some(200.0))
    )
    setAndFreezeAssignment(testEnv, proposal)
    waitForAssignment(slicelet, "")

    Using.Manager { use =>
      // Key handlers to test.
      val doriHandle = use(slicelet.createHandle("Dori"))
      val filiHandle = use(slicelet.createHandle("Fili"))
      val kiliHandle = use(slicelet.createHandle("Kili"))
      val oriHandle = use(slicelet.createHandle("Ori"))

      // Sanity checks.
      assert(doriHandle.key == toSliceKey("Dori"))
      assert(filiHandle.key == toSliceKey("Fili"))
      assert(kiliHandle.key == toSliceKey("Kili"))
      assert(oriHandle.key == toSliceKey("Ori"))
      assert(doriHandle.isAssignedContinuously)
      assert(filiHandle.isAssignedContinuously)
      assert(!kiliHandle.isAssignedContinuously)
      assert(oriHandle.isAssignedContinuously)

      // Setup: In addition, report some load for Ori.
      oriHandle.incrementLoadBy(100)
    }.get

    AssertionWaiter("Wait for expected load report").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv)
      assert(requestOpt.isDefined)
      val request: ClientRequest = requestOpt.get
      val sliceletData: SliceletData = request.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: $request")
      }

      // Verify: the SliceletData includes load attributed to the three Slices assigned to the
      // Slicelet.
      assert(sliceletData.attributedMetrics.size == 3)
      val attributedMinToFili: SliceletData.SliceMetrics = sliceletData.attributedMetrics.head
      val attributedFiliToKili: SliceletData.SliceMetrics = sliceletData.attributedMetrics(1)
      val attributedNoriToInf: SliceletData.SliceMetrics = sliceletData.attributedMetrics.last

      // Verify: Load values and number of replicas in the watch reqeust is as expected.

      assert(attributedMinToFili.slice == ("" -- "Fili"))
      assert(attributedMinToFili.numReplicas == 2)
      val loadMinToFili: Double = attributedMinToFili.primaryRateLoad
      // ["", Fili) has historical load 200 and replicas of 2, and there is no new load of it. With
      // the load counter decaying with time, the reported load should be close to 200 / 2 = 100.
      assert(loadMinToFili < 100.0)
      assert(loadMinToFili > 80.0)

      assert(attributedFiliToKili.slice == ("Fili" -- "Kili"))
      assert(attributedFiliToKili.numReplicas == 1)
      // [Fili, Kili) has historical load of 100 and replica of 1, and there is no new load for it.
      // The load counter of [Fili, Kili) should be seeded with 100, which is the same as
      // ["", Fili), so its reported load shold also be the same as ["", Fili).
      assert(attributedFiliToKili.primaryRateLoad == loadMinToFili)

      assert(attributedNoriToInf.slice == ("Nori" -- ∞))
      assert(attributedNoriToInf.numReplicas == 2)
      // [Nori, ∞)'s load counter should be seeded with 200 / 2 = 100. It has some additional new
      // load (100) than ["", Fili), so its reported load should be less than 100 (because of time
      // decaying) but more than ["", Fili).
      assert(attributedNoriToInf.primaryRateLoad < 100.0)
      assert(attributedNoriToInf.primaryRateLoad > loadMinToFili)
    }
    slicelet.stop()
  }

  test("SliceKeyHandle: increment non-positive load") {
    // Test plan: supply non-positive incremental load to SliceKeyHandle and verify that the
    // operation doesn't fail, and has no effect on the attributed / unattributed load.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)

    Using.resource(slicelet.createHandle(fp("Nori"))) { handle =>
      handle.incrementLoadBy(0)
      handle.incrementLoadBy(-1)
      handle.incrementLoadBy(-42)
    }

    // Verify that the both attributed loads and unattributed load are 0.
    AssertionWaiter("Wait for expected load report").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv)
      assert(requestOpt.isDefined)
      val request: ClientRequest = requestOpt.get
      val sliceletData: SliceletData = request.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: $request")
      }

      val totalAttributedLoad: Double =
        sliceletData.attributedMetrics.map((_: SliceletData.SliceMetrics).primaryRateLoad).sum
      assert(totalAttributedLoad == 0.0)
      assert(sliceletData.unattributedMetricsOpt.get.primaryRateLoad == 0.0)
    }

    slicelet.stop()
  }

  test("Slicelet records request size metrics when sending to Assigner") {
    // Test plan: Verify that the Slicelet records request size metrics when sending watch
    // requests to the Assigner.

    // Trackers to verify that the Slicelet records request size metrics when sending to Assigner.
    val countTracker = ChangeTracker[Double](
      () => getClientRequestSizeCount(expectedSliceletTargetIdentifier, ClientType.Slicelet)
    )
    val sumTracker = ChangeTracker[Double](
      () => getClientRequestSizeSum(expectedSliceletTargetIdentifier, ClientType.Slicelet)
    )

    // Create the Slicelet and start it. When the Slicelet connects to the Assigner, it will
    // automatically be assigned all slices.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, None)

    // Wait for the Slicelet to receive the automatic assignment.
    waitForAssignment(slicelet, SliceKey.MIN)

    // Verify that the Slicelet recorded request size metrics when sending to the Assigner.
    assert(
      countTracker.totalChange() >= 1.0,
      "Slicelet should have recorded at least 1 request size when sending to Assigner"
    )
    assert(
      sumTracker.totalChange() > 0.0,
      "Slicelet should have recorded positive request sizes when sending to Assigner"
    )

    slicelet.stop()
  }

  test("Get Assignment via Slicelet") {
    // Test plan: Create a Slicelet and assigner. Provide the assigner with a single assignment
    // and ensure that the Slicelet receives the assignment. Have another stub that communicates
    // with the Slicelet - make sure that the assignment is received from the Slicelet.

    // Create the Slicelet and start a server on that Slicelet.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, None)
    val squid: Squid = waitForSquidWithPort(testEnv, 1234)

    // Set up the assignment at the Assigner.
    val proposal = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq(squid),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    val assignment: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(testEnv, proposal),
      Duration.Inf
    )

    // Verify that a Clerk ultimately receives the assignment from the Slicelet.
    val clerk: Clerk[ResourceAddress] =
      testEnv.createClerk(expectedSliceletTargetIdentifier, slicelet.activePort)

    AssertionWaiter("Wait for assignment").await {
      val clerkAssignmentOpt: Option[Assignment] =
        clerk.impl.forTest.getLatestAssignmentOpt
      assert(clerkAssignmentOpt.contains(assignment))
    }

    // Stop the Slicelet and Clerk created for the test.
    slicelet.stop()
    clerk.forTest.stop()
  }

  test("Slicelet uses a newer assignment that a Clerk sends in a watch request") {
    // Test plan: verify that a Slicelet takes in a newer assignment that a Clerk puts in its watch
    // request, and sends it on to the Assigner. Freeze an assignment at the Assigner so that the
    // Assigner sends nothing newer. Point a Clerk at the Slicelet and inject a newer assignment
    // into the Clerk. Wait until the Slicelet uses the newer assignment. Then wait until the
    // Slicelet's watch requests tell the Assigner about it. Last, check through the Clerk's watch
    // request metrics that the Slicelet's reply tells the Clerk that the Slicelet has the
    // assignment, so the Clerk stops sending it.

    // The Slicelet holds the Clerk's watch requests until they time out, because it has no newer
    // generation for them. The short watch RPC timeout makes the Slicelet suggest a shorter
    // timeout to the Clerk. The other values are the ones `createSlicelet` uses by default.
    val slicelet: SliceletHarness = createSlicelet(testEnv)(
      extraDbConfFlags = TestClientUtils.createSliceletDbConfFlags(
        assignerPort = testEnv.getAssignerPort,
        sliceletRpcPort = 0,
        watchFromDataPlane = watchFromDataPlane,
        watchRpcTimeoutOpt = Some(500.milliseconds),
        enableRateLimitingOverrideOpt = None
      )
    )
    slicelet.start(selfPort = 1234, None)
    val squid: Squid = waitForSquidWithPort(testEnv, 1234)

    // Freeze the assignment at the Assigner and wait until the Slicelet uses it.
    val proposal: SliceMap[ProposedSliceAssignment] = createProposal(
      ("" -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- ∞) -> Seq(squid)
    )
    val frozenAssignment: Assignment =
      TestUtils.awaitResult(setAndFreezeAssignment(testEnv, proposal), Duration.Inf)
    AssertionWaiter("Slicelet uses the frozen assignment").await {
      assert(slicelet.latestAssignmentOpt.contains(frozenAssignment))
    }

    // Point a Clerk at the Slicelet and wait until it learns the frozen assignment from the
    // Slicelet.
    val clerk: Clerk[ResourceAddress] =
      testEnv.createClerk(expectedSliceletTargetIdentifier, slicelet.activePort)
    AssertionWaiter("Clerk learns the frozen assignment from the Slicelet").await {
      assert(clerk.impl.forTest.getLatestAssignmentOpt.contains(frozenAssignment))
    }

    // Give the Clerk an assignment that neither the Slicelet nor the Assigner knows. The Clerk
    // then puts it in its next watch request to the Slicelet.
    val newerGeneration = Generation(
      frozenAssignment.generation.incarnation,
      frozenAssignment.generation.number.value + 1
    )
    val newerAssignment: Assignment = frozenAssignment.copy(generation = newerGeneration)

    // Returns how many of the Clerk's watch requests that carried an assignment got a reply saying
    // the Slicelet is in sync with the Clerk.
    def getNumInSyncClerkAssignmentRequests: Double = {
      MetricUtils.getMetricValuesSum(
        CollectorRegistry.defaultRegistry,
        "dicer_client_watch_request_outcomes_total",
        Map(
          "targetName" -> expectedSliceletTargetIdentifier.getTargetNameLabel,
          "clientType" -> ClientType.Clerk.getMetricLabel,
          "requestState" -> "knownAssignment",
          "responseOutcome" -> "inSync"
        )
      )
    }
    val numInSyncAssignmentRequestsBeforeInjection: Double = getNumInSyncClerkAssignmentRequests
    clerk.impl.forTest.injectAssignment(newerAssignment)

    AssertionWaiter("Slicelet uses the assignment from the Clerk").await {
      assert(slicelet.latestAssignmentOpt.contains(newerAssignment))
    }
    AssertionWaiter("Slicelet sends the assignment from the Clerk to the Assigner").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.exists { request: ClientRequest =>
        request.syncAssignmentState.getKnownGeneration == newerGeneration
      })
    }

    // The Slicelet's reply to the Clerk's request tells the Clerk that the Slicelet knows the
    // newer generation. After that reply, the Clerk sends only a generation, not the full
    // assignment.
    AssertionWaiter("Slicelet tells the Clerk that it has the assignment").await {
      assert(getNumInSyncClerkAssignmentRequests > numInSyncAssignmentRequestsBeforeInjection)
    }

    slicelet.stop()
    clerk.forTest.stop()
  }

  test("No assignment for mismatched target") {
    // Test plan: verify that a Slicelet receiving assignment watch requests for a target which it
    // does not own rejects them and does not distribute an assignment to the requester. Verify this
    // by giving the Slicelet an assignment, then pointing a Clerk for another target at the
    // Slicelet, waiting until the Clerk records a watch request rejected with NOT_FOUND, and
    // checking that the Clerk has received no assignment.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, None)
    val squid: Squid = waitForSquidWithPort(testEnv, 1234)

    // Set up the assignment at the Assigner.
    val proposal = createProposal(
      ("" -- fp("Dori")) -> Seq("Pod2"),
      (fp("Dori") -- fp("Fili")) -> Seq("Pod0"),
      (fp("Fili") -- fp("Kili")) -> Seq(squid),
      (fp("Kili") -- fp("Nori")) -> Seq(squid),
      (fp("Nori") -- ∞) -> Seq("Pod3")
    )
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, proposal), Duration.Inf)
    // Sanity check: the Slicelet should be able to receive the assignment.
    AssertionWaiter("slicelet receives assignment").await {
      assert(slicelet.hasReceivedAssignment)
    }

    // Point a Clerk for another target at the Slicelet.
    val clerkTarget: Target = targetFactory(None, s"$getSafeName-other")
    val clerk: Clerk[ResourceAddress] = testEnv.createClerk(clerkTarget, slicelet.activePort)

    // The Clerk runs in this process whichever implementation the Slicelet is, so its watch
    // outcomes are read from this process's metrics rather than through `readPrometheusMetric`.
    // The labels leave out the target's cluster, which the Clerk fills in from its own location
    // when the suite runs in a known cluster.
    val rejectedWatchLabels: Map[String, String] = Map(
      "targetName" -> clerkTarget.getTargetNameLabel,
      "clientType" -> ClientType.Clerk.getMetricLabel,
      "status" -> "failure",
      "grpc_status" -> "NOT_FOUND"
    )
    AssertionWaiter("Slicelet rejects the Clerk's watch request").await {
      assert(
        MetricUtils.getMetricValuesSum(
          CollectorRegistry.defaultRegistry,
          "dicer_client_watch_requests_total",
          rejectedWatchLabels
        ) >= 1
      )
    }
    assert(clerk.impl.forTest.getLatestAssignmentOpt.isEmpty)

    slicelet.stop()
    clerk.forTest.stop()
  }

  test("Assigner sees a NOT_READY Slicelet when Slicelet's server reports it is not ready") {
    // Test plan: Verify that the Assigner sees a NOT_READY Slicelet when the Slicelet's server is
    // not ready. Verify this by setting the readiness provider of the Slicelet to report
    // that the server is not ready, waiting for the Assigner to get a watch request for that
    // Slicelet, and checking that the Slicelet's status is NOT_READY.

    val slicelet: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    // Set readiness provider to report not ready.
    slicelet.setReadinessStatus(isReady = false)

    val port: Int = 1111
    slicelet.start(selfPort = port, listenerOpt = None)
    val squid: Squid = waitForSquidWithPort(testEnv, port)

    // Check that the Assigner got a NOT_READY status from the Slicelet
    AssertionWaiter("Wait for Assigner to receive SliceletData from this Slicelet").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }
      assert(sliceletData.state == SliceletState.NotReady)
    }

    assert(waitForSquidWithPort(testEnv, port) == squid)

    // Verify that eventually the number of observations for the NOT_READY state exceed the number
    // for all other states.
    AssertionWaiter("Wait for metrics to be updated").await {
      val notReadyCount: Double = getSliceletStateCount(SliceletDataP.State.NOT_READY)
      for (state: SliceletDataP.State <- SliceletDataP.State.values) {
        if (state != SliceletDataP.State.NOT_READY) {
          assert(getSliceletStateCount(state) < notReadyCount)
        }
      }
    }

    slicelet.stop()
  }

  gridTest("Slicelet always reports TERMINATING when terminating regardless of readiness")(
    // Test plan: Create a Slicelet that is ready, then set it to terminating state and verify
    // it reports TERMINATING. Also test with a not-ready Slicelet to ensure TERMINATING
    // takes precedence over readiness state.
    Seq(true, false)
  ) { isReady: Boolean =>
    val slicelet: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    // Set readiness provider to report the desired initial state.
    slicelet.setReadinessStatus(isReady)
    val port: Int = 1111
    slicelet.start(selfPort = port, listenerOpt = None)
    val squid: Squid = waitForSquidWithPort(testEnv, port)

    val expectedInitialState: SliceletState =
      if (isReady) SliceletState.Running else SliceletState.NotReady
    AssertionWaiter(s"Wait for initial state $expectedInitialState").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }
      assert(sliceletData.state == expectedInitialState)
    }

    // Set terminating state
    slicelet.setTerminatingState()

    // Should now report TERMINATING regardless of readiness
    AssertionWaiter("Wait for TERMINATING state").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }
      assert(sliceletData.state == SliceletState.Terminating)
    }

    // Verify that eventually the number of observations for the TERMINATING state exceed the number
    // for all other states, indicating that the Slicelet is reporting TERMINATING regardless of
    // readiness.
    AssertionWaiter("Wait for metrics to be updated").await {
      val terminatingCount: Double = getSliceletStateCount(SliceletDataP.State.TERMINATING)
      for (state: SliceletDataP.State <- SliceletDataP.State.values) {
        if (state != SliceletDataP.State.TERMINATING) {
          assert(getSliceletStateCount(state) < terminatingCount)
        }
      }
    }

    slicelet.stop()
  }

  test("Slicelet transitions from NOT_READY to RUNNING when readiness changes") {
    // Test plan: Create a Slicelet that starts in NOT_READY state, verify the Assigner sees
    // NOT_READY, then transition to ready, and verify the Assigner sees RUNNING.

    val slicelet: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    val port: Int = 1111
    slicelet.start(selfPort = port, listenerOpt = None)
    val squid: Squid = waitForSquidWithPort(testEnv, port)

    // Verify initial NOT_READY state
    AssertionWaiter("Wait for initial NOT_READY state").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }
      assert(sliceletData.state == SliceletState.NotReady)
    }

    // Transition to READY
    slicelet.setReadinessStatus(true)

    // Verify transition to RUNNING state
    AssertionWaiter("Wait for transition to RUNNING state").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      val sliceletData: SliceletData = requestOpt.get.subscriberData match {
        case data: SliceletData => data
        case ClerkData => fail(s"Expected SliceletData, got ClerkData: ${requestOpt.get}")
      }
      assert(sliceletData.state == SliceletState.Running)
    }

    // Verify that metrics contain counts for both NOT_READY and RUNNING states
    AssertionWaiter("Wait for metrics to be updated").await {
      for (state: SliceletDataP.State <- SliceletDataP.State.values) {
        if (state == SliceletDataP.State.NOT_READY || state == SliceletDataP.State.RUNNING) {
          assert(getSliceletStateCount(state) > 0)
        } else {
          assert(getSliceletStateCount(state) == 0)
        }
      }
    }

    slicelet.stop()
  }

  test("Assigner observes Slicelet readiness state transitions via full probe stack") {
    // Test plan: Verify that the Assigner correctly observes Slicelet state transitions (NOT_READY
    // -> RUNNING -> NOT_READY -> TERMINATING) by toggling the Slicelet's readiness source. This
    // validates end-to-end behavior from the Assigner's perspective, ensuring that readiness
    // changes propagate correctly and that TERMINATING state takes precedence over readiness.

    // Set readiness source to report `notYetReady`.
    setReadinessProbeStatusSource(ProbeStatuses.notYetReady("test"))

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    val port: Int = 1111
    slicelet.start(selfPort = port, listenerOpt = None)
    val squid: Squid = waitForSquidWithPort(testEnv, port)

    // Check that the Assigner got a NOT_READY status from the Slicelet.
    awaitSliceletReported(testEnv, squid, SliceletState.NotReady)

    // Slicelet transitions to RUNNING from NOT_READY when readiness source reports readiness.
    setReadinessProbeStatusSource(ProbeStatuses.ok("test"))
    awaitSliceletReported(testEnv, squid, SliceletState.Running)

    // Slicelet transitions back if readiness status changes.
    setReadinessProbeStatusSource(ProbeStatuses.notYetReady("test"))
    awaitSliceletReported(testEnv, squid, SliceletState.NotReady)

    // Test that Slicelet reports TERMINATING after transitioning to the terminating state
    // regardless of what the readiness source reports.
    slicelet.setTerminatingState()

    // Slicelet should now report TERMINATING.
    awaitSliceletReported(testEnv, squid, SliceletState.Terminating)

    slicelet.stop()
  }

  test(
    "Assigner handles multiple Slicelets with different readiness states " +
    "(observeSliceletReadiness=false)"
  ) {
    // Test plan: Validate that distinct Slicelets are independently assigned by the Assigner.
    // Verify this by creating two Slicelets with independently-controllable readiness states. Set
    // one to NOT_READY and the other to RUNNING.  This test sets observeSliceletReadiness= false;
    // verify that the Assigner assigns slices to both Slicelets regardless of readiness state. Then
    // swap their states and verify that the previously-assigned Slicelet is still assigned and the
    // newly-RUNNING Slicelet is assigned.

    // Create slicelets: slicelet1 starts NOT_READY, slicelet2 starts RUNNING.
    val slicelet1: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    val port1: Int = 1111
    slicelet1.start(selfPort = port1, listenerOpt = None)
    val slicelet2: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    slicelet2.setReadinessStatus(true)
    val port2: Int = 1112
    slicelet2.start(selfPort = port2, listenerOpt = None)

    // Get Squids for Slicelets that should be assigned.
    val squid1: Squid = waitForSquidWithPort(testEnv, port1)
    val squid2: Squid = waitForSquidWithPort(testEnv, port2)

    // Wait for Slicelets to report their states.
    awaitSliceletReported(testEnv, squid1, SliceletState.NotReady)
    awaitSliceletReported(testEnv, squid2, SliceletState.Running)

    assertAndWaitForSliceletsToBeAssigned(testEnv, squids = Set(squid1, squid2))

    // Now swap the readiness states: slicelet1 becomes RUNNING, slicelet2 becomes NOT_READY.
    slicelet1.setReadinessStatus(true)
    slicelet2.setReadinessStatus(false)

    // Wait for state changes to be reported.
    awaitSliceletReported(testEnv, squid1, SliceletState.Running)
    awaitSliceletReported(testEnv, squid2, SliceletState.NotReady)

    // When not observing readiness, both Slicelets should still be assigned.
    assertAndWaitForSliceletsToBeAssigned(testEnv, squids = Set(squid1, squid2))

    slicelet1.stop()
    slicelet2.stop()
  }

  test(
    "Assigner handles multiple Slicelets with different readiness states " +
    "(observeSliceletReadiness=true)"
  ) {
    // Test plan: With observeSliceletReadiness=true, the Assigner respects both the
    // NOT_READY -> RUNNING and RUNNING -> NOT_READY transitions. Verify that only the RUNNING
    // Slicelet is assigned at first. Then swap the readiness states and verify that only the
    // newly-RUNNING Slicelet is assigned: the formerly-RUNNING Slicelet is de-assigned upon
    // transitioning to NOT_READY.
    val testEnvObserveSliceletReadiness = InternalDicerTestEnvironment.create(
      config = sharedSliceletTestAssignerConfig,
      targetConfigMap = InternalTargetConfigMap.create(
        clusterConfigScopeOpt = None,
        targetConfigMap = Map(
          TargetName(expectedAssignerCanonicalizedTargetIdentifier.name) ->
          InternalTargetConfig.forTest.DEFAULT
            .copy(
              healthWatcherConfig = HealthWatcherTargetConfig(
                observeSliceletReadinessOpt = Some(true),
                permitRunningToNotReady = false
              )
            )
        )
      ),
      assignerClusterUri = ASSIGNER_CLUSTER_URI
    )

    try {
      val slicelet1: SliceletHarness =
        createSlicelet(testEnvObserveSliceletReadiness)(useFakeReadinessProvider = true)
      val port1: Int = 1113
      slicelet1.start(selfPort = port1, listenerOpt = None)
      val slicelet2: SliceletHarness =
        createSlicelet(testEnvObserveSliceletReadiness)(useFakeReadinessProvider = true)
      slicelet2.setReadinessStatus(true)
      val port2: Int = 1114
      slicelet2.start(selfPort = port2, listenerOpt = None)

      // Get Squid for the RUNNING Slicelet.
      val squid2: Squid = waitForSquidWithPort(testEnvObserveSliceletReadiness, port2)

      // Check assignment contains only slicelet2.
      assertAndWaitForSliceletsToBeAssigned(testEnvObserveSliceletReadiness, squids = Set(squid2))

      // Now swap the readiness states: slicelet1 becomes RUNNING, slicelet2 becomes NOT_READY.
      slicelet1.setReadinessStatus(true)
      slicelet2.setReadinessStatus(false)

      // Now we can get squid1 because the Slicelet is RUNNING.
      val squid1: Squid = AssertionWaiter("Wait for slicelet1 to be part of Assignment").await {
        getSquidWithPort(testEnvObserveSliceletReadiness, port1)
      }

      // With observeSliceletReadiness=true, slicelet2 (now NOT_READY) should be de-assigned.
      // Only slicelet1 (now RUNNING) should remain assigned.
      assertAndWaitForSliceletsToBeAssigned(testEnvObserveSliceletReadiness, squids = Set(squid1))

      slicelet1.stop()
      slicelet2.stop()
    } finally {
      testEnvObserveSliceletReadiness.stop()
    }
  }

  test(
    "Assigner de-assigns and re-assigns a Slicelet that transitions" +
    " NOT_READY then back to RUNNING (observeSliceletReadiness=true)"
  ) {
    // Test plan: Verify that with observeSliceletReadiness=true, the Assigner de-assigns a Slicelet
    // that transitions from RUNNING to NOT_READY and re-assigns it when it returns to RUNNING.
    // Schedule:
    // 1. Both slicelets start RUNNING — both assigned.
    // 2. Set slicelet1 NOT_READY — slicelet1 de-assigned; slicelet2 remains.
    // 3. Set slicelet1 RUNNING again — slicelet1 re-assigned.
    val testEnv = InternalDicerTestEnvironment.create(
      config = sharedSliceletTestAssignerConfig,
      targetConfigMap = InternalTargetConfigMap.create(
        clusterConfigScopeOpt = None,
        targetConfigMap = Map(
          TargetName(expectedAssignerCanonicalizedTargetIdentifier.name) ->
          InternalTargetConfig.forTest.DEFAULT
            .copy(
              healthWatcherConfig = HealthWatcherTargetConfig(
                observeSliceletReadinessOpt = Some(true),
                permitRunningToNotReady = false
              )
            )
        )
      ),
      assignerClusterUri = ASSIGNER_CLUSTER_URI
    )

    try {
      val slicelet1: SliceletHarness =
        createSlicelet(testEnv)(useFakeReadinessProvider = true)
      slicelet1.setReadinessStatus(true)
      val port1: Int = 1115
      slicelet1.start(selfPort = port1, listenerOpt = None)
      val slicelet2: SliceletHarness =
        createSlicelet(testEnv)(useFakeReadinessProvider = true)
      slicelet2.setReadinessStatus(true)
      val port2: Int = 1116
      slicelet2.start(selfPort = port2, listenerOpt = None)

      // Step 1: both slicelets are RUNNING — both should be assigned.
      val squid1: Squid = waitForSquidWithPort(testEnv, port1)
      val squid2: Squid = waitForSquidWithPort(testEnv, port2)
      assertAndWaitForSliceletsToBeAssigned(testEnv, squids = Set(squid1, squid2))

      // Step 2: set slicelet1 NOT_READY. With observeSliceletReadiness=true, slicelet1 should be
      // de-assigned. Only slicelet2 (still RUNNING) should remain assigned.
      slicelet1.setReadinessStatus(false)
      assertAndWaitForSliceletsToBeAssigned(testEnv, squids = Set(squid2))

      // Step 3: set slicelet1 RUNNING again. slicelet1 should be re-assigned.
      slicelet1.setReadinessStatus(true)
      assertAndWaitForSliceletsToBeAssigned(testEnv, squids = Set(squid1, squid2))

      slicelet1.stop()
      slicelet2.stop()
    } finally {
      testEnv.stop()
    }
  }

  test("Slicelet populates alternativeTarget on watch requests") {
    // Test plan: Verify that a Slicelet populates the alternativeTarget on its watch requests from
    // its target's name and the app instance of its App Identifier. Do this by starting a Slicelet
    // whose App Identifier source is configured to return a known app instance, then confirming the
    // watch request the Assigner received carries that name and app instance as its
    // alternativeTarget.

    // Setup: Configure the App Identifier source for the Slicelet. These values are unrelated to
    // this test's target; see the note on `configureAppIdentifierForTest`.
    val appIdentifierName: String = "test-app"
    val appIdentifierInstanceId: String = "test-instance"
    configureAppIdentifierForTest(appIdentifierName, appIdentifierInstanceId)
    // The app name must differ from the target's name, so that the assertion below shows the
    // alternative target takes its name from the target rather than from the App Identifier.
    assert(
      defaultTarget.name != appIdentifierName,
      s"Expected the target name to differ from the app name, but both were $appIdentifierName"
    )

    // Setup: Start a Slicelet.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 0, listenerOpt = None)
    try {
      waitForAnySquid(testEnv)
      val request: ClientRequest =
        getLatestSliceletWatchRequest(testEnv).getOrElse(
          fail("Expected the Slicelet to have sent a watch request")
        )
      // Verify: alternativeTarget is populated from the target's name and the configured app
      // instance.
      assert(
        request.alternativeTargetOpt
          .contains(Target.createAppTarget(defaultTarget.name, appIdentifierInstanceId)),
        s"Expected alternativeTargetOpt to be populated from the target name and the configured " +
        s"app instance, got: $request"
      )
    } finally {
      slicelet.stop()
    }
  }

  test("Slicelet omits alternativeTarget when there is no App Identifier") {
    // Test plan: Verify that a Slicelet still starts and gets assigned when there is no App
    // Identifier, and that it sends no alternativeTarget. This is the case for a process whose App
    // Identifier source has none to offer. Do this by configuring the App Identifier source to
    // yield nothing, then confirming the Slicelet is assigned and that the watch request the
    // Assigner received carries no alternativeTarget.

    // Setup: Configure the App Identifier source to yield no App Identifier.
    clearAppIdentifierForTest()

    // Setup: Start a Slicelet.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 0, listenerOpt = None)
    try {
      // Verify: The Slicelet still gets assigned without an App Identifier.
      waitForAnySquid(testEnv)
      val request: ClientRequest =
        getLatestSliceletWatchRequest(testEnv).getOrElse(
          fail("Expected the Slicelet to have sent a watch request")
        )

      // Verify: No alternativeTarget is populated.
      assert(
        request.alternativeTargetOpt.isEmpty,
        s"Expected alternativeTargetOpt to be empty without an App Identifier, got: $request"
      )
    } finally {
      slicelet.stop()
    }
  }

  test("use_alternative_target on: the Assigner canonicalizes a Slicelet watch to its AppTarget") {
    // Test plan: Verify end-to-end that when a target has use_alternative_target enabled, the
    // Assigner canonicalizes a real Slicelet's watch from its incoming target to the AppTarget the
    // Slicelet derives from its App Identifier, and serves the assignment under that AppTarget
    // identity. Do this by enabling use_alternative_target for the Slicelet's target, configuring
    // an App Identifier so the Slicelet populates alternative_target, freezing an assignment under
    // the canonicalized AppTarget identity, and confirming the Slicelet receives it -- which is
    // only possible if the Assigner canonicalized the watch, since no assignment exists under the
    // Slicelet's incoming target identity.
    val appInstanceId: String = "test-instance"
    configureAppIdentifierForTest(name = "test-app", instanceId = appInstanceId)

    // The config is keyed by target name, which is invariant across the KubernetesTarget ->
    // AppTarget canonicalization, so enabling it for the incoming target also enables it for the
    // canonicalized AppTarget.
    val enabledConfig: InternalTargetConfig =
      InternalTargetConfig.forTest.DEFAULT.copy(useAlternativeTarget = true)
    val localTestEnv: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create(
      config = sharedSliceletTestAssignerConfig,
      targetConfigMap = InternalTargetConfigMap.create(
        clusterConfigScopeOpt = None,
        targetConfigMap = Map(TargetName.forTarget(defaultTarget) -> enabledConfig)
      ),
      withDefaultTargetConfig = false,
      assignerClusterUri = ASSIGNER_CLUSTER_URI
    )

    // The AppTarget the Slicelet's watch is canonicalized to: the target's name combined with the
    // configured app instance.
    val canonicalizedTarget: Target =
      Target.createAppTarget(defaultTarget.name, appInstanceId)

    try {
      // Freeze an assignment under the canonicalized AppTarget identity so the Slicelet's watch
      // returns promptly. Nothing is frozen under the Slicelet's incoming target, so receiving this
      // assignment is direct evidence the watch was canonicalized.
      val assignment: Assignment = TestUtils.awaitResult(
        localTestEnv.testAssigner.setAndFreezeAssignment(
          canonicalizedTarget,
          createProposal(("" -- ∞) -> Seq("other_pod"))
        ),
        Duration.Inf
      )

      val slicelet: SliceletHarness = createSlicelet(localTestEnv)()
      slicelet.start(selfPort = 0, listenerOpt = None)
      try {
        // Verify: The Slicelet receives the assignment frozen under the canonicalized AppTarget.
        waitForGenerationAtLeast(slicelet, assignment.generation)
        assert(
          slicelet.latestAssignmentOpt.contains(assignment),
          s"Expected the Slicelet to receive the assignment frozen under $canonicalizedTarget, " +
          s"got: ${slicelet.latestAssignmentOpt}"
        )
      } finally {
        slicelet.stop()
      }
    } finally {
      localTestEnv.stop()
    }
  }

  test(
    "use_alternative_target on: the Assigner alerts and rejects a Slicelet with no App Identifier"
  ) {
    // Test plan: Verify end-to-end that when a target has use_alternative_target enabled but a real
    // Slicelet omits alternative_target (it has no App Identifier), the Assigner fires the
    // ASSIGNER_MISSING_EXPECTED_ALTERNATIVE_TARGET alert and rejects the watch, so the Slicelet is
    // never assigned. Do this by enabling use_alternative_target for the Slicelet's target,
    // clearing the App Identifier so the Slicelet sends no alternative_target, freezing an
    // assignment so the watch would otherwise be served, and confirming the alert count increments
    // while the Slicelet does not receive the assignment.
    clearAppIdentifierForTest()

    val enabledConfig: InternalTargetConfig =
      InternalTargetConfig.forTest.DEFAULT.copy(useAlternativeTarget = true)
    val localTestEnv: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create(
      config = sharedSliceletTestAssignerConfig,
      targetConfigMap = InternalTargetConfigMap.create(
        clusterConfigScopeOpt = None,
        targetConfigMap = Map(TargetName.forTarget(defaultTarget) -> enabledConfig)
      ),
      withDefaultTargetConfig = false,
      assignerClusterUri = ASSIGNER_CLUSTER_URI
    )

    // Tracks the Severity.CRITICAL error count of the ASSIGNER_MISSING_EXPECTED_ALTERNATIVE_TARGET
    // alert, which the Assigner fires when a use_alternative_target-enabled target's watch omits
    // alternative_target. The Assigner's alert logger uses an empty prefix (it is on the Assigner
    // companion object).
    val alertCountTracker: MetricUtils.ChangeTracker[Int] = MetricUtils.ChangeTracker { () =>
      MetricUtils.getPrefixLoggerErrorCount(
        Severity.CRITICAL,
        CachingErrorCode.ASSIGNER_MISSING_EXPECTED_ALTERNATIVE_TARGET,
        prefix = ""
      )
    }
    try {
      // Freeze an assignment under the Slicelet's own target so that, absent canonicalization, the
      // watch would be served. This isolates the rejection to the missing alternative_target.
      TestUtils.awaitResult(
        localTestEnv.testAssigner.setAndFreezeAssignment(
          defaultTarget,
          createProposal(("" -- ∞) -> Seq("other_pod"))
        ),
        Duration.Inf
      )

      val slicelet: SliceletHarness = createSlicelet(localTestEnv)()
      slicelet.start(selfPort = 0, listenerOpt = None)
      try {
        // Verify: The Assigner fires the missing_alternative_target alert for the rejected watch.
        AssertionWaiter("Wait for the missing_alternative_target alert to fire").await {
          assert(alertCountTracker.totalChange() > 0)
        }
        // Verify: The Slicelet is never assigned, since its watch is rejected rather than served.
        assert(
          !slicelet.hasReceivedAssignment,
          s"Expected the Slicelet not to be assigned, got: ${slicelet.latestAssignmentOpt}"
        )
      } finally {
        slicelet.stop()
      }
    } finally {
      localTestEnv.stop()
    }
  }

  test("key cardinality estimation") {
    // Test plan: verify that a slicelet's observed key end up in the key cardinality estimate
    // metric.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    slicelet.start(selfPort = 1234, listenerOpt = None)

    val assignment1: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(("" -- ∞) -> Seq(slicelet.squid))
      ),
      Duration.Inf
    )
    AssertionWaiter("Wait for assignment1").await {
      assert(slicelet.latestAssignmentOpt.contains(assignment1))
    }

    val oracle = new HyperLogLog()
    for (i <- 0 until 1000) {
      val key = ByteString.copyFrom(BigInt(i.toLong).toByteArray)
      val sliceKey = SliceKey.fromRawBytes(key)

      oracle.add(key)

      Using.resource(slicelet.createHandle(sliceKey)) { handle =>
        handle.incrementLoadBy(1)
      }
    }

    AssertionWaiter("wait for key cardinality estimate metric report").await {
      val reported = TargetMetricsUtils
        .getKeyCardinalityEstimate(expectedAssignerCanonicalizedTargetIdentifier)
        .get
      assert(reported == oracle.estimate().toDouble)
    }
  }

  test("Rate limiting bounds the Slicelet's watch request rate") {
    // Test plan: Verify that enabling the Slicelet's rate-limiting override keeps watch traffic low
    // while the Slicelet continues making progress. Have the Assigner answer watches immediately,
    // then measure the rate over a short window.
    //
    // The Assigner's replies are set up before the Slicelet starts so that it never observes the
    // Assigner's normal watch pacing, which would hold its first watch request open for seconds.
    withImmediateWatchResponses(testEnv, defaultTarget, useAssignmentChurn = false) {
      val slicelet: SliceletHarness =
        createSlicelet(testEnv)(enableRateLimitingOverrideOpt = Some(true))
      slicelet.start(selfPort = 1234, listenerOpt = None)

      try {
        assertWatchRequestRateBounded(
          clientDescription = "Slicelet",
          getWatchRequestCount = () => getWatchRequestCount
        )
      } finally {
        slicelet.stop()
      }
    }
  }

  /** Returns how many watch requests the Slicelet under test has sent successfully. */
  protected final def getWatchRequestCount: Long = {
    readPrometheusMetric(
      "dicer_client_watch_requests_total",
      targetMetricLabels ++ Vector(
        "clientType" -> ClientType.Slicelet.getMetricLabel,
        "status" -> "success",
        "grpc_status" -> "OK"
      )
    ).toLong
  }
}

/** Owns the test environment and readiness source shared by all Slicelet suite variants. */
object SliceletSuiteBase {

  /** Assigner config used by all test environments in this suite. */
  private val sharedSliceletTestAssignerConfig: TestAssigner.Config = TestAssigner.Config.create(
    assignerConf = new DicerAssignerConf(
      Configs.parseMap(
        // Short watch timeout to more quickly observe Slicelet changes.
        "databricks.dicer.internal.cachingteamonly.watchServerSuggestedRpcTimeoutMillis" -> 500,
        // Shrink the NotReady flapping-protection window so tests that exercise NotReady -> Running
        // transitions don't have to wait for the default 10s timeout.
        "databricks.dicer.assigner.notReadyTimeoutPeriodSeconds" -> 1
      )
    ),
    assignerServiceInfoOpt = Some(SliceletSuite.TEST_ASSIGNER_SERVICE_INFO)
  )

  /** Readiness status that tests set. All suite variants in the process share it. */
  private val readinessStatus: WatchValueCell[ProbeStatus] = new WatchValueCell[ProbeStatus]

  /** Readiness source of [[testEnv]]. Reports [[readinessStatus]], or OK if it was never set. */
  private val readinessSource: ProbeStatusSource = new ProbeStatusSource {
    override def getStatus: ProbeStatus =
      readinessStatus.getLatestValueOpt.getOrElse(ProbeStatuses.ok("dicer-test"))
  }

  /** Lives for the whole test process because OSS runs multiple child suites in one JVM. */
  private lazy val testEnv: InternalDicerTestEnvironment = {
    val env: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create(
      config = sharedSliceletTestAssignerConfig,
      assignerClusterUri = ASSIGNER_CLUSTER_URI,
      readinessSourceOpt = Some(readinessSource)
    )
    sys.addShutdownHook { env.stop() }
    env
  }
}

/**
 * Includes the common test cases from [[SliceletSuite]] plus test cases that apply to
 * the Scala implementation but not the Rust one.
 */
abstract class ScalaSliceletSuite extends SliceletSuiteBase {

  final override protected def expectedClientLanguage: String = "Scala"

  final override protected def configureAppIdentifierForTest(
      name: String,
      instanceId: String): Unit = {
    DicerAppIdentifierTestUtils.configureForTest(name, instanceId)
  }

  final override protected def clearAppIdentifierForTest(): Unit = {
    DicerAppIdentifierTestUtils.clearForTest()
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
  }

  override def afterEach(): Unit = {
    LocationConf.restoreSingletonForTest()
    super.afterEach()
  }

  override protected def createSlicelet(internalTestEnv: InternalDicerTestEnvironment)(
      sliceletHostname: Option[String],
      sliceletUuid: Option[String],
      sliceletKubernetesNamespace: Option[String],
      branch: Option[String],
      extraDbConfFlags: Map[String, Any],
      extraEnvVars: Map[String, String],
      useFakeReadinessProvider: Boolean,
      enableRateLimitingOverrideOpt: Option[Boolean],
      enableRateLimitingFeatureRollout: Boolean): ScalaSliceletHarness = {
    val conf: SliceletConf = createSliceletConf(
      internalTestEnv,
      sliceletHostname,
      sliceletUuid,
      sliceletKubernetesNamespace,
      branch,
      extraDbConfFlags,
      extraEnvVars,
      enableRateLimitingOverrideOpt,
      enableRateLimitingFeatureRollout
    )
    if (useFakeReadinessProvider) {
      val fakeReadinessProvider = new FakeBlockingReadinessProvider()
      new ScalaSliceletHarness(
        Slicelet.forTestStatic.createFromImpl(
          SliceletImpl.createForExternalWithReadinessProvider(
            conf,
            defaultTarget,
            fakeReadinessProvider
          )
        ),
        fakeReadinessProviderOpt = Some(fakeReadinessProvider)
      )
    } else {
      new ScalaSliceletHarness(Slicelet(conf, defaultTarget), fakeReadinessProviderOpt = None)
    }
  }

  /**
   * Creates a [[SliceletConf]], and configures the location information from `extraEnvVars`. See
   * [[createSlicelet]] for the parameters.
   */
  private def createSliceletConf(
      internalTestEnv: InternalDicerTestEnvironment,
      sliceletHostname: Option[String],
      sliceletUuid: Option[String],
      sliceletKubernetesNamespace: Option[String],
      branch: Option[String],
      extraDbConfFlags: Map[String, Any],
      extraEnvVars: Map[String, String],
      enableRateLimitingOverrideOpt: Option[Boolean],
      enableRateLimitingFeatureRollout: Boolean): SliceletConf = {
    // Configure the location information.
    val locationConf: LocationConf = LocationConfTestUtils.newTestLocationConfig(
      envMap = extraEnvVars
    )
    LocationConf.testSingleton(locationConf)

    var rawConf = Map[String, Any](
      "databricks.dicer.slicelet.rpc.port" -> 0,
      "databricks.dicer.assigner.rpc.port" -> internalTestEnv.getAssignerPort,
      "databricks.dicer.assigner.host" -> "localhost",
      "databricks.dicer.slicelet.statetransfer.port" -> 0,
      "databricks.dicer.client.watchFromDataPlane" -> watchFromDataPlane,
      "databricks.dicer.internal.cachingteamonly.allowMultipleSliceletInstances" -> true,
      // Shrink the fallback start delay (default 5s) used when the readiness poller hasn't
      // produced a status, so tests don't have to wait on real time.
      "databricks.dicer.internal.cachingteamonly.blockedReadinessCheckStartDelayMillis" -> 1000
    )
    // Leaving the override unset lets the Slicelet fall back to its default policy.
    for (enableRateLimitingOverride: Boolean <- enableRateLimitingOverrideOpt) {
      rawConf += "databricks.dicer.internal.cachingteamonly.enableRateLimitingOverride" ->
      enableRateLimitingOverride
    }
    rawConf ++= extraDbConfFlags
    for (sliceletHostname: String <- sliceletHostname) {
      rawConf += "databricks.dicer.slicelet.hostname" -> sliceletHostname
    }
    for (sliceletUuid: String <- sliceletUuid) {
      rawConf += "databricks.dicer.slicelet.uuid" -> sliceletUuid
    }
    for (sliceletKubernetesNamespace: String <- sliceletKubernetesNamespace) {
      rawConf += "databricks.dicer.slicelet.kubernetesNamespace" -> sliceletKubernetesNamespace
    }
    for (branch: String <- branch) {
      rawConf += "databricks.branch.name" -> branch
    }

    new ProjectConfByName("test", Configs.parseMap(rawConf)) with SliceletConf {
      override def dicerTlsOptions: Option[TLSOptions] = None
      override def dicerClientTlsOptions: Option[TLSOptions] =
        TestTLSOptions.clientTlsOptionsOpt
      override def dicerServerTlsOptions: Option[TLSOptions] =
        TestTLSOptions.serverTlsOptionsOpt
      override def envVars: Map[String, String] = super.envVars ++ extraEnvVars

      override private[dicer] def isFeatureRolloutFlagEnabled(
          flagName: String,
          target: Target): Boolean =
        if (enableRateLimitingFeatureRollout)
          flagName == DicerClientFeatureRolloutFlag.SLICELET_WATCH_RATE_LIMITING_FLAG_NAME
        else
          super.isFeatureRolloutFlagEnabled(flagName, target)
    }
  }

  override protected def readPrometheusMetric(
      metricName: String,
      labels: Vector[(String, String)]): Double = {
    MetricUtils.getMetricValue(CollectorRegistry.defaultRegistry, metricName, labels.toMap)
  }

  override protected def setReadinessProbeStatusSource(status: ProbeStatus): Unit = {
    // The Scala Slicelet reads readiness from the ProbeStatusManager, so drive its source.
    // The change is observed within one poll interval; tests assert Slicelet state with a waiter.
    readinessStatus.setValue(status)
  }

  test("Slicelet starts successfully when readiness check blocks indefinitely") {
    // Test plan: Verify that the Slicelet starts successfully even when the readiness provider's
    // isReady call blocks indefinitely, using the BLOCKED_READINESS_CHECK_START_DELAY
    // fallback mechanism. Verify the Slicelet starts up and reports NOT_READY initially, then
    // transitions to RUNNING after unblocking the readiness provider.

    val slicelet: SliceletHarness = createSlicelet(testEnv)(useFakeReadinessProvider = true)
    // Setup: Block the readiness provider.
    slicelet.setReadinessProviderBlocked(true)
    slicelet.setReadinessStatus(true)
    val port: Int = 12121
    slicelet.start(selfPort = port, listenerOpt = None)

    // Verify: The Slicelet should still start successfully (signalled by being included in the
    // assignment) despite the blocked readiness check.
    val squid: Squid = waitForSquidWithPort(testEnv, port)

    // Verify: The Slicelet should report NOT_READY, the default readiness starting state.
    // Use AssertionWaiter since the readiness poller runs in its own execution context.
    AssertionWaiter("The Slicelet is reporting NOT_READY").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      assert(requestOpt.get.subscriberData.isInstanceOf[SliceletData])
      val sliceletData = requestOpt.get.subscriberData.asInstanceOf[SliceletData]
      assert(sliceletData.state == SliceletState.NotReady)
    }

    // Now unblock the readiness provider. It is already set to report ready.
    slicelet.setReadinessProviderBlocked(false)

    // Verify: The Slicelet should transition to RUNNING.
    // AssertionWaiter will retry until the readiness poller (which runs in real time) detects the
    // change.
    AssertionWaiter("The Slicelet is reporting RUNNING").await {
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.nonEmpty)
      assert(requestOpt.get.subscriberData.isInstanceOf[SliceletData])
      val sliceletData = requestOpt.get.subscriberData.asInstanceOf[SliceletData]
      assert(sliceletData.state == SliceletState.Running)
    }

    slicelet.stop()
  }

  test("Slicelet sends heartbeats without load when reading the load fails") {
    // Test plan: Verify that when reading the load fails, the Slicelet still sends heartbeats,
    // without load, and fires a DEGRADED alert. Verify this by starting a Slicelet whose clock is
    // 1 hour before SliceMetrics.MAX_WINDOW_EPOCH_SECONDS and waiting for a heartbeat with load.
    // Then move the clock past the limit, which makes reading the load fail, and wait for a
    // heartbeat with no load and for the alert.

    // Note: this test is Scala-only because the Rust Slicelet always uses the system clock.
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    // The clock must be near the limit before the Slicelet exists: its load counters measure time
    // from their creation in `Int` seconds, which overflows if the clock then jumps ~68 years.
    val sliceletSec: FakeSequentialExecutionContext =
      FakeSequentialExecutionContext.create("fake-clock-slicelet")
    val fakeClock: FakeTypedClock = sliceletSec.getClock
    val secondsToLimit: Long =
      SliceletData.SliceMetrics.MAX_WINDOW_EPOCH_SECONDS - fakeClock.instant().getEpochSecond
    fakeClock.advanceBy((secondsToLimit - 1.hour.toSeconds).seconds)

    val conf: SliceletConf = createSliceletConf(
      testEnv,
      sliceletHostname = Some(generateSliceletHostname()),
      sliceletUuid = Some(UUID.randomUUID().toString),
      sliceletKubernetesNamespace = Some("localhost-namespace"),
      branch = None,
      extraDbConfFlags = Map.empty,
      extraEnvVars = defaultExtraEnvVars,
      enableRateLimitingOverrideOpt = Some(false),
      enableRateLimitingFeatureRollout = false
    )
    val sliceletImpl: SliceletImpl = SliceletImpl.create(
      sliceletSec,
      WatchAddress.fromHostPort(conf.assignerHost, conf.dicerAssignerRpcPort, Some("https")),
      conf,
      expectedSliceletTargetIdentifier,
      RealBlockingReadinessProvider
    )
    val slicelet =
      new ScalaSliceletHarness(
        Slicelet.forTestStatic.createFromImpl(sliceletImpl),
        fakeReadinessProviderOpt = None
      )
    slicelet.start(selfPort = 1234, listenerOpt = None)
    val squid: Squid = slicelet.squid
    setAndFreezeAssignment(testEnv, createProposal(("" -- ∞) -> Seq(squid)))

    // Returns the SliceletData of the latest heartbeat from the Slicelet. Heartbeats come at the
    // Assigner's real-time watch timeout, but retries after a failed watch wait on the fake clock,
    // so move it a little on each call.
    def getLatestSliceletData: SliceletData = {
      fakeClock.advanceBy(10.milliseconds)
      val requestOpt: Option[ClientRequest] = getLatestSliceletWatchRequest(testEnv, squid)
      assert(requestOpt.isDefined)
      requestOpt.get.subscriberData match {
        case sliceletData: SliceletData => sliceletData
        case other => fail(s"expected SliceletData, got $other")
      }
    }
    AssertionWaiter("Wait for a heartbeat with load").await {
      val sliceletData: SliceletData = getLatestSliceletData
      assert(sliceletData.attributedMetrics.nonEmpty)
      assert(sliceletData.unattributedMetricsOpt.isDefined)
    }

    val alertCountTracker: MetricUtils.ChangeTracker[Int] = MetricUtils.ChangeTracker { () =>
      MetricUtils.getPrefixLoggerErrorCount(
        Severity.DEGRADED,
        CachingErrorCode.SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
        prefix = sliceletImpl.toString
      )
    }
    fakeClock.advanceBy(2.hours)
    AssertionWaiter("Wait for a heartbeat without load and the alert").await {
      val sliceletData: SliceletData = getLatestSliceletData
      assert(sliceletData.attributedMetrics.isEmpty)
      assert(sliceletData.unattributedMetricsOpt.isEmpty)
      assert(alertCountTracker.totalChange() >= 1)
    }

    slicelet.stop()
  }

  // TODO(<internal bug>): Move this test to SliceletSuiteBase once the Rust Slicelet resolves rollout
  // flags too, so that it covers both implementations.
  test("The watch rate-limiting rollout flag bounds the Slicelet's watch request rate") {
    // Test plan: Verify that a Slicelet rate limits its watch requests when the watch rate-limiting
    // rollout flag is enabled for its target, which is how rate limiting reaches production
    // Slicelets. Verify this by leaving the rate-limiting conf override unset, so that the Slicelet
    // has to resolve the flag, enabling it via createSlicelet, and then holding the Slicelet to
    // the same rate bound that the conf override is held to in SliceletSuiteBase.
    withImmediateWatchResponses(testEnv, defaultTarget, useAssignmentChurn = false) {
      val slicelet: SliceletHarness = createSlicelet(testEnv)(
        enableRateLimitingOverrideOpt = None,
        enableRateLimitingFeatureRollout = true
      )
      slicelet.start(selfPort = 1234, listenerOpt = None)

      try {
        assertWatchRequestRateBounded(
          clientDescription = "Slicelet",
          getWatchRequestCount = () => getWatchRequestCount
        )
      } finally {
        slicelet.stop()
      }
    }
  }

  // This test case only makes sense for Scala, because the Rust Slicelet notifies the application
  // of assignment changes through a stream rather than a listener.
  test("Slicelet Listener Upcalls are Serial") {
    // Test plan: Create a Slicelet with a very slow (blocked by test) listener. Supply three
    // consecutive assignments and verify that the Slicelet observes the first assignment, and then
    // then the third assignment.

    // Create a listener with a lock we can use in the test to block upcalls.
    val listenerLock = new ReentrantLock()
    val listenerEvents = new mutable.ArrayBuffer[SliceSetImpl]

    // Create an initial proposal to freeze the assignment before starting the Slicelet (otherwise
    // starting the Slicelet first would trigger initial assignment generation, which would then
    // race with any subsequent assignment freeze).
    val initialProposal = createProposal(("" -- ∞) -> Seq("other_pod"))
    TestUtils.awaitResult(setAndFreezeAssignment(testEnv, initialProposal), Duration.Inf)

    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    val listener = new SliceletListener {
      override def onAssignmentUpdated(): Unit = {
        // Get the latest assignment from the Slicelet before acquiring the lock so that we can
        // figure out what assignment we had when the Slicelet called us, rather than what
        // assignment we had by the time the lock could be acquired.
        val assignedSlices: Seq[Slice] =
          try slicelet.assignedSlices
          catch {
            case _: IllegalStateException =>
              // It's possible that the Slicelet has already been stopped and we're receiving a
              // delayed upcall, so we couldn't call back into it.
              return
          }
        withLock(listenerLock) {
          listenerEvents.append(SliceSetImpl(assignedSlices))
        }
      }
    }

    // Start the slicelet with the blockable listener.
    slicelet.start(selfPort = 1234, Some(listener))
    val squid: Squid = slicelet.squid

    // Wait for the initial assignment to be received by the listener to prevent a race between the
    // first real assignment and the initial assignment.
    AssertionWaiter("Wait for initial empty assignment").await {
      withLock(listenerLock) {
        assert(listenerEvents == Seq[SliceSetImpl](SliceSetImpl()))
      }
    }

    // Block listener upcalls by holding its lock while three assignments are delivered. The
    // Slicelet's state should be updated after each assignment (verified by calling
    // `isAffinitized`), but only two assignments will be received by the listener.
    withLock(listenerLock) {
      // First assignment adds [Kili, Ori)
      val proposal1 = createProposal(
        ("" -- "Dori") -> Seq("Pod2"),
        ("Dori" -- "Kili") -> Seq("Pod0"),
        ("Kili" -- "Nori") -> Seq(squid),
        ("Nori" -- "Ori") -> Seq(squid),
        ("Ori" -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal1)
      AssertionWaiter("Wait for proposal1").await {
        assert(isAssigned(slicelet, "Kili"))
        // Ensure the Slicelet has already tried to execute the listener for the assignment
        // committed from proposal1 (but the execution is blocked by the lock).
        assert(listenerLock.hasQueuedThreads)
      }

      // Second assignment adds [Fili, Kili)
      val proposal2 = createProposal(
        ("" -- "Dori") -> Seq("Pod2"),
        ("Dori" -- "Fili") -> Seq("Pod0"),
        ("Fili" -- "Nori") -> Seq(squid),
        ("Nori" -- "Ori") -> Seq(squid),
        ("Ori" -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal2)
      AssertionWaiter("Wait for proposal2").await {
        assert(isAssigned(slicelet, "Fili"))
      }

      // Third assignments removes [Nori, Ori)
      val proposal3 = createProposal(
        ("" -- "Dori") -> Seq("Pod2"),
        ("Dori" -- "Fili") -> Seq("Pod0"),
        ("Fili" -- "Nori") -> Seq(squid),
        ("Nori" -- "Ori") -> Seq("Pod0"),
        ("Ori" -- ∞) -> Seq("Pod3")
      )
      setAndFreezeAssignment(testEnv, proposal3)
      AssertionWaiter("Wait for proposal3").await {
        assert(!isAssigned(slicelet, identityKey("Nori")))
      }
    } // Release listenerLock, unblocking the listener upcalls.
    // Await the two expected deltas.
    val expected = Seq[SliceSetImpl](
      SliceSetImpl(),
      SliceSetImpl("Kili" -- "Ori"),
      SliceSetImpl("Fili" -- "Nori")
    )
    AssertionWaiter("Wait for deltas").await {
      withLock(listenerLock) {
        assert(listenerEvents == expected)
      }
    }
    slicelet.stop()
  }

  // This test case only makes sense for Scala, because the Rust Slicelet notifies the application
  // of assignment changes through a stream rather than a listener. This means that in Rust, the
  // application's processing of an assignment change is in a call stack that does not involve any
  // Dicer code.
  test("Slow listener doesn't block assignment distribution") {
    // Test plan: Verify that a listener which blocks or is otherwise slow does not block the
    // Slicelet itself (i.e. it can still receive assignments). Verify this by creating a Slicelet
    // whose listener blocks on upcalls, then distribute three assignments. After each assignment
    // distribution, verify that the Slicelet incorporates the assignment even while the listener
    // is blocked. Finally, verify that the listener code observes only the latest assignment in
    // each callback: in this test case, the listener observes only the first assignment (after
    // which it blocks) and the last assignment (which it observes after unblocking).
    val slicelet: SliceletHarness = createSlicelet(testEnv)()

    // Before starting the Slicelet, set an assignment excluding the Slicelet.
    val assignment1: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(("" -- ∞) -> Seq("other_pod"))
      ),
      Duration.Inf
    )

    // Set-up the listener that will block on its first upcall.
    val promise1 = Promise[Seq[Slice]]
    val block1 = Promise[Unit]
    val promise2 = Promise[Seq[Slice]]
    val listener = new SliceletListener {
      override def onAssignmentUpdated(): Unit = {
        logger.info(s"onAssignmentUpdated called")
        val assignedSlices: Seq[Slice] = slicelet.assignedSlices
        if (promise1.isCompleted) {
          promise2.trySuccess(assignedSlices)
        } else {
          promise1.success(assignedSlices)
          TestUtils.awaitResult(block1.future, Duration.Inf)
        }
      }
    }
    // Start the Slicelet and wait for it to receive the first assignment.
    slicelet.start(selfPort = 1234, Some(listener))
    val squid: Squid = slicelet.squid
    assert(
      TestUtils.awaitResult(promise1.future, Duration.Inf) == assignment1
        .getSliceSetForResource(squid)
        .slices
    )

    // While the listener is blocked, deliver a second and third assignment. The Slicelet should
    // learn about these assignments even though the listener is blocked.
    val assignment2: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(("" -- ∞) -> Seq(squid))
      ),
      Duration.Inf
    )
    AssertionWaiter("Wait for assignment2").await {
      assert(slicelet.latestAssignmentOpt.contains(assignment2))
    }
    val assignment3: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(
          ("" -- "m") -> Seq("other_pod"),
          ("m" -- ∞) -> Seq(squid)
        )
      ),
      Duration.Inf
    )
    AssertionWaiter("Wait for assignment3").await {
      assert(slicelet.latestAssignmentOpt.contains(assignment3))
    }

    // Now unblock the listener, and verify that the next assignment it learns about is assignment3.
    block1.success(())
    AssertionWaiter("Wait for promise2").await {
      assert(
        TestUtils.awaitResult(promise2.future, Duration.Inf) == assignment3
          .getSliceSetForResource(squid)
          .slices
      )
    }
  }

  // This test case only makes sense for Scala, for the same reason mentioned on the "Slow listener
  // doesn't block assignment distribution" test case above.
  test("Listener exceptions don't prevent future assignment notifications") {
    // Test plan: verify that exceptions thrown by a buggy listener are caught and do not prevent
    // notification of future assignments.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()

    // Before starting the Slicelet, bootstrap an assignment.
    val assignment1: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(("" -- ∞) -> Seq("other_pod"))
      ),
      Duration.Inf
    )
    // Start the Slicelet with a listener that throws when it receives the first notification.
    val promise1 = Promise[Seq[Slice]]
    val promise2 = Promise[Seq[Slice]]
    val listener = new SliceletListener {
      override def onAssignmentUpdated(): Unit = {
        logger.info(s"onAssignmentUpdated called")
        val assignedSlices: Seq[Slice] = slicelet.assignedSlices
        if (promise1.isCompleted) {
          promise2.success(assignedSlices)
        } else {
          promise1.success(assignedSlices)
          throw new RuntimeException("buggy listener")
        }
      }
    }
    slicelet.start(selfPort = 1234, Some(listener))

    // Await the first assignment notification.
    AssertionWaiter("Wait for assignment1").await {
      assert(slicelet.latestAssignmentOpt.contains(assignment1))
    }
    val squid: Squid = slicelet.squid
    assert(
      TestUtils.awaitResult(promise1.future, Duration.Inf) == assignment1
        .getSliceSetForResource(squid)
        .slices
    )

    // Supply a second assignment and verify that the listener observes it.
    val assignment2: Assignment = TestUtils.awaitResult(
      setAndFreezeAssignment(
        testEnv,
        createProposal(("" -- ∞) -> Seq(squid))
      ),
      Duration.Inf
    )
    AssertionWaiter("Wait for assignment2").await {
      assert(slicelet.latestAssignmentOpt.contains(assignment2))
    }
    assert(
      TestUtils.awaitResult(promise2.future, Duration.Inf) == assignment2
        .getSliceSetForResource(squid)
        .slices
    )
  }

  test("Usable before start") {
    // Test plan: Verify that a Slicelet can be used before it is started, and it will behave as if
    // the Slicelet is not assigned any slices. First we create a Slicelet, and check it doesn't own
    // anything based on `createHandle` and `assignedSlices`. We also verify that `resourceAddress`
    // throws. Then we start the Slicelet, assign the full Slice to it, and verify its ownership
    // with the same methods.
    val slicelet: SliceletHarness = createSlicelet(testEnv)()
    val testKeys: Seq[SliceKey] = Seq("", fp("Dori"))

    assert(slicelet.assignedSlices.isEmpty)
    for (key: SliceKey <- testKeys) {
      Using.resource(slicelet.createHandle(key)) { handle =>
        assert(!handle.isAssignedContinuously)
        handle.incrementLoadBy(1)
      }
    }
    // Load gets reported as unattributed.
    val attributedLoad: Double =
      TestClientUtils.getAttributedLoadMetric(expectedSliceletTargetIdentifier)
    assert(attributedLoad == 0)
    val unattributedMetrics: Double =
      TestClientUtils.getUnattributedLoadMetric(expectedSliceletTargetIdentifier)
    assert(unattributedMetrics == testKeys.size)

    assertThrow[IllegalStateException]("Slicelet must be started before accessing squid") {
      slicelet.resourceAddress
    }

    slicelet.start(selfPort = 1234, listenerOpt = None)

    // Assign all keys to the Slicelet, and then verify ownership.
    val proposal = createProposal(("" -- ∞) -> Seq(waitForSquidWithPort(testEnv, 1234)))
    setAndFreezeAssignment(testEnv, proposal)
    waitForAssignment(slicelet, "")

    assert(slicelet.assignedSlices == Seq("" -- ∞))
    for (key: SliceKey <- testKeys) {
      Using.resource(slicelet.createHandle(key)) { handle =>
        assert(handle.isAssignedContinuously)
        handle.incrementLoadBy(1)
      }
    }
    // Load gets reported as attributed.
    assert(
      TestClientUtils
        .getAttributedLoadMetric(expectedSliceletTargetIdentifier) == attributedLoad + testKeys.size
    )
    assert(
      TestClientUtils
        .getUnattributedLoadMetric(expectedSliceletTargetIdentifier) == unattributedMetrics
    )

    // `resourceAddress` should no longer throw.
    assert(slicelet.resourceAddress.uri.getPort == 1234)

    slicelet.stop()
  }

  // The metric that this test case verifies is only there temporarily to help us determine if it's
  // safe to start making Scala clients populate their k8s cluster URIs, so there's no point in
  // adding it to the Rust Slicelet.
  test("Records location info in location info metric") {
    // Test plan: Verify that the location information is recorded in the location info metric.
    // Verify this by creating a Slicelet (intentionally do not start it, to check that the metric
    // is recorded at construction time), and checking that the metric is set to 1 for the expected
    // labels values.
    createSlicelet(testEnv)()
    assertResult(1)(
      MetricUtils
        .getMetricValue(
          CollectorRegistry.defaultRegistry,
          metric = "dicer_slicelet_location_info",
          labels = Map(
            "targetCluster" -> expectedSliceletTargetIdentifier.getTargetClusterLabel,
            "targetName" -> expectedSliceletTargetIdentifier.getTargetNameLabel,
            "whereAmIClusterUri" -> expectedWhereAmIClusterUri
          )
        )
        .toInt
    )
  }

  test("Readiness polls after start do not keep creating watch channels") {
    // Test plan: Verify that the Slicelet creates at most 2 watch channels after starting
    // when no redirects occur. Verify this by starting a Slicelet with a very short readiness
    // poll interval, waiting for the first watch channel to be created, then waiting a further
    // small amount of time and checking the counter has not climbed past 2.
    //
    // This is a regression test for a combination of bugs that caused a new watch channel to be
    // created every time the readiness poller looped.
    // - The first bug attempted to start the SliceLookup on every poller loop instead of on
    //   just the first iteration.
    // - The second bug created a new WatchStubManager (and thus, new watch channel) on each
    //   call to SliceLookup::start, regardless of whether the SliceLookup's
    //   AssignmentSyncStateMachine driver had already been started.
    val clientNameLabels: Vector[(String, String)] =
      Vector("clientName" -> s"dicer-slicelet-${defaultTarget.name}")

    // Setup: Configure the readiness poller to cycle very quickly so that our subsequent shameful
    // sleep for 200 ms is very likely to span multiple polls (the default interval is 1 s).
    val slicelet: SliceletHarness = createSlicelet(testEnv)(
      extraDbConfFlags =
        Map("databricks.dicer.internal.cachingteamonly.readinessProviderPollIntervalMillis" -> 10)
    )
    slicelet.start(selfPort = 1234, listenerOpt = None)

    // Setup: wait for the first watch channel, created when the readiness watcher starts the lookup
    // on the first poll.
    AssertionWaiter("Wait for the first watch channel to be created").await {
      assert(
        readPrometheusMetric("dicer_client_watch_channels_created_total", clientNameLabels) >= 1.0
      )
    }

    // Setup: the readiness poller period is configured to 10 ms above. Waiting for 200 ms
    // makes it very likely that the poller will loop more than 2 times, which would have
    // triggered the redundant watch channel creation before the bugs were fixed. Since we
    // are waiting for an event (watch channel creation) to not happen, waiting is the best
    // we can do and may be flaky under high CPU contention.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()

    // Verify: watch channels created metric is at most 2. The first channel should be created
    // on the first loop of the readiness poller. The second channel may be created when the
    // readiness poller timeout is reached (see the implementation for details on why a
    // timeout helps defend against a blocked readiness provider). This validation does not
    // assume that the second bug in the test plan comment above has been fixed.
    val watchChannelsCreated: Double =
      readPrometheusMetric("dicer_client_watch_channels_created_total", clientNameLabels)
    assert(watchChannelsCreated >= 1.0 && watchChannelsCreated <= 2.0)
  }
}

object SliceletSuite {

  /** The Assigner's cluster location. */
  val ASSIGNER_CLUSTER_URI: URI =
    URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01")

  /**
   * Data plane cluster Slicelet cluster location (local Slicelets are in [[ASSIGNER_CLUSTER_URI]]).
   */
  val DATA_PLANE_SLICELET_CLUSTER_URI: URI =
    URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype1/kjfna2")

  /** The Assigner's service info used in the Slicelet suite. */
  val TEST_ASSIGNER_SERVICE_INFO: AssignerServiceInfo = AssignerServiceInfo(
    name = "test-assigner",
    instanceId = "test-instance-id"
  )
}

/** A Slicelet listener that logs all its calls for analysis later. */
private class LoggingListener(slicelet: SliceletHarness) extends SliceletListener {

  /** All the events received by onAssignmentUpdated. */
  private val events = new ArrayBuffer[SliceSetImpl]

  /** Guards [[events]]. */
  private val lock = new ReentrantLock()

  /**
   * Waits for an entry in the log that `assigned` set of Slices that are being newly assigned and
   * `unassigned` set of Slices that are being removed.
   */
  def waitForEntry(assigned: SliceSetImpl): Unit = {
    AssertionWaiter(s"Waiting for upcall ($assigned)").await {
      withLock(lock) {
        assert(events.contains(assigned))
      }
    }
  }

  override def onAssignmentUpdated(): Unit = {
    val assignedSlices: Seq[Slice] =
      try slicelet.assignedSlices
      catch {
        case _: IllegalStateException =>
          // It's possible that the Slicelet has already been stopped and we're receiving a
          // delayed upcall, so we couldn't call back into it.
          return
      }
    withLock(lock) {
      events.append(SliceSetImpl(assignedSlices))
    }
  }
}

/**
 * Mixin that makes [[SliceletSuiteBase.targetFactory]] create Kubernetes targets, or plain name
 * targets when no cluster URI is given.
 */
private[external] trait SliceletSuiteWithKubernetesTargetFactory extends SliceletSuiteBase {
  override protected def targetFactory: (Option[URI], String) => Target =
    (clusterUriOpt: Option[URI], name: String) =>
      clusterUriOpt match {
        case Some(clusterUri: URI) => Target.createKubernetesTarget(clusterUri, name)
        case None => Target(name)
      }
}

/**
 * Mixin that makes [[SliceletSuiteBase.targetFactory]] create app targets with a safe-transformed
 * name and instance ID "instance-id". The cluster URI is ignored.
 */
private[external] trait SliceletSuiteWithAppTargetFactory extends SliceletSuiteBase {
  override protected def targetFactory: (Option[URI], String) => Target =
    (_, name: String) => Target.createAppTarget(transformToSafeAppTargetName(name), "instance-id")
}
