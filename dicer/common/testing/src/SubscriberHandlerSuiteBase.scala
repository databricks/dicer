package com.databricks.dicer.common.testing

import scala.concurrent.{Await, Future}
import scala.concurrent.duration._

import com.databricks.api.proto.dicer.common.{
  ClientResponseP,
  DiffAssignmentP,
  SyncAssignmentStateP
}
import com.google.protobuf.ByteString
import com.databricks.caching.util.{
  AssertionWaiter,
  KubernetesClusterUri,
  MetricUtils,
  StatusUtils,
  TestUtils
}
import com.databricks.caching.util.TestUtils.TestName
import com.databricks.dicer.assigner.ProposedAssignment
import com.databricks.dicer.common.{
  Assignment,
  ClerkData,
  ClientRequest,
  ClientResponse,
  DiffAssignment,
  Generation,
  Incarnation,
  SliceletData,
  SliceletState,
  SubscriberData,
  SubscriberHandlerMetrics,
  SyncAssignmentState,
  TargetHelper,
  Version,
  WatchServerHelper
}
import com.databricks.dicer.common.SubscriberHandler.{Location, MetricsKey}
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.common.testing.SliceTestUtils.{
  createLooseGeneration,
  createRandomProposal,
  createTestSquid
}
import com.databricks.dicer.external.{AppTarget, Target}
import com.databricks.testing.DatabricksTest
import io.grpc.Status
import java.net.URI

import com.databricks.dicer.common.Version.LATEST_VERSION

/**
 * Abstract base class for SubscriberHandler tests that contains test logic that should work
 * across implementations.
 *
 * Concrete implementations (ScalaSubscriberHandlerSuite, RustSubscriberHandlerSuite) must
 * implement the abstract methods to provide language-specific behavior.
 */
abstract class SubscriberHandlerSuiteBase extends DatabricksTest with TestName {

  /** Timeout to request for watch requests. */
  protected val TIMEOUT: FiniteDuration = 1.minute

  /**
   * Poll interval to use when asserting metrics values. Longer than default to avoid frequent
   * polling metrics from Rust subprocess.
   */
  private val METRICS_ASSERTION_POLL_INTERVAL: FiniteDuration = 50.milliseconds

  // As defined above, the default client watch RPC timeout in this test is 1 minute, so the
  // expected server-side watch processing timeout without jitter is 55 seconds. A jitter ratio
  // of 40% gives +/-20%, or +/-11 seconds. However, in this case, since the client watch RPC
  // timeout is sufficiently large, this could push the server-side timeout beyond the client's
  // watch RPC timeout. We therefore cap the jitter at +/-2.5 seconds, giving watch processing
  // timeout bounds of [52.5, 57.5] seconds. See SubscriberHandler.getWatchProcessingTimeout
  // for more details on how this calculation is done.

  /** Minimum processing timeout with jitter for requests using this suite's TIMEOUT. */
  protected final def getMinWatchRequestTimeoutWithJitter: FiniteDuration = 52.5.seconds

  /** Maximum processing timeout with jitter for requests using this suite's TIMEOUT. */
  protected final def getMaxWatchRequestTimeoutWithJitter: FiniteDuration = 57.5.seconds

  /** Target to use for the current test. */
  protected def target: Target =
    Target.createKubernetesTarget(
      new URI("kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01"),
      getSafeName
    )

  /**
   * Creates a SubscriberHandlerHarness for testing. The driver manages the handler lifecycle
   * and provides methods to interact with it.
   *
   * @param handlerLocation The location of the handler.
   * @param handlerTarget The target for which the hanlder is serving.
   * @return A driver that can be used to interact with the handler.
   */
  protected def createDriver(
      handlerLocation: Location,
      handlerTarget: Target): SubscriberHandlerHarness

  /**
   * Reads a Prometheus metric from the test infrastructure.
   *
   * For histograms, append "_count" or "_sum" to the metric name as needed.
   *
   * @param metricName The name of the metric to read.
   * @param labels The labels to filter the metric by.
   * @return The value of the metric (0.0 if not found).
   */
  protected def readPrometheusMetric(metricName: String, labels: Vector[(String, String)]): Double

  /** Creates [[SliceletData]] for a Slicelet with the given address. */
  protected def createSliceletData(uri: String): SliceletData = {
    SliceletData(
      createTestSquid(uri),
      SliceletState.Running,
      "localhostNamespace",
      attributedMetrics = Vector.empty,
      unattributedMetricsOpt = None,
      keyCardinalityEstimateOpt = None
    )
  }

  /** Creates a simulated watch request from a subscriber with the given data. */
  protected final def createClientRequest(
      knownGeneration: Generation,
      data: SubscriberData,
      debugName: String,
      requestTarget: Target = target,
      version: Long = Version.LATEST_VERSION,
      alternativeTargetOpt: Option[AppTarget] = None,
      clusterUriOpt: Option[KubernetesClusterUri] = None): ClientRequest = {
    ClientRequest(
      requestTarget,
      SyncAssignmentState.KnownGeneration(knownGeneration),
      debugName,
      TIMEOUT,
      data,
      supportsSerializedAssignment = true,
      version = version,
      alternativeTargetOpt = alternativeTargetOpt,
      clusterUriOpt = clusterUriOpt,
      regionUriOpt = None
    )
  }

  /**
   * Creates a random assignment to `uris` with `generation`. URIs map to Squids according to
   * [[createTestSquid()]].
   */
  protected final def createRandomAssignment(
      generation: Generation,
      uris: Seq[String],
      numSlices: Int = 10): Assignment = {
    ProposedAssignment(
      predecessorOpt = None,
      sliceMap = createRandomProposal(
        numSlices,
        uris.map(uri => createTestSquid(uri)).toVector,
        numMaxReplicas = 1,
        new scala.util.Random
      ),
      assignerServiceInfoOpt = None
    ).commit(
      isFrozen = false,
      generation
    )
  }

  /** Gets the number of subscribers of the given type for the target and handler location. */
  private def getNumSubscribers(
      handlerTarget: Target,
      clientType: String,
      handlerLocation: Location,
      version: Long): Long = {
    readPrometheusMetric(
      "dicer_subscriber_num_subscribers",
      Vector(
        "targetCluster" -> handlerTarget.getTargetClusterLabel,
        "targetName" -> handlerTarget.name,
        "targetInstanceId" -> handlerTarget.getTargetInstanceIdLabel,
        "type" -> clientType,
        "version" -> version.toString,
        "handlerLocation" -> handlerLocation.toString
      )
    ).toLong
  }

  /** Gets the number of Clerks for the target, handler location, and version. */
  private def getNumClerks(
      handlerTarget: Target,
      handlerLocation: Location,
      version: Long = Version.LATEST_VERSION): Long =
    getNumSubscribers(handlerTarget, "Clerk", handlerLocation, version)

  /** Gets the number of Slicelets for the target, handler location, and version. */
  private def getNumSlicelets(
      handlerTarget: Target,
      handlerLocation: Location,
      version: Long = Version.LATEST_VERSION): Long =
    getNumSubscribers(handlerTarget, "Slicelet", handlerLocation, version)

  /** Labels that identify the target and location of a subscriber handler. */
  private def handlerMetricLabels(target: Target, location: Location): Vector[(String, String)] = {
    Vector(
      "targetCluster" -> target.getTargetClusterLabel,
      "targetName" -> target.getTargetNameLabel,
      "targetInstanceId" -> target.getTargetInstanceIdLabel,
      "handlerLocation" -> location.toString
    )
  }

  /** Reads the completed watch response count for each response type. */
  protected def getWatchResponseTypeCounts(location: Location): Map[String, Double] = {
    val labels: Vector[(String, String)] = handlerMetricLabels(target, location)
    Vector("Assignment", "ReportServerGeneration", "EchoClientGeneration").map {
      responseType: String =>
        responseType -> readPrometheusMetric(
          "dicer_client_watch_response_type_total",
          labels :+ ("responseType" -> responseType)
        )
    }.toMap
  }

  /**
   * Helper to get the count of the `caching_errors` alert counter fired for the watch-response
   * near-or-exceeding-limit error code.
   */
  private def getWatchResponseNearLimitAlertCount(): Double = {
    val labels: Vector[(String, String)] = Vector(
      "error_code" -> "SUBSCRIBER_HANDLER_WATCH_RESPONSE_NEAR_OR_EXCEEDING_LIMIT"
    )
    // Note: The Rust prometheus_client crate appends `_total` to counter names, so we try to read
    // both metrics
    readPrometheusMetric("caching_errors", labels) +
    readPrometheusMetric("caching_errors_total", labels)
  }

  /**
   * Gets the number of watch requests matching the given `handlerTarget`, `requestTarget`,
   * `alternativeTargetOpt`, and `senderClusterUri` parameters (a request that did not populate its
   * alternativeTarget matches `alternativeTargetOpt` = `None`, and one that did not populate its
   * sender cluster URI matches `senderClusterUri` = "unknown").
   */
  private def getNumWatchRequests(
      handlerTarget: Target,
      requestTarget: Target,
      metricsKey: MetricsKey,
      handlerLocation: Location,
      alternativeTargetOpt: Option[AppTarget],
      senderClusterUri: String): Double = {
    val (alternativeTargetName, alternativeTargetInstanceId): (String, String) =
      SubscriberHandlerMetrics.getAlternativeTargetLabels(alternativeTargetOpt)
    readPrometheusMetric(
      "dicer_watch_requests_total",
      Vector(
        "handlerTargetCluster" -> handlerTarget.getTargetClusterLabel,
        "handlerTargetName" -> handlerTarget.name,
        "handlerTargetInstanceId" -> handlerTarget.getTargetInstanceIdLabel,
        "requestTargetCluster" -> requestTarget.getTargetClusterLabel,
        "requestTargetName" -> requestTarget.name,
        "requestTargetInstanceId" -> requestTarget.getTargetInstanceIdLabel,
        "type" -> metricsKey.typeLabel,
        "version" -> metricsKey.versionLabel,
        "handlerLocation" -> handlerLocation.toString,
        "alternativeTargetName" -> alternativeTargetName,
        "alternativeTargetInstanceId" -> alternativeTargetInstanceId,
        "senderClusterUri" -> senderClusterUri
      )
    )
  }

  /** Gets the number of watch requests that were load shed. */
  private def getNumWatchRequestsLoadShed(target: Target): Double = {
    readPrometheusMetric(
      "dicer_watch_requests_load_shed_total",
      Vector(
        "targetCluster" -> target.getTargetClusterLabel,
        "targetName" -> target.getTargetNameLabel,
        "targetInstanceId" -> target.getTargetInstanceIdLabel
      )
    )
  }

  /**
   * Tests two subscribers with overlapping lifetimes watching assignment via a
   * [[com.databricks.dicer.common.SubscriberHandler]]. Validates that metrics tracking recent
   * subscribers are updated as expected throughout, and that subscribers are informed when fresh
   * assignments are received by the handler:
   *
   *  - Attaches the first subscriber, which has knowledge of no prior assignment.
   *  - Attaches the second subscriber, which has knowledge of the assignment at generation 42.
   *  - Inform the handler of the assignment at generation 42, which should be conveyed to the
   *    first subscriber, but not the second (since it already has that assignment).
   *  - Advance time such that the second subscriber's request times out.
   *  - Have the second subscriber repeatedly poll for a long enough time that the first subscriber
   *    is no longer "recently seen" from the perspective of metrics.
   *  - Stop the handler and verify that recently-seen metrics drop to zero.
   *
   * @param handlerLocation The location of the handler to test.
   * @param data1 Data for the first subscriber.
   * @param data2 Data for the second subscriber.
   */
  private def runSubscriberLifetimeTest(
      handlerLocation: Location,
      data1: SubscriberData,
      data2: SubscriberData): Unit = {
    val testTarget: Target = target
    val driver: SubscriberHandlerHarness = createDriver(handlerLocation, testTarget)
    val generation: Generation = Generation(Incarnation(4), 42)

    // Track the number of handleWatch calls made for the target, used for draining to make sure
    // time advancement happens after all handleWatch calls have registered their timeout sleeps.
    var handleWatchCount: Int = 0

    // Attach a first subscriber that has no knowledge of any assignments.
    val fut1: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(Generation.EMPTY, data1, "subscriber1", testTarget),
      redirectOpt = None
    )
    handleWatchCount += 1

    // Verify that metrics are updated after the `handleWatch` call above completes.
    var expectedNumClerks: Long = 0
    var expectedNumSlicelets: Long = 0
    data1 match {
      case ClerkData => expectedNumClerks += 1
      case _: SliceletData => expectedNumSlicelets += 1
    }
    // Wrap the metrics assertion in an AssertionWaiter, because Rust handlers run in a sub-process
    // and metrics update asynchronously.
    AssertionWaiter(
      "Metrics updated after first subscriber",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation) == expectedNumClerks)
      assert(getNumSlicelets(testTarget, handlerLocation) == expectedNumSlicelets)
    }

    // Attach a second subscriber that already knows about the assignment we're about to inject.
    val fut2: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(generation, data2, "subscriber2", testTarget),
      redirectOpt = None
    )
    handleWatchCount += 1

    data2 match {
      case ClerkData => expectedNumClerks += 1
      case _: SliceletData => expectedNumSlicelets += 1
    }
    AssertionWaiter(
      "Metrics updated after second subscriber",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation) == expectedNumClerks)
      assert(getNumSlicelets(testTarget, handlerLocation) == expectedNumSlicelets)
    }

    // Supply an assignment that satisfies the first subscriber but not the second, since it is
    // waiting for a more recent assignment.
    val assignment: Assignment =
      createRandomAssignment(generation, Vector("pod0", "pod1"))
    driver.setAssignment(assignment)
    val response1: ClientResponse =
      ClientResponse.fromProto(TestUtils.awaitResult(fut1, Duration.Inf))
    assert(
      response1.syncState == SyncAssignmentState.KnownAssignment(
        assignment.toDiff(Generation.EMPTY)
      )
    )
    // Sleep a short period here, since Rust code is running in a sub-process and the response is
    // sent asynchronously.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    assert(!fut2.isCompleted)

    // After the timeout is up, the second subscriber should receive a response indicating that the
    // known assignment has not advanced. Drain to ensure fut2's timeout is registered before
    // advancing time.
    driver.waitForSubscriberHandler(testTarget, handleWatchCount)
    driver.advanceTime(getMaxWatchRequestTimeoutWithJitter)
    val response2: ClientResponse =
      ClientResponse.fromProto(TestUtils.awaitResult(fut2, Duration.Inf))
    assert(response2.syncState == SyncAssignmentState.KnownGeneration(generation))

    // Keep the second Subscriber's metrics alive by repeatedly issuing watch requests, but allow
    // the first subscriber to lapse. We need to wait out EXPIRE_AFTER * 2 before the metrics are
    // guaranteed to be updated.
    for (_ <- 0 until 4) {
      val pollFut: Future[ClientResponseP] = driver.handleWatch(
        createClientRequest(generation, data2, "subscriber2", testTarget),
        redirectOpt = None
      )
      handleWatchCount += 1
      driver.waitForSubscriberHandler(testTarget, handleWatchCount)
      driver.advanceTime(SubscriberHandlerMetrics.EXPIRE_AFTER / 2)
      TestUtils.awaitResult(pollFut, Duration.Inf)
    }
    data1 match {
      case ClerkData => expectedNumClerks -= 1
      case _: SliceletData => expectedNumSlicelets -= 1
    }
    AssertionWaiter(
      "First subscriber metrics expired",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation) == expectedNumClerks)
      assert(getNumSlicelets(testTarget, handlerLocation) == expectedNumSlicelets)
    }

    // Now cancel the handler and verify that the number of tracked subscribers drops to 0.
    driver.cancel()
    AssertionWaiter(
      "Metrics should be 0 after cancel",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation) == 0)
      assert(getNumSlicelets(testTarget, handlerLocation) == 0)
    }
  }

  test("Clerk to Slicelet lifetime") {
    // Test plan: Validates watch lifetimes from two Clerks to Slicelets.
    // See `runSubscriberLifetimeTest` for details.
    runSubscriberLifetimeTest(Location.Slicelet, ClerkData, ClerkData)
  }

  test("Clerk to Assigner lifetime") {
    // Test plan: Validates watch lifetimes from two Clerks to Assigner.
    // See `runSubscriberLifetimeTest` for details.
    runSubscriberLifetimeTest(Location.Assigner, ClerkData, ClerkData)
  }

  test("Slicelet to Assigner lifetime") {
    // Test plan: Validates watch lifetimes for two Slicelets to Assigner.
    // See `runSubscriberLifetimeTest` for details.
    runSubscriberLifetimeTest(
      Location.Assigner,
      createSliceletData("pod0"),
      createSliceletData("pod1")
    )
  }

  test("Heterogeneous subscriber to Assigner lifetime") {
    // Test plan: Validates watch lifetimes for a Slicelet and a Clerk to an Assigner.
    // See `runSubscriberLifetimeTest` for details.
    runSubscriberLifetimeTest(Location.Assigner, createSliceletData("pod0"), ClerkData)
  }

  test("Heterogeneous subscriber to Slicelet lifetime") {
    // Test plan: Validates watch lifetimes for a Slicelet and a Clerk to a Slicelet.
    // See `runSubscriberLifetimeTest` for details.
    runSubscriberLifetimeTest(Location.Slicelet, createSliceletData("pod0"), ClerkData)
  }

  test("Slicez data tracking") {
    // Test plan: Verify that active Clerks/Slicelets is tracked in slicez data as expected.
    // This is done by:
    //  1. Sending watches from 3 Clerks and 2 Slicelets with distinct debug names.
    //  2. Verifying that `getSlicezData` returns 3 Clerk entries and 2 Slicelet entries.
    //  3. Refreshing only 2 Clerks and 1 Slicelet with new watch requests.
    //  4. Advancing fake time beyond `SubscriberHandlerMetrics.EXPIRE_AFTER`.
    //  5. Verifying that `getSlicezData` now returns only the refreshed 2 Clerks and 1 Slicelet.
    val testTarget: Target = target
    val driver: SubscriberHandlerHarness = createDriver(Location.Assigner, testTarget)

    // Create watch requests for 3 Clerks and 2 Slicelets with distinct debug names.
    val initialWatchRequests: Seq[ClientRequest] = Seq(
      createClientRequest(Generation.EMPTY, ClerkData, debugName = "clerk1", testTarget),
      createClientRequest(Generation.EMPTY, ClerkData, debugName = "clerk2", testTarget),
      createClientRequest(Generation.EMPTY, ClerkData, debugName = "clerk3", testTarget),
      createClientRequest(
        Generation.EMPTY,
        createSliceletData("slicelet-1"),
        debugName = "slicelet1",
        testTarget
      ),
      createClientRequest(
        Generation.EMPTY,
        createSliceletData("slicelet-2"),
        debugName = "slicelet2",
        testTarget
      )
    )

    // Inject an assignment so the response are sent to all subscribers.
    val assignment: Assignment = createRandomAssignment(
      generation = Generation(Incarnation(1), 42),
      Vector("pod0", "pod1")
    )
    driver.setAssignment(assignment)

    // Send the watch requests to the handler and wait for the responses to complete.
    initialWatchRequests.map { request: ClientRequest =>
      TestUtils.awaitResult(driver.handleWatch(request, redirectOpt = None), Duration.Inf)
    }

    // Verify that the slicez data is updated as expected.
    AssertionWaiter("Initial slicez data", pollInterval = METRICS_ASSERTION_POLL_INTERVAL).await {
      val (initialSlicelets, initialClerks) = driver.getSlicezData()
      assert(initialClerks.map(_.debugName).toSet == Set("clerk1", "clerk2", "clerk3"))
      assert(initialSlicelets.map(_.debugName).toSet == Set("slicelet1", "slicelet2"))
    }

    // Track the number of handle watch calls such that the time advancement happens after all
    // handle watch calls have registered their timeout sleeps if it's the rust driver.
    var handleWatchCount: Int = initialWatchRequests.size
    for (_ <- 0 until 4) {
      // Keep two clerks and one slicelet alive by repeatedly issuing watch requests.
      val refreshedClerkWatch1: Future[ClientResponseP] = driver.handleWatch(
        createClientRequest(Generation.EMPTY, ClerkData, "clerk1", testTarget),
        redirectOpt = None
      )
      val refreshedClerkWatch2: Future[ClientResponseP] = driver.handleWatch(
        createClientRequest(Generation.EMPTY, ClerkData, "clerk2", testTarget),
        redirectOpt = None
      )
      val refreshedSliceletWatch: Future[ClientResponseP] = driver.handleWatch(
        createClientRequest(
          Generation.EMPTY,
          createSliceletData("slicelet-1"),
          "slicelet1",
          testTarget
        ),
        redirectOpt = None
      )
      handleWatchCount += 3
      driver.waitForSubscriberHandler(testTarget, handleWatchCount)
      driver.advanceTime(SubscriberHandlerMetrics.EXPIRE_AFTER / 2)
      TestUtils.awaitResult(refreshedClerkWatch1, Duration.Inf)
      TestUtils.awaitResult(refreshedClerkWatch2, Duration.Inf)
      TestUtils.awaitResult(refreshedSliceletWatch, Duration.Inf)
    }

    // Verify that the slicez data is updated as expected.
    AssertionWaiter("Refreshed slicez data", pollInterval = METRICS_ASSERTION_POLL_INTERVAL).await {
      val (refreshedSlicelets, refreshedClerks) = driver.getSlicezData()
      assert(refreshedClerks.map(_.debugName).toSet == Set("clerk1", "clerk2"))
      assert(refreshedSlicelets.map(_.debugName).toSet == Set("slicelet1"))
    }
  }

  test("Subscriber version metrics") {
    // Test plan: Verify that the subscriber version metrics are updated as expected. Send a clerk
    // watch with the default version, and verify that it is recorded in the metrics. Then change
    // the clerk to report version 0, and verify that the default version metric resets to 0 while
    // the version 0 metric is incremented.
    val testTarget: Target = target
    val handlerLocation: Location = Location.Slicelet
    val driver: SubscriberHandlerHarness = createDriver(handlerLocation, testTarget)

    // Track the number of handleWatch calls for drain synchronization.
    var handleWatchCount: Int = 0

    // Keep the metrics alive by repeatedly issuing watch requests. We need to wait out
    // EXPIRE_AFTER * 2 before the metrics are guaranteed to be updated.
    val request: ClientRequest =
      createClientRequest(Generation.EMPTY, ClerkData, "subscriber1", testTarget)
    for (_ <- 0 until 4) {
      val fut: Future[ClientResponseP] =
        driver.handleWatch(request, redirectOpt = None)
      handleWatchCount += 1
      driver.waitForSubscriberHandler(testTarget, handleWatchCount)
      driver.advanceTime(SubscriberHandlerMetrics.EXPIRE_AFTER / 2)
      TestUtils.awaitResult(fut, Duration.Inf)
    }
    AssertionWaiter(
      "Version metrics updated after LATEST_VERSION watches",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation, Version.LATEST_VERSION) == 1)
    }

    // Update the request to report its version as 0. Ensure `updateMetrics` runs, and verify that
    // the metrics are updated as expected.
    val newRequest: ClientRequest =
      createClientRequest(Generation.EMPTY, ClerkData, "subscriber1", testTarget, version = 0)
    for (_ <- 0 until 4) {
      val fut: Future[ClientResponseP] =
        driver.handleWatch(newRequest, redirectOpt = None)
      handleWatchCount += 1
      driver.waitForSubscriberHandler(testTarget, handleWatchCount)
      driver.advanceTime(SubscriberHandlerMetrics.EXPIRE_AFTER / 2)
      TestUtils.awaitResult(fut, Duration.Inf)
    }
    AssertionWaiter(
      "Version metrics updated after version 0 watches",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(getNumClerks(testTarget, handlerLocation, Version.LATEST_VERSION) == 0)
      assert(getNumClerks(testTarget, handlerLocation, version = 0) == 1)
    }
  }

  test("Empty Redirect") {
    // Test plan: Verify that the server responds to watch requests with empty redirect if the
    // `handleWatch` is called with an empty Redirect, regardless of what request was sent.
    val driver = createDriver(Location.Assigner, target)

    // Set an assignment so there is something to watch.
    val assignment1: Assignment = createRandomAssignment(
      generation = Generation(Incarnation(1), 42),
      Vector("pod0", "pod1")
    )
    driver.setAssignment(assignment1)

    val request = createClientRequest(Generation.EMPTY, ClerkData, "subscriber1")
    val fut: Future[ClientResponseP] = driver.handleWatch(request, redirectOpt = None)

    val response = ClientResponse.fromProto(TestUtils.awaitResult(fut, Duration.Inf))
    assert(response.redirect.addressOpt.isEmpty)
  }

  // Verify that metrics are recorded for both served and not-served requests by parameterizing the
  // test over targets with both outcomes.
  private case class TargetMismatchCase(localTarget: Target, requestTarget: Target)
  private val targetMismatchCases: Seq[TargetMismatchCase] = {
    val uri1: URI = URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01")
    val uri2: URI = URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype1/kjfna2")
    Seq(
      // Not served: same cluster, different names.
      TargetMismatchCase(
        localTarget = Target.createKubernetesTarget(uri1, "a"),
        requestTarget = Target.createKubernetesTarget(uri1, "b")
      ),
      // Served: different clusters, same name.
      TargetMismatchCase(
        localTarget = Target.createKubernetesTarget(uri1, "a"),
        requestTarget = Target.createKubernetesTarget(uri2, "a")
      ),
      // Not served: same app name, different instance IDs.
      TargetMismatchCase(
        localTarget = Target.createAppTarget("app-target", "instance-1"),
        requestTarget = Target.createAppTarget("app-target", "instance-2")
      ),
      // Served: AppTarget handler vs same-name KubernetesTarget request.
      TargetMismatchCase(
        localTarget = Target.createAppTarget("a", "instance-1"),
        requestTarget = Target.createKubernetesTarget(uri1, "a")
      ),
      // Not served: KubernetesTarget handler vs same-name AppTarget request.
      TargetMismatchCase(
        localTarget = Target.createKubernetesTarget(uri1, "a"),
        requestTarget = Target.createAppTarget("a", "instance-1")
      )
    )
  }

  gridTest("Target mismatch metrics")(targetMismatchCases) { testCase: TargetMismatchCase =>
    // Test plan: Verify that requests for a target which does not match that of the handler are
    // recorded in the metrics.
    val driver = createDriver(Location.Slicelet, testCase.localTarget)

    val handlerLocation: Location = Location.Slicelet
    val assignment1 = createRandomAssignment(9, Vector("pod0", "pod1"))
    driver.setAssignment(assignment1)

    // Setup: create a metric change tracker for the number of requests for the matched target.
    val numRequestsTrackerForMatchedTarget = MetricUtils.ChangeTracker(
      () =>
        getNumWatchRequests(
          handlerTarget = testCase.localTarget,
          requestTarget = testCase.localTarget,
          metricsKey = MetricsKey(isClerk = true, LATEST_VERSION),
          handlerLocation = handlerLocation,
          alternativeTargetOpt = None,
          senderClusterUri = "unknown"
        )
    )

    // Setup: create a metric change tracker for the number of requests for the mismatched target.
    val numRequestsTrackerForMismatchedTarget = MetricUtils.ChangeTracker(
      () =>
        getNumWatchRequests(
          handlerTarget = testCase.localTarget,
          requestTarget = testCase.requestTarget,
          metricsKey = MetricsKey(isClerk = true, LATEST_VERSION),
          handlerLocation = handlerLocation,
          alternativeTargetOpt = None,
          senderClusterUri = "unknown"
        )
    )

    // Setup: create a metric change tracker for the number of Clerk subscribers for both the
    // handler and mismatched requester targets.
    val numClerksForHandlerTarget = MetricUtils.ChangeTracker(
      () => getNumClerks(testCase.localTarget, handlerLocation, LATEST_VERSION)
    )

    val numClerksForRequesterTarget = MetricUtils.ChangeTracker(
      () => getNumClerks(testCase.requestTarget, handlerLocation, LATEST_VERSION)
    )

    // Verify: The number of mismatched target requests should be 0.
    assert(numRequestsTrackerForMatchedTarget.totalChange() == 0)
    assert(numRequestsTrackerForMismatchedTarget.totalChange() == 0)

    // Setup: Create a client request with a different target.
    val request = createClientRequest(Generation.EMPTY, ClerkData, "subscriber1")
      .copy(target = testCase.requestTarget)

    // Send the request to the handler.
    val response: Future[ClientResponseP] =
      driver.handleWatch(request, redirectOpt = None)
    Await.ready(response, Duration.Inf)

    val shouldServe: Boolean =
      TargetHelper.shouldServeRequestTarget(testCase.localTarget, testCase.requestTarget)
    assert(response.value.get.isSuccess == shouldServe)
    AssertionWaiter("Mismatches incremented", pollInterval = METRICS_ASSERTION_POLL_INTERVAL)
      .await {
        assert(numRequestsTrackerForMismatchedTarget.totalChange() == 1)
      }

    // Verify: The number of clerks should be updated for the request target and not the local
    // target.
    AssertionWaiter("Subscriber tracked", pollInterval = METRICS_ASSERTION_POLL_INTERVAL).await {
      assert(numClerksForHandlerTarget.totalChange() == 0)
      assert(numClerksForRequesterTarget.totalChange() == 1)
    }

    // Send a client request with the correct target.
    val request2 = createClientRequest(Generation.EMPTY, ClerkData, "subscriber2")
      .copy(target = testCase.localTarget)

    val response2: Future[ClientResponseP] =
      driver.handleWatch(request2, redirectOpt = None)
    Await.ready(response2, Duration.Inf)

    // Verify: metrics are correctly updated.
    AssertionWaiter("metrics updated", pollInterval = METRICS_ASSERTION_POLL_INTERVAL).await {
      assert(numRequestsTrackerForMatchedTarget.totalChange() == 1)
      assert(numRequestsTrackerForMismatchedTarget.totalChange() == 1)

      assert(numClerksForHandlerTarget.totalChange() == 1)
      assert(numClerksForRequesterTarget.totalChange() == 1)
    }
  }

  test("alternativeTarget and sender cluster URI are recorded on the watch request metric") {
    // Test plan: Verify that a request's alternativeTarget and sender cluster URI are recorded on
    // the watch request metric, and that a request carrying neither is recorded under the
    // unpopulated label values. Verify this by sending one watch request of each kind and
    // confirming each label set's counter increments exactly once.

    // Setup: a handler with an assignment, and change trackers for the populated and unpopulated
    // label sets of the watch request counter.
    val handlerLocation: Location = Location.Slicelet
    val driver: SubscriberHandlerHarness = createDriver(handlerLocation, target)
    driver.setAssignment(createRandomAssignment(9, Vector("pod0")))

    val alternativeTarget: AppTarget = Target.createAppTarget("alt-app", "alt-instance") match {
      case appTarget: AppTarget => appTarget
      case other: Target => fail(s"Expected an AppTarget, got: $other")
    }
    val senderClusterUri: KubernetesClusterUri =
      KubernetesClusterUri
        .fromUri("kubernetes-cluster:prod/cloud1/public/region1/clustertype2/01")
        .getOrElse(fail("Invalid test sender cluster URI"))
    val metricsKey = MetricsKey(isClerk = true, LATEST_VERSION)

    val numRequestsWithPopulatedLabels = MetricUtils.ChangeTracker(
      () =>
        getNumWatchRequests(
          handlerTarget = target,
          requestTarget = target,
          metricsKey = metricsKey,
          handlerLocation = handlerLocation,
          alternativeTargetOpt = Some(alternativeTarget),
          senderClusterUri = senderClusterUri.uri
        )
    )
    val numRequestsWithUnpopulatedLabels = MetricUtils.ChangeTracker(
      () =>
        getNumWatchRequests(
          handlerTarget = target,
          requestTarget = target,
          metricsKey = metricsKey,
          handlerLocation = handlerLocation,
          alternativeTargetOpt = None,
          senderClusterUri = "unknown"
        )
    )

    // Verify: sending a request of each kind moves only its own label set's counter, by one.
    val requestWithBothFields: ClientRequest = createClientRequest(
      Generation.EMPTY,
      ClerkData,
      "subscriber-with-both-fields",
      alternativeTargetOpt = Some(alternativeTarget),
      clusterUriOpt = Some(senderClusterUri)
    )
    Await.ready(driver.handleWatch(requestWithBothFields, redirectOpt = None), Duration.Inf)
    AssertionWaiter(
      "populated alternativeTarget and senderClusterUri labels recorded",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(numRequestsWithPopulatedLabels.totalChange() == 1)
      assert(numRequestsWithUnpopulatedLabels.totalChange() == 0)
    }

    val requestWithNeitherField: ClientRequest =
      createClientRequest(Generation.EMPTY, ClerkData, "subscriber-with-neither-field")
    Await.ready(driver.handleWatch(requestWithNeitherField, redirectOpt = None), Duration.Inf)
    AssertionWaiter(
      "unpopulated alternativeTarget and senderClusterUri labels recorded",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(numRequestsWithUnpopulatedLabels.totalChange() == 1)
      assert(numRequestsWithPopulatedLabels.totalChange() == 1)
    }
  }

  test("Request that should not be served gets error") {
    // Test plan: verify that a request whose target should not be served by the handler's target
    // results in an error.
    val driver = createDriver(Location.Slicelet, target)
    val otherTarget = Target("other-name")
    val request = createClientRequest(Generation.EMPTY, ClerkData, "subscriber1")
      .copy(target = otherTarget)

    val response: Future[ClientResponseP] =
      driver.handleWatch(request, redirectOpt = None)

    Await.ready(response, Duration.Inf)

    assert(response.value.get.isFailure)
    val status: Status = StatusUtils.convertExceptionToStatus(response.value.get.failed.get)
    assert(status.getCode == Status.NOT_FOUND.getCode)
  }

  test("handleWatch never returns a stale assignment") {
    // Test plan: Verify that a stale full assignment is ignored if its generation is older than the
    // cached assignment in the subscriber handler. This is tested by first performing a handleWatch
    // call with an assignment to set the cache in subscriber handler, and then performing another
    // handleWatch with a stale assignment (older generation), and ensuring the response does not
    // return the stale assignment. Then, create a new assignment with a higher generation, perform
    // a handleWatch, and ensure the new assignment is returned.
    val driver = createDriver(Location.Slicelet, target)

    // Create an assignment with generation 42.
    val initialGeneration: Generation = Generation(Incarnation(1), 42)
    val initialAssignment: Assignment =
      createRandomAssignment(initialGeneration, Vector("pod0", "pod1"))
    driver.setAssignment(initialAssignment)

    // Call handleWatch so that `initialAssignment` is cached in the subscriber handler.
    val fut1: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(Generation.EMPTY, ClerkData, "subscriber1"),
      redirectOpt = None
    )
    // Verify that the response contains `initialAssignment`.
    val clientResponse1 = ClientResponse.fromProto(TestUtils.awaitResult(fut1, Duration.Inf))
    clientResponse1.syncState match {
      case SyncAssignmentState.KnownAssignment(diffAssignment: DiffAssignment) =>
        assertResult(initialAssignment.toDiff(Generation.EMPTY))(diffAssignment)
      case SyncAssignmentState.KnownGeneration(_: Generation) =>
        fail("Expected KnownAssignment")
    }

    // Create a stale assignment at generation 40, update the cell, and call handleWatch.
    val staleAssignment: Assignment =
      createRandomAssignment(Generation(Incarnation(1), 40), Vector("pod0"))
    driver.setAssignment(staleAssignment)
    val fut2: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(Generation(Incarnation(1), 39), ClerkData, "subscriber2"),
      redirectOpt = None
    )

    // Verify that the stale assignment is ignored, and that the response contains generation from
    // the cached assignment.
    val clientResponse2 = ClientResponse.fromProto(TestUtils.awaitResult(fut2, Duration.Inf))
    assertResult(clientResponse2.syncState.getKnownGeneration)(initialGeneration)

    // Create a new assignment at generation 45, update the cell, and call handleWatch.
    val newAssignment: Assignment =
      createRandomAssignment(Generation(Incarnation(1), 45), Vector("pod0"))
    driver.setAssignment(newAssignment)
    val fut3: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(Generation(Incarnation(1), 41), ClerkData, "subscriber3"),
      redirectOpt = None
    )
    // Verify that the new assignment is returned in the response.
    val clientResponse3 = ClientResponse.fromProto(TestUtils.awaitResult(fut3, Duration.Inf))
    clientResponse3.syncState match {
      case SyncAssignmentState.KnownAssignment(diffAssignment: DiffAssignment) =>
        assertResult(newAssignment.toDiff(Generation.EMPTY))(diffAssignment)
      case SyncAssignmentState.KnownGeneration(_: Generation) =>
        fail("Expected KnownAssignment")
    }
  }

  test("Server returns correct proto variant based on supportsSerializedAssignment") {
    // Test plan: Verify that when supportsSerializedAssignment=true, the server returns a
    // KnownSerializedAssignment proto, and when false, a KnownAssignment proto. Both responses
    // should decode to the same DiffAssignment. Check the counts and sizes after each reply.
    val driver = createDriver(Location.Slicelet, target)
    val labels: Vector[(String, String)] = handlerMetricLabels(target, Location.Slicelet)

    def checkResponseMetrics(responses: ClientResponseP*): Unit = {
      assert(
        readPrometheusMetric("dicer_client_response_size_bytes_histogram_count", labels) ==
        responses.size
      )
      assert(
        readPrometheusMetric("dicer_client_response_size_bytes_histogram_sum", labels) ==
        responses.map(_.serializedSize.toDouble).sum
      )
      assert(
        getWatchResponseTypeCounts(Location.Slicelet) == Map(
          "Assignment" -> responses.size.toDouble,
          "ReportServerGeneration" -> 0.0,
          "EchoClientGeneration" -> 0.0
        )
      )
    }

    val assignment: Assignment = createRandomAssignment(
      generation = Generation(Incarnation(1), 100),
      Vector("pod0")
    )
    driver.setAssignment(assignment)

    // 1. Send a watch with supportsSerializedAssignment = true.
    val serializedRequest =
      createClientRequest(Generation.EMPTY, ClerkData, "subscriber-serialized")
    assert(serializedRequest.supportsSerializedAssignment)
    val serializedResponseP: ClientResponseP =
      TestUtils.awaitResult(driver.handleWatch(serializedRequest, redirectOpt = None), Duration.Inf)

    // Verify that the raw proto contains KnownSerializedAssignment.
    serializedResponseP.getSyncAssignmentState.state match {
      case SyncAssignmentStateP.State.KnownSerializedAssignment(_: ByteString) => // Expected.
      case other => fail(s"Expected KnownSerializedAssignment, got $other")
    }
    checkResponseMetrics(serializedResponseP)

    // 2. Send a watch with supportsSerializedAssignment = false.
    val structuredRequest = ClientRequest(
      target,
      SyncAssignmentState.KnownGeneration(Generation.EMPTY),
      "subscriber-structured",
      TIMEOUT,
      ClerkData,
      supportsSerializedAssignment = false,
      alternativeTargetOpt = None,
      clusterUriOpt = None,
      regionUriOpt = None
    )
    assert(!structuredRequest.supportsSerializedAssignment)
    val structuredResponseP: ClientResponseP =
      TestUtils.awaitResult(driver.handleWatch(structuredRequest, redirectOpt = None), Duration.Inf)

    // Verify that the raw proto contains KnownAssignment.
    structuredResponseP.getSyncAssignmentState.state match {
      case SyncAssignmentStateP.State.KnownAssignment(_: DiffAssignmentP) => // Expected.
      case other => fail(s"Expected KnownAssignment, got $other")
    }
    checkResponseMetrics(serializedResponseP, structuredResponseP)

    // 3. Both responses should decode to the same DiffAssignment.
    val serializedResponse = ClientResponse.fromProto(serializedResponseP)
    val structuredResponse = ClientResponse.fromProto(structuredResponseP)
    assert(
      serializedResponse.syncState ==
      SyncAssignmentState.KnownAssignment(assignment.toDiff(Generation.EMPTY))
    )
    assert(
      serializedResponse.syncState == structuredResponse.syncState,
      "Serialized and structured responses should produce the same SyncAssignmentState"
    )
  }

  test("Response and Assignment size metrics") {
    // Test plan: Verify that SubscriberHandler emits all three response size metrics:
    // 1. `dicer_client_response_size_bytes` - full `ClientResponseP` size.
    // 2. `dicer_serialized_assignment_size_bytes` - serialized assignment state size.
    // 3. `dicer_last_serialized_assignment_size_bytes` - the size of the last serialized
    //    assignment state.
    // We test with two requests for assignments of different sizes: one with no known generation,
    // one with a known generation.
    val location = Location.Assigner
    val driver: SubscriberHandlerHarness = createDriver(location, target)
    val labels: Vector[(String, String)] = handlerMetricLabels(target, location)

    // Track the known generation.
    var knownGeneration: Generation = Generation.EMPTY

    for (testCase <- Seq((42L, 100), (43L, 2))) {
      val (genNumber, numSlices): (Long, Int) = testCase
      // Set an assignment with the current generation.
      val assignment: Assignment = createRandomAssignment(
        generation = Generation(Incarnation(1), genNumber),
        Vector("pod0", "pod1"),
        numSlices = numSlices
      )
      driver.setAssignment(assignment)

      // Create fresh trackers to measure the delta from this request.
      val assignmentSumTracker = MetricUtils.ChangeTracker(
        () => readPrometheusMetric("dicer_serialized_assignment_size_bytes_histogram_sum", labels)
      )
      val responseSumTracker = MetricUtils.ChangeTracker(
        () => readPrometheusMetric("dicer_client_response_size_bytes_histogram_sum", labels)
      )

      // Send a request with the current known generation.
      val request: ClientRequest =
        createClientRequest(knownGeneration, ClerkData, s"subscriber$genNumber")
      val responseP: ClientResponseP =
        TestUtils.awaitResult(driver.handleWatch(request, redirectOpt = None), Duration.Inf)

      // Sanity check: verify we got an assignment response (not a timeout).
      val response = ClientResponse.fromProto(responseP)
      assert(
        response.syncState.isInstanceOf[SyncAssignmentState.KnownAssignment],
        s"genNumber=$genNumber: expected KnownAssignment response"
      )

      // Verify that each metric recorded exactly this response's size.
      val expectedAssignmentSize: Double = responseP.syncAssignmentState.get.serializedSize.toDouble
      val expectedResponseSize: Double = responseP.serializedSize.toDouble
      assertResult(expectedAssignmentSize) {
        readPrometheusMetric("dicer_last_serialized_assignment_size_bytes", labels)
      }
      assert(
        assignmentSumTracker.totalChange() == expectedAssignmentSize,
        s"genNumber=$genNumber: expected assignment size $expectedAssignmentSize bytes, " +
        s"but was ${assignmentSumTracker.totalChange()} bytes"
      )
      assert(
        responseSumTracker.totalChange() == expectedResponseSize,
        s"genNumber=$genNumber: expected response size $expectedResponseSize bytes, " +
        s"but was ${responseSumTracker.totalChange()} bytes"
      )

      // Update the known generation for the next request.
      knownGeneration = assignment.generation
    }
  }

  test("Assignment size metrics are preserved across generation-only replies") {
    // Test plan: Serve a full assignment followed by a generation-only reply. Check that the
    // size histogram records both replies. Check the response counts and assignment sizes.
    val location = Location.Assigner
    val driver: SubscriberHandlerHarness = createDriver(location, target)
    val labels: Vector[(String, String)] = handlerMetricLabels(target, location)
    val assignment: Assignment = createRandomAssignment(
      generation = Generation(Incarnation(1), 42),
      Vector("pod0", "pod1")
    )
    driver.setAssignment(assignment)
    val fullResponseP: ClientResponseP = TestUtils.awaitResult(
      driver.handleWatch(createClientRequest(Generation.EMPTY, ClerkData, "subscriber"), None),
      Duration.Inf
    )
    val expectedAssignmentSize: Double =
      fullResponseP.syncAssignmentState.get.serializedSize.toDouble
    val assignmentSumTracker = MetricUtils.ChangeTracker(
      () => readPrometheusMetric("dicer_serialized_assignment_size_bytes_histogram_sum", labels)
    )
    val responseSumTracker = MetricUtils.ChangeTracker(
      () => readPrometheusMetric("dicer_client_response_size_bytes_histogram_sum", labels)
    )

    val fut: Future[ClientResponseP] = driver.handleWatch(
      createClientRequest(assignment.generation, ClerkData, "subscriber"),
      redirectOpt = None
    )
    driver.waitForSubscriberHandler(target, expectedWatchCount = 2)
    driver.advanceTime(getMaxWatchRequestTimeoutWithJitter)
    val responseP: ClientResponseP = TestUtils.awaitResult(fut, Duration.Inf)
    assert(
      ClientResponse.fromProto(responseP).syncState ==
      SyncAssignmentState.KnownGeneration(assignment.generation)
    )

    // The response size metric confirms the reply was recorded before checking that the
    // assignment size metric was not.
    AssertionWaiter("Response size recorded", pollInterval = METRICS_ASSERTION_POLL_INTERVAL)
      .await {
        assert(responseSumTracker.totalChange() == responseP.serializedSize.toDouble)
      }
    assert(assignmentSumTracker.totalChange() == 0.0)
    assert(readPrometheusMetric("dicer_client_response_size_bytes_histogram_count", labels) == 2)
    assert(
      getWatchResponseTypeCounts(location) == Map(
        "Assignment" -> 1.0,
        "ReportServerGeneration" -> 1.0,
        "EchoClientGeneration" -> 0.0
      )
    )
    assertResult(expectedAssignmentSize) {
      readPrometheusMetric("dicer_last_serialized_assignment_size_bytes", labels)
    }
  }

  test("Alerts when watch response is near or exceeding the content length limit") {
    // Test plan: Verify that SubscriberHandler fires the
    // SUBSCRIBER_HANDLER_WATCH_RESPONSE_NEAR_OR_EXCEEDING_LIMIT alert (observed via the
    // `caching_errors` counter) only when a distributed watch response reaches 80% of the 4 MiB
    // content length limit. First serve a small assignment and confirm the alert does not fire,
    // then serve a large assignment (~90k slices, comfortably above the threshold).
    val location = Location.Assigner
    val driver: SubscriberHandlerHarness = createDriver(location, target)

    // The alert threshold: 80% of the max watch message content length. Matches
    // WATCH_RESPONSE_SIZE_ALERT_THRESHOLD_BYTES in SubscriberHandler.
    val thresholdBytes: Int = WatchServerHelper.MAX_WATCH_MESSAGE_CONTENT_LENGTH_BYTES * 4 / 5

    // A small response must not fire the alert.
    driver.setAssignment(
      createRandomAssignment(Generation(Incarnation(1), 1L), Vector("pod0", "pod1"), numSlices = 10)
    )
    val smallResponseP: ClientResponseP = TestUtils.awaitResult(
      driver.handleWatch(
        createClientRequest(Generation.EMPTY, ClerkData, "small"),
        redirectOpt = None
      ),
      Duration.Inf
    )
    assert(
      smallResponseP.serializedSize < thresholdBytes,
      s"expected the small response to be below the threshold, but was " +
      s"${smallResponseP.serializedSize} bytes"
    )
    AssertionWaiter(
      "Alert does not fire for a small response",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(
        getWatchResponseNearLimitAlertCount() == 0.0,
        s"expected no near-limit alert, but count was ${getWatchResponseNearLimitAlertCount()}"
      )
    }

    // A large response (~90k slices ~= 3.6 MiB, above the 80%-of-4-MiB threshold) must fire the
    // alert.
    driver.setAssignment(
      createRandomAssignment(
        Generation(Incarnation(1), 2L),
        Vector("pod0", "pod1"),
        numSlices = 90000
      )
    )
    val largeResponseP: ClientResponseP = TestUtils.awaitResult(
      driver.handleWatch(
        createClientRequest(Generation.EMPTY, ClerkData, "large"),
        redirectOpt = None
      ),
      Duration.Inf
    )
    assert(
      largeResponseP.serializedSize >= thresholdBytes,
      s"expected the large response to be at or above the threshold, but was " +
      s"${largeResponseP.serializedSize} bytes"
    )
    AssertionWaiter(
      "Alert fires for a response near or exceeding the limit",
      pollInterval = METRICS_ASSERTION_POLL_INTERVAL
    ).await {
      assert(
        getWatchResponseNearLimitAlertCount() >= 1.0,
        s"expected the near-limit alert to fire, but count was " +
        s"${getWatchResponseNearLimitAlertCount()}"
      )
    }
  }

  test("Load shedding when processing assignments after timeout") {
    // Test plan: Verify that when an assignment becomes available after the request timeout
    // has elapsed, the handler performs load shedding by returning just the known generation
    // instead of the full assignment. Also verify that the load shedding metric is incremented.
    val driver = createDriver(Location.Assigner, target)
    val loadShedTracker = MetricUtils.ChangeTracker { () =>
      getNumWatchRequestsLoadShed(target)
    }

    // Start the cell with a random assignment. This better matches what we expect in production.
    val assignment1 = createRandomAssignment(9, Vector("pod0", "pod1"))
    driver.setAssignment(assignment1)

    // Block the SEC so the handlers can't run.
    driver.blockSequentialExecutor()

    val request = createClientRequest(Generation.EMPTY, ClerkData, "subscriber1")
    val fut: Future[ClientResponseP] = driver.handleWatch(request, redirectOpt = None)

    // Sleep briefly, because the actual implementation may be running in a separate process, and
    // we need sometime for the metric to be updated. The sleep also allows the handler to capture
    // its start time, which is needed before advancing the fake clock. We could add an explicit
    // event to the handler to signal when it has captured its start time, but the benefits are
    // marginal, so we use a sleep instead.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    // Load shedding metric should not be incremented yet, and the future should not be completed.
    assert(loadShedTracker.totalChange() == 0)
    assertResult(false)(fut.isCompleted)

    // Advance time past the request timeout to simulate delayed processing.
    driver.advanceTime(request.timeout + 1.milliseconds)

    // Now update the cell with a new assignment.
    val assignment2 = createRandomAssignment(42, Vector("pod0", "pod1"))
    driver.setAssignment(assignment2)

    // Unblock the executor. Verify that the response contains only the known generation (due to
    // load shedding) and not the full assignment. Also verify that the load shedding metric was
    // incremented.
    driver.unblockSequentialExecutor()
    val response = ClientResponse.fromProto(TestUtils.awaitResult(fut, Duration.Inf))
    response.syncState match {
      case SyncAssignmentState.KnownGeneration(generation) =>
        assert(
          generation == assignment2.generation,
          s"Expected generation ${assignment2.generation}, got $generation"
        )
      case SyncAssignmentState.KnownAssignment(_) =>
        fail("Expected load shedding to occur, but got full assignment instead")
    }

    AssertionWaiter("Load shedding", pollInterval = METRICS_ASSERTION_POLL_INTERVAL).await {
      assert(loadShedTracker.totalChange() == 1)
    }
  }

  test("Processing timeout accounts for sequential executor delay") {
    // Test plan: Verify that the processing timeout calculation correctly accounts for the
    // sequential executor scheduling delay between when the handler is actually called, and when
    // it runs on the sequential executor.
    val driver = createDriver(Location.Slicelet, target)

    // Start the cell with an assignment. The request uses this generation as its known generation.
    val generation: Generation = 42
    val assignment = createRandomAssignment(generation, Vector("pod0", "pod1"))
    driver.setAssignment(assignment)

    // Block the sequential executor so the handlers can't run.
    driver.blockSequentialExecutor()

    // Call handle watch with the latest assignment's generation as known generation.
    val request = createClientRequest(generation, ClerkData, "subscriber1")
    val fut: Future[ClientResponseP] = driver.handleWatch(request, redirectOpt = None)

    // Sleep briefly, because the actual implementation may be running in a separate process, and
    // we need sometime for the metric to be updated. The sleep also allows the handler to capture
    // its start time, which is needed before advancing the fake clock. We could add an explicit
    // event to the handler to signal when it has captured its start time, but the benefits are
    // marginal, so we use a sleep instead.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    // Verify that the future should not be completed.
    assertResult(false)(fut.isCompleted)

    val lowerBound: FiniteDuration = getMinWatchRequestTimeoutWithJitter
    val upperBound: FiniteDuration = getMaxWatchRequestTimeoutWithJitter

    // With jitter, watch request cancellation is expected to occur within [52.5, 57.5] seconds
    // after the request was received, including any time spent queued. This is the correct
    // cancellation window.
    //
    // If queue delay were ignored, cancellation would be expected to occur within
    // [queueDelay + 52.5s, queueDelay + 57.5s]. This is the incorrect cancellation window.
    //
    // To deterministically verify that the timeout accounts for queue delay, choose a delay that
    // keeps these windows from overlapping. At the upper bound of the correct cancellation window,
    // a correct implementation must have timed out the watch request, while an implementation that
    // ignores queue delay must still have the request pending.
    val queueDelay: FiniteDuration = upperBound - lowerBound + 1.second
    // Ensure the request hasn't expired before we unblock the SEC.
    assert(queueDelay < lowerBound)

    // Simulate queue delay by advancing time before the sequential executor can run.
    driver.advanceTime(queueDelay)
    // Unblock the sequential executor and verify the future is not completed.
    driver.unblockSequentialExecutor()

    // Wait until the handler's processing timeout sleep is registered with the fake clock.
    driver.waitForSubscriberHandler(target, expectedWatchCount = 1)

    // Sleep briefly, because the actual implementation may be running in a separate process, and
    // we need sometime for the handler to process the request and update the future.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    assertResult(false)(fut.isCompleted)

    // Advance to just before the earliest cancellation timeout. The future should remain
    // uncompleted.
    val beforeLowerBound: FiniteDuration = lowerBound - 1.millisecond
    driver.advanceTime(beforeLowerBound - queueDelay)
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    assertResult(false)(fut.isCompleted)

    // Now advance to the latest cancellation timeout (assuming queue delay is taken into account).
    // The future should now complete. If queue delay were ignored, the future would remain pending
    // because even the earliest possible cancellation timeout that excludes queue delay would be
    // later.
    driver.advanceTime(upperBound - beforeLowerBound)
    val response = ClientResponse.fromProto(TestUtils.awaitResult(fut, Duration.Inf))
    // The request hit the processing timeout and should return just the known generation.
    assert(response.syncState == SyncAssignmentState.KnownGeneration(generation))
  }

  gridTest(
    "Assigner's server side watch processing timeouts stay within the configured jitter bounds"
  )(
    Seq[(FiniteDuration, FiniteDuration, FiniteDuration)](
      (1.second, 0.4.seconds, 0.6.seconds),
      (2.seconds, 0.8.seconds, 1.2.seconds),
      (3.seconds, 1.2.seconds, 1.8.seconds),
      (4.seconds, 1.6.seconds, 2.4.seconds),
      (5.seconds, 2.seconds, 3.seconds),
      (5.01.seconds, 2.004.seconds, 3.006.seconds),
      (6.seconds, 2.4.seconds, 3.6.seconds),
      (7.seconds, 2.8.seconds, 4.2.seconds),
      (8.seconds, 3.2.seconds, 4.8.seconds),
      (9.seconds, 3.6.seconds, 5.4.seconds),
      (10.seconds, 4.seconds, 6.seconds),
      (10.01.seconds, 4.008.seconds, 6.012.seconds),
      (17.5.seconds, 10.seconds, 15.seconds),
      (20.seconds, 12.5.seconds, 17.5.seconds),
      (35.seconds, 27.5.seconds, 32.5.seconds),
      (60.seconds, 52.5.seconds, 57.5.seconds)
    )
  ) { testCase: (FiniteDuration, FiniteDuration, FiniteDuration) =>
    // Test plan: Start five watch requests together at the exact same time and verify that the
    // random jitter applied when the Assigner determines each watch request's cancellation time
    // stays within the configured jitter bounds. Do this by verifying none of the watch requests
    // complete before the lower jitter bound and all complete by the upper jitter bound
    // (i.e. [processingTimeoutWithoutJitter - jitter, processingTimeoutWithoutJitter + jitter]).

    val (
      clientWatchRpcTimeout,
      expectedServerSideWatchProcessingTimeoutLowerBound,
      expectedServerSideWatchProcessingTimeoutUpperBound
    ): (FiniteDuration, FiniteDuration, FiniteDuration) = testCase

    val driver: SubscriberHandlerHarness = createDriver(Location.Assigner, target)
    val responses: Seq[Future[ClientResponseP]] = (0 until 5).map { index: Int =>
      val request: ClientRequest =
        createClientRequest(
          Generation.EMPTY,
          createSliceletData(s"pod$index"),
          s"pod$index"
        ).copy(timeout = clientWatchRpcTimeout)
      driver.handleWatch(request, redirectOpt = None)
    }
    // Ensure all requests have reached the handler before advancing the subprocess clock.
    driver.waitForSubscriberHandler(target, expectedWatchCount = responses.size)

    // Advance to just before the earliest allowed timeout.
    val beforeLowerBound
        : FiniteDuration = expectedServerSideWatchProcessingTimeoutLowerBound - 1.millisecond
    driver.advanceTime(beforeLowerBound)

    // Sleep briefly to allow any asynchronous callbacks needed for the handler to process
    // the request and update the future to run.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    assert(responses.forall(response => !response.isCompleted))

    // Advance to the latest allowed timeout and wait for the response callbacks to finish.
    driver.advanceTime(expectedServerSideWatchProcessingTimeoutUpperBound - beforeLowerBound)
    for (responseFuture <- responses) {
      val response: ClientResponseP = TestUtils.awaitResult(responseFuture, Duration.Inf)
      val clientResponse: ClientResponse = ClientResponse.fromProto(response)
      assert(clientResponse.syncState == SyncAssignmentState.KnownGeneration(Generation.EMPTY))
    }
  }
}
