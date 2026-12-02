package com.databricks.dicer.common

import com.databricks.dicer.common.testing.{SubscriberHandlerHarness, SubscriberHandlerSuiteBase}

import java.net.URI
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy

import scala.concurrent.{Future, Promise}
import scala.concurrent.duration._
import scala.util.Random

import com.databricks.api.proto.dicer.common.ClientResponseP
import com.databricks.caching.util.{
  AssertionWaiter,
  FakeSequentialExecutionContext,
  Lock,
  MetricUtils,
  TestUtils
}
import com.databricks.caching.util.TestUtils.assertThrow
import com.databricks.dicer.common.Assignment.AssignmentValueCell
import com.databricks.dicer.common.SubscriberHandler.Location
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  createAssignment,
  createLooseGeneration,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.Target
import com.databricks.rpc.RPCContext
import com.databricks.rpc.testing.JettyTestRPCContext
import io.prometheus.client.CollectorRegistry

/**
 * Tests for the Scala implementation of SubscriberHandler, including both shared tests
 * (from [[SubscriberHandlerSuiteBase]]) and Scala-specific tests.
 */
class ScalaSubscriberHandlerSuite extends SubscriberHandlerSuiteBase {

  /** Scala-specific driver that wraps a FakeSequentialExecutionContext and SubscriberHandler. */
  private class ScalaDriver(
      sec: FakeSequentialExecutionContext,
      handler: SubscriberHandler,
      cell: AssignmentValueCell)
      extends SubscriberHandlerHarness {

    /** Guards [[unblockPromise]] against concurrent block/unblock calls from test threads. */
    private val lock = new ReentrantLock()

    /** Holds the promise used to block the handler's SEC. */
    @GuardedBy("lock")
    private var unblockPromise: Option[Promise[Unit]] = None

    override def setAssignment(assignment: Assignment): Unit = {
      cell.setValue(assignment)
    }

    override def handleWatch(
        request: ClientRequest,
        redirectOpt: Option[Redirect]): Future[ClientResponseP] = {
      val redirect = redirectOpt.getOrElse(Redirect.EMPTY)
      handler.handleWatch(createRPCContext(), request, cell, redirect)
    }

    override def getSlicezData()
        : (Seq[SliceletSubscriberSlicezData], Seq[ClerkSubscriberSlicezData]) = {
      TestUtils.awaitResult(handler.getSlicezData, Duration.Inf)
    }

    override def advanceTime(duration: FiniteDuration): Unit = {
      sec.getClock.advanceBy(duration)
    }

    override def waitForSubscriberHandler(target: Target, expectedWatchCount: Int): Unit = {
      // In Scala, draining the SEC is sufficient because `handleWatch` schedules its timeout
      // synchronously within the SEC call.
      drainSec()
    }

    override def blockSequentialExecutor(): Unit = Lock.withLock(lock) {
      val promise = Promise[Unit]()
      require(unblockPromise.isEmpty, "Executor is already blocked")
      unblockPromise = Some(promise)
      sec.call {
        TestUtils.awaitResult(promise.future, Duration.Inf)
      }
    }

    override def unblockSequentialExecutor(): Unit = Lock.withLock(lock) {
      val promise: Promise[Unit] =
        unblockPromise.getOrElse(throw new IllegalStateException("Executor is not blocked"))
      unblockPromise = None
      promise.success(())
    }

    override def cancel(): Unit = {
      handler.cancel()
    }

    /** Blocks until all pending commands on [[sec]] have drained. */
    private def drainSec(): Unit = TestUtils.awaitResult(sec.call {}, Duration.Inf)
  }

  override protected def createDriver(
      handlerLocation: Location,
      handlerTarget: Target): SubscriberHandlerHarness = {
    val sec = FakeSequentialExecutionContext.create(getSafeName)
    val cell = new AssignmentValueCell
    val random: Random = TestUtils.newRandomWithLoggedSeed()
    val handler = SubscriberHandler.forTestStatic.create(
      sec,
      handlerTarget,
      getSuggestedClerkRpcTimeoutFn = () => TIMEOUT,
      suggestedSliceletRpcTimeout = TIMEOUT,
      handlerLocation,
      assignmentRequestsPerSecond = Long.MaxValue,
      random = random
    )
    new ScalaDriver(sec, handler, cell)
  }

  override protected def readPrometheusMetric(
      metricName: String,
      labels: Vector[(String, String)]): Double = {
    // Shared tests read totals across response types when that label is not specified.
    MetricUtils.getMetricValuesSum(CollectorRegistry.defaultRegistry, metricName, labels.toMap)
  }

  /**
   * State for an individual test case.
   *
   * @param sec Fake executor that can be used to manually advance time.
   * @param cell Read-write cell consumed by the handler under test.
   * @param handler The handler under test.
   */
  private case class TestState(
      sec: FakeSequentialExecutionContext,
      cell: AssignmentValueCell,
      handler: SubscriberHandler) {

    /** Blocks until all pending commands on [[sec]] have drained. */
    def drainSec(): Unit = TestUtils.awaitResult(sec.call {}, Duration.Inf)

  }
  private object TestState {

    /**
     * @param handlerTarget the [[Target]] for the handler, defaulted to [[target]].
     * @param handlerLocation the location of the handler, defaulted to Assigner. Tests that
     *                        care about the handler location should explicitly set this.
     * @param assignmentRequestsPerSecond requests for client assignments per second.
     *                                   Use Long.MaxValue for no practical limit.
     * @param random the random number generator for processing timeout jitter.
     */
    @throws[IllegalArgumentException]("if assignmentRequestsPerSecond is not positive")
    def apply(
        handlerTarget: Target = target,
        handlerLocation: Location = Location.Assigner,
        assignmentRequestsPerSecond: Long = Long.MaxValue,
        random: Random = TestUtils.newRandomWithLoggedSeed()
    ): TestState = {
      val sec = FakeSequentialExecutionContext.create(getSafeName)
      val cell = new AssignmentValueCell
      val handler = SubscriberHandler.forTestStatic.create(
        sec,
        handlerTarget,
        getSuggestedClerkRpcTimeoutFn = () => TIMEOUT,
        suggestedSliceletRpcTimeout = TIMEOUT,
        handlerLocation,
        assignmentRequestsPerSecond,
        random = random
      )
      TestState(sec, cell, handler)
    }
  }

  /** Creates a dummy RPC context for use in tests. */
  private def createRPCContext(): RPCContext = {
    JettyTestRPCContext
      .builder()
      .method("POST")
      .uri("/")
      .build()
  }

  /** Reads the response histogram's count or sum by response type. */
  private def readResponseHistogram(
      suffix: String,
      handlerLocation: Location = Location.Assigner): Map[String, Double] =
    Vector("Assignment", "ReportServerGeneration", "EchoClientGeneration").map {
      responseType: String =>
        responseType -> readPrometheusMetric(
          s"dicer_client_response_size_bytes_histogram_$suffix",
          Vector(
            "targetCluster" -> target.getTargetClusterLabel,
            "targetName" -> target.getTargetNameLabel,
            "targetInstanceId" -> target.getTargetInstanceIdLabel,
            "handlerLocation" -> handlerLocation.toString,
            "responseType" -> responseType
          )
        )
    }.toMap

  /** Returns the assignment distribution latency histogram's current sum of all samples. */
  private def getAssignmentDistributionLatencySum: Double = {
    SubscriberHandler.forTestStatic
      .getAssignmentDistributionLatencyHistogram(target)
      .get()
      .sum
  }

  // This test is Scala-only because distribution tracking is the Assigner behavior.
  test("Assignment tracker measures distribution time to assigned resources") {
    // Test plan: Verify that the assignment distribution tracker correctly measures the time from
    // when the assignment is first distributed to when it is received by the last assigned
    // resource. Verify this by having three subscribers connect with known generation 42, then
    // distribute an assignment with generation 44 where only 2 of the subscribers are assigned in
    // the assignment, and checking that the tracker records the distribution time when the two
    // assigned resources report that they know assignment generation 44. Verify that knowing
    // intermediate generations (e.g. 43) does not count, and also that a second assignment
    // distribution with greater incarnation is also tracked correctly.
    val state = TestState()

    val pod0data = createSliceletData("pod0")
    val pod1data = createSliceletData("pod1")
    val pod2data = createSliceletData("pod2")

    // Setup: Create three subscribers, pod{0,1,2}, with known generation 42.
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod0data, s"pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod1data, s"pod1"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod2data, s"pod2"),
      state.cell
    )
    state.drainSec()

    // Setup: Create an assignment with generation 44 that only assigns pod0 and pod1.
    state.cell.setValue(createRandomAssignment(44, Vector("pod0", "pod1")))
    state.drainSec()

    // Setup: Have pod0 watch again 10 ms later and report that it knows gen 44.
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod0data, "pod0"),
      state.cell
    )
    state.drainSec()

    // Verify: The tracker should not yet have recorded the distribution time.
    assert(getAssignmentDistributionLatencySum == 0.0)

    // Setup: Now have pod1 watch again 20 ms later and report that it knows gen 43 < 44.
    state.sec.getClock.advanceBy(20.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(43, pod1data, "pod1"),
      state.cell
    )
    state.drainSec()

    // Verify: The tracker should not yet have recorded the distribution time, because pod1 has not
    // yet learned gen 44.
    assert(getAssignmentDistributionLatencySum == 0.0)

    // Setup: Now have pod1 watch again 30 ms later and report that it now knows gen 44.
    state.sec.getClock.advanceBy(30.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod1data, "pod1"),
      state.cell
    )
    state.drainSec()

    // Verify: The tracker should have recorded the distribution time to be 10ms + 20ms + 30ms =
    // 60ms (0.06s)
    assert(getAssignmentDistributionLatencySum == 0.06)

    // Setup: Now have pod2 come in after another 40ms reporting that it knows gen 44
    state.sec.getClock.advanceBy(40.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod2data, "pod2"),
      state.cell
    )
    state.drainSec()

    // Verify: Pod2 should not affect measurements since it was not assigned in the assignment.
    assert(getAssignmentDistributionLatencySum == 0.06)

    // Setup: Create an assignment with generation 45 that now includes all 3 pods.
    state.cell.setValue(createRandomAssignment(45, Vector("pod0", "pod1", "pod2")))
    state.drainSec()

    // Setup: Have pods 1 and 2 come back 50 ms later reporting that they know gen 45.
    state.sec.getClock.advanceBy(50.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod0data, "pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod1data, "pod1"),
      state.cell
    )
    state.drainSec()

    // Verify: No new distribution time should be recorded since pod2 has not yet reported back.
    assert(getAssignmentDistributionLatencySum == 0.06)

    // Setup: Now have pod2 come in after another 60ms reporting that it knows gen 45.
    state.sec.getClock.advanceBy(60.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod2data, "pod2"),
      state.cell
    )
    state.drainSec()

    // Verify: The tracker records a new measurement of 50ms + 60ms = 110ms (0.11s).
    assert(getAssignmentDistributionLatencySum == 0.06 + 0.11)
  }

  // This test is Scala-only because distribution tracking is the Assigner behavior.
  test("Assignment tracker aborts tracking when it learns of a higher generation") {
    // Test plan: Verify that if the tracker learns that there is a higher generation assignment,
    // either from a subscriber or from a distributed assignment, it aborts tracking the current
    // assignment. Verify this by having three subscribers connect with with known generation 42,
    // distributing an assignment with generation 43 including these three subscribers, and then
    // having one of the subscribers report that they know generation 44, and checking that the
    // latency metric is not updated.
    val state = TestState()

    val pod0data = createSliceletData("pod0")
    val pod1data = createSliceletData("pod1")
    val pod2data = createSliceletData("pod2")

    // Setup: Create three subscribers, pod{0,1,2}, with known generation 42.
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod0data, s"pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod1data, s"pod1"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(42, pod2data, s"pod2"),
      state.cell
    )
    state.drainSec()

    // Setup: Create an assignment with generation 43 that assigns all pods.
    state.cell.setValue(createRandomAssignment(43, Vector("pod0", "pod1", "pod2")))
    state.drainSec()

    // Setup: Have all pods come back, where pods 0 and 1 report that they know gen 43, but pod 2
    // reports that it knows more advanced gen 44.
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(43, pod0data, "pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(43, pod1data, "pod1"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod2data, "pod2"),
      state.cell
    )
    state.drainSec()

    // Verify: No distribution time should be recorded since pod2 has reset the tracker.
    assert(getAssignmentDistributionLatencySum == 0.0)

    // Setup: Have pods 0 and 1 come back with gen 44 and confirm that the tracker is not tracking
    // gen 44 (tracking should only be triggered on assignment distribution).
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod0data, "pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(44, pod1data, "pod1"),
      state.cell
    )
    state.drainSec()

    // Verify: No distribution time should be recorded since there's no tracking going on.
    assert(getAssignmentDistributionLatencySum == 0.0)

    // Setup: Now distribute assignment generation 45, and then subsequently 46, and verify that
    // the tracker is not tracking gen 45.
    state.cell.setValue(createRandomAssignment(45, Vector("pod0", "pod1", "pod2")))
    state.drainSec()

    // Setup: Have pod 0 come back with gen 45.
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod0data, "pod0"),
      state.cell
    )
    state.drainSec()

    // Setup: Now distribute gen 46.
    state.cell.setValue(createRandomAssignment(46, Vector("pod0", "pod1", "pod2")))
    state.drainSec()

    // Verify: Even when all pods come back with gen 45, the tracker should not record anything for
    // gen 45.
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod1data, "pod1"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(45, pod2data, "pod2"),
      state.cell
    )
    state.drainSec()

    // Verify: No distribution time should be recorded since assignment gen 46 is being tracked and
    // not gen 45.
    assert(getAssignmentDistributionLatencySum == 0.0)

    // Verify: When all pods come back with gen 46, the tracker should record the distribution time
    // (10ms + 10ms = 20ms).
    state.sec.getClock.advanceBy(10.milliseconds)
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(46, pod0data, "pod0"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(46, pod1data, "pod1"),
      state.cell
    )
    state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(46, pod2data, "pod2"),
      state.cell
    )
    state.drainSec()
    assert(getAssignmentDistributionLatencySum == 0.02)
  }

  // This test is Scala-only because distribution tracking is the Assigner behavior.
  test("Assignment tracker buckets meet expectations") {
    // Test plan: Verify that the assignment distribution tracker buckets use a growth factor of 1.4
    // in the range [2.744ms, 1s) (18 buckets), and a growth factor of 2 in the range [1s, 128s] (8
    // buckets), for a total of 26 buckets plus 1 for the +Inf bucket. Observe values on and around
    // the boundaries and check the cumulative bucket counts.
    import SubscriberHandler.forTestStatic.getAssignmentDistributionLatencyHistogram

    assert(
      getAssignmentDistributionLatencyHistogram(target)
        .get()
        .buckets
        .length == 26 + 1
    )

    // Verify: Latencies below 2.744ms fall in the first bucket.
    getAssignmentDistributionLatencyHistogram(target).observe(0.001)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(0) == 1)

    // Verify: Growth factor of 1.4 in [2.744ms, 1s).
    getAssignmentDistributionLatencyHistogram(target).observe(0.002744)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(0) == 2)
    getAssignmentDistributionLatencyHistogram(target).observe(0.0038416)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(1) == 3)
    getAssignmentDistributionLatencyHistogram(target).observe(0.00537824)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(2) == 4)

    // Verify: Growth factor of 2 in [1s, 128s].
    getAssignmentDistributionLatencyHistogram(target).observe(1.0)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(18) == 5)
    getAssignmentDistributionLatencyHistogram(target).observe(2.0)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(19) == 6)
    getAssignmentDistributionLatencyHistogram(target).observe(128.0)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(25) == 7)

    // Verify: Latencies above 128s fall only in the +Inf bucket.
    getAssignmentDistributionLatencyHistogram(target).observe(256.0)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(25) == 7)
    assert(getAssignmentDistributionLatencyHistogram(target).get().buckets(26) == 8)
  }

  test("Non-empty Redirect") {
    // Test plan: Verify that the subscriber handler responds to watch requests with the same
    // redirect address that was passed to `handleWatch`, regardless of what request was sent.
    // NOTE: this behavior is Assigner-specific and used to support preferred Assigner redirection.
    val driver = createDriver(Location.Assigner, target)

    // Set an assignment so there is something to watch.
    val assignment1: Assignment = createRandomAssignment(
      generation = Generation(Incarnation(1), 42),
      Vector("pod0", "pod1")
    )
    driver.setAssignment(assignment1)

    val request = createClientRequest(Generation.EMPTY, ClerkData, "subscriber1")
    val redirectURI = URI.create("example-uri")
    val fut: Future[ClientResponseP] =
      driver.handleWatch(
        request,
        redirectOpt = Some(Redirect(Some(redirectURI)))
      )

    val response = ClientResponse.fromProto(TestUtils.awaitResult(fut, Duration.Inf))
    assert(response.redirect.addressOpt.get == redirectURI)
  }

  gridTest("Response histogram records both assignment encodings once")(
    Seq(false, true)
  ) { supportsSerializedAssignment: Boolean =>
    // Test plan: Verify response counts and byte sums for both assignment encodings.
    // The handler must return the available assignment without waiting for the timeout.
    val state = TestState(handlerLocation = Location.Slicelet)
    val assignment: Assignment = createRandomAssignment(42, Vector("pod0"))
    state.cell.setValue(assignment)
    val request: ClientRequest =
      createClientRequest(Generation.EMPTY, ClerkData, "clerk").copy(
        supportsSerializedAssignment = supportsSerializedAssignment
      )
    val future: Future[ClientResponseP] =
      state.handler.handleWatch(createRPCContext(), request, state.cell)
    AssertionWaiter("Assignment response and size histogram").await {
      assert(future.isCompleted)
      val responseP: ClientResponseP = future.value.get.get
      assert(
        ClientResponse.fromProto(responseP).syncState ==
        SyncAssignmentState.KnownAssignment(assignment.toDiff(Generation.EMPTY))
      )
      assert(
        readResponseHistogram("count", Location.Slicelet) == Map(
          "Assignment" -> 1.0,
          "ReportServerGeneration" -> 0.0,
          "EchoClientGeneration" -> 0.0
        )
      )
      assert(
        readResponseHistogram("sum", Location.Slicelet) == Map(
          "Assignment" -> responseP.serializedSize.toDouble,
          "ReportServerGeneration" -> 0.0,
          "EchoClientGeneration" -> 0.0
        )
      )
    }
  }

  test("Assignment request rate accepts Long.MaxValue and rejects non-positive values") {
    // Test plan: Verify that Long.MaxValue permits assignment requests across explicit refills.
    // Verify that zero and negative rates are rejected.
    val state = TestState(assignmentRequestsPerSecond = Long.MaxValue)
    val request: ClientRequest =
      createClientRequest(42, createSliceletData("pod0"), "pod0").copy(timeout = 1.millisecond)
    for (_ <- 0 until 10) {
      val future: Future[ClientResponseP] =
        state.handler.handleWatch(createRPCContext(), request, state.cell)
      AssertionWaiter("Unlimited assignment request rate").await {
        // The timeout can be scheduled after the first clock advance.
        state.sec.getClock.advanceBy(1.millisecond)
        assert(future.isCompleted)
        assert(
          ClientResponse.fromProto(future.value.get.get).syncState ==
          SyncAssignmentState.KnownGeneration(Generation.EMPTY)
        )
      }
    }
    for (rate <- Seq(0L, -1L)) {
      assertThrow[IllegalArgumentException](
        "assignmentRequestsPerSecond must be positive"
      ) {
        TestState(assignmentRequestsPerSecond = rate)
      }
    }
  }

  test("Assignment requests follow the configured rate across watch response paths") {
    // Test plan: Verify a two-request burst and two requests per second on one handler.
    // Exercise concurrent watches, client types, generation changes, and partial refill.
    // Publish an assignment while tokens are exhausted, then let delayed callbacks run after
    // a long idle period. Verify that suppression preserves stored state and that response
    // counts distinguish server generation reports from echoes, even for equal values.
    val state = TestState(assignmentRequestsPerSecond = 2)
    val request: ClientRequest =
      createClientRequest(42, createSliceletData("pod0"), "pod0").copy(timeout = 1.millisecond)
    val empty = SyncAssignmentState.KnownGeneration(Generation.EMPTY)

    // Clients ahead of an empty cell wait for timeout and share the initial burst.
    val futures: Seq[Future[ClientResponseP]] = (0 until 3).map { index: Int =>
      state.handler.handleWatch(
        createRPCContext(),
        request.copy(subscriberDebugName = s"pod$index"),
        state.cell
      )
    }
    // Allow time for an unexpected early response while the fake clock stays fixed.
    // An immediate check could pass before the handler processes the watches.
    TestUtils.shamefullyAwait200msForNonEventInAsyncTest()
    for (future: Future[ClientResponseP] <- futures) {
      assert(!future.isCompleted)
    }
    assert(readResponseHistogram("count").values.sum == 0)
    state.sec.getClock.advanceBy(1.millisecond)
    AssertionWaiter("Initial assignment request burst").await {
      for (future: Future[ClientResponseP] <- futures) {
        assert(future.isCompleted)
      }
      val responses: Seq[ClientResponse] = futures.map { future: Future[ClientResponseP] =>
        ClientResponse.fromProto(future.value.get.get)
      }
      assert(responses.count((_: ClientResponse).syncState == empty) == 2)
      assert(
        responses
          .count((_: ClientResponse).syncState == SyncAssignmentState.KnownGeneration(42)) == 1
      )
      for (response: ClientResponse <- responses) {
        assert(response.suggestedRpcTimeout == TIMEOUT)
      }
    }

    // Different client generations and request forms share the limit. After the burst, the
    // elapsed times below total 499 ms before suppression, then 500 ms before one token returns.
    // Repeated checks must preserve fractional refill credit.
    val clientAssignment: Assignment = createRandomAssignment(42, Vector("pod0"))
    val steps: Seq[(ClientRequest, FiniteDuration, SyncAssignmentState)] = Seq(
      (
        createClientRequest(43, createSliceletData("pod1"), "pod1"),
        1.millisecond,
        SyncAssignmentState.KnownGeneration(43)
      ),
      (
        createClientRequest(42, ClerkData, "clerk"),
        1.millisecond,
        SyncAssignmentState.KnownGeneration(42)
      ),
      (
        request.copy(
          syncAssignmentState =
            SyncAssignmentState.KnownAssignment(clientAssignment.toDiff(Generation.EMPTY))
        ),
        1.millisecond,
        SyncAssignmentState.KnownGeneration(42)
      ),
      (request, 496.milliseconds, SyncAssignmentState.KnownGeneration(42)),
      (request, 1.millisecond, empty),
      (request, 1.millisecond, SyncAssignmentState.KnownGeneration(42))
    )
    for (step <- steps) {
      val (clientRequest, elapsed, expectedState): (
          ClientRequest,
          FiniteDuration,
          SyncAssignmentState) = step
      val future: Future[ClientResponseP] = state.handler.handleWatch(
        createRPCContext(),
        clientRequest.copy(timeout = 1.millisecond),
        state.cell
      )
      state.sec.getClock.advanceBy(elapsed)
      AssertionWaiter(s"Assignment request after $elapsed: $expectedState").await {
        assert(future.isCompleted)
        assert(ClientResponse.fromProto(future.value.get.get).syncState == expectedState)
      }
    }

    // An empty bucket must not delay assignment distribution or change the stored generation.
    val pending: Future[ClientResponseP] =
      state.handler.handleWatch(createRPCContext(), request, state.cell)
    val assignment: Assignment = createRandomAssignment(43, Vector("pod0"))
    // Simulate learning a client's assignment without advancing time to refill the bucket.
    state.cell.setValue(assignment)
    AssertionWaiter("Assignment distribution with an empty bucket").await {
      assert(pending.isCompleted)
      assert(
        ClientResponse.fromProto(pending.value.get.get).syncState ==
        SyncAssignmentState.KnownAssignment(assignment.toDiff(Generation.EMPTY))
      )
    }
    for (generation: Generation <- Seq[Generation](43, 44)) {
      val future: Future[ClientResponseP] = state.handler.handleWatch(
        createRPCContext(),
        request.copy(syncAssignmentState = SyncAssignmentState.KnownGeneration(generation)),
        state.cell
      )
      state.sec.getClock.advanceBy(1.millisecond)
      AssertionWaiter(s"Generation response for client at $generation").await {
        assert(future.isCompleted)
        assert(
          ClientResponse.fromProto(future.value.get.get).syncState ==
          SyncAssignmentState.KnownGeneration(generation)
        )
      }
    }
    assert(
      readResponseHistogram("count") == Map(
        "Assignment" -> 1.0,
        "ReportServerGeneration" -> 4.0,
        "EchoClientGeneration" -> 7.0
      )
    )

    // A long idle period restores only the burst capacity and lets unused timers expire.
    state.sec.getClock.advanceBy(1.minute)

    // Delay callbacks past their deadlines with the server ahead, equal, and behind.
    // Only clients ahead of the server consume tokens; the third such client gets an echo.
    val driver = new ScalaDriver(state.sec, state.handler, state.cell)
    driver.blockSequentialExecutor()
    val delayed: Seq[Future[ClientResponseP]] = Seq(42, 43, 44, 44, 44).map { generation: Int =>
      driver.handleWatch(
        request.copy(syncAssignmentState = SyncAssignmentState.KnownGeneration(generation)),
        redirectOpt = None
      )
    }
    driver.advanceTime(2.milliseconds)
    driver.unblockSequentialExecutor()
    AssertionWaiter("Delayed generation responses").await {
      for (future: Future[ClientResponseP] <- delayed) {
        assert(future.isCompleted)
      }
      val responses: Seq[SyncAssignmentState] = delayed.map { future: Future[ClientResponseP] =>
        ClientResponse.fromProto(future.value.get.get).syncState
      }
      val serverState = SyncAssignmentState.KnownGeneration(43)
      for (response: SyncAssignmentState <- responses.take(2)) {
        assert(response == serverState)
      }
      assert(responses.drop(2).count(_ == serverState) == 2)
      assert(responses.count(_ == SyncAssignmentState.KnownGeneration(44)) == 1)
    }
    val afterBurst: Future[ClientResponseP] = state.handler.handleWatch(
      createRPCContext(),
      request.copy(syncAssignmentState = SyncAssignmentState.KnownGeneration(44)),
      state.cell
    )
    state.sec.getClock.advanceBy(1.millisecond)
    AssertionWaiter("Burst remains exhausted and each response is counted once").await {
      assert(afterBurst.isCompleted)
      assert(
        ClientResponse.fromProto(afterBurst.value.get.get).syncState ==
        SyncAssignmentState.KnownGeneration(44)
      )
      assert(
        readResponseHistogram("count") == Map(
          "Assignment" -> 1.0,
          "ReportServerGeneration" -> 8.0,
          "EchoClientGeneration" -> 9.0
        )
      )
    }
  }

  /** Reads the `_sum` of the given histogram for [[target]] at the Assigner handler location. */
  private def readHistogramSum(metricName: String): Double =
    readPrometheusMetric(
      metricName,
      Vector(
        "targetCluster" -> target.getTargetClusterLabel,
        "targetName" -> target.getTargetNameLabel,
        "targetInstanceId" -> target.getTargetInstanceIdLabel,
        "handlerLocation" -> Location.Assigner.toString
      )
    )

  /** Total bytes of full assignments distributed (the baseline). */
  private def getSerializedAssignmentSizeSum: Double =
    readHistogramSum("dicer_serialized_assignment_size_bytes_histogram_sum")

  /** Total bytes of the hypothetical diffs SubscriberHandler would have distributed. */
  private def getSpeculativeDiffSizeSum: Double =
    readHistogramSum("dicer_speculative_diff_assignment_size_bytes_histogram_sum")

  // Scala-only: the speculative assignment-diff size is recorded on the Assigner distribution path,
  // which is implemented in Scala.
  test("Speculative diff size is recorded and smaller than the full assignment for loose") {
    // Test plan: Verify that distributing a loose-incarnation assignment records the full size
    // distributed and the size of the diff against the subscriber's known generation. Build a loose
    // assignment at generation 50 whose first Slice is unchanged since generation 20 and whose
    // second Slice changed at 50, then distribute it to a subscriber holding generation 20. Confirm
    // the full-assignment histogram grew by exactly the distributed sync state's size, and the
    // speculative-diff histogram grew by exactly the diff against generation 20, which carries the
    // second Slice (so it is larger than an empty diff) but not the first (so it is smaller than
    // the full assignment).
    val state = TestState()
    val serializedBefore: Double = getSerializedAssignmentSizeSum
    val speculativeBefore: Double = getSpeculativeDiffSizeSum

    val assignment: Assignment = createAssignment(
      50,
      assignerServiceInfoOpt = None,
      ("" -- 0) @@ 20 -> Seq("pod0"),
      (0 -- ∞) @@ 50 -> Seq("pod1")
    )
    state.cell.setValue(assignment)

    // The subscriber holds generation 20, so it is sent the full assignment.
    val knownGeneration: Generation = 20
    val responseP: ClientResponseP = TestUtils.awaitResult(
      state.handler.handleWatch(
        createRPCContext(),
        createClientRequest(knownGeneration, createSliceletData("pod0"), "pod0"),
        state.cell
      ),
      Duration.Inf
    )
    state.drainSec()

    val serializedBytes: Double = getSerializedAssignmentSizeSum - serializedBefore
    val speculativeBytes: Double = getSpeculativeDiffSizeSum - speculativeBefore
    assertResult(responseP.getSyncAssignmentState.serializedSize.toDouble)(serializedBytes)
    assertResult(assignment.speculativeDiffSizeBytes(knownGeneration).toDouble)(speculativeBytes)
    val emptyDiffBytes: Double = assignment.speculativeDiffSizeBytes(assignment.generation).toDouble
    assert(
      speculativeBytes > emptyDiffBytes,
      s"diff against generation $knownGeneration ($speculativeBytes bytes) should carry the " +
      s"Slice changed since then, so exceed an empty diff ($emptyDiffBytes bytes)"
    )
    assert(
      speculativeBytes < serializedBytes,
      s"diff against generation $knownGeneration ($speculativeBytes bytes) should be smaller " +
      s"than the full assignment ($serializedBytes bytes)"
    )
  }

  // Scala-only: only the Scala SubscriberHandler records the speculative assignment-diff size. The
  // shared suite covers the full-assignment histogram for generation-only replies.
  test("Speculative diff size is not recorded for generation-only replies") {
    // Test plan: Verify that the speculative-diff histogram, like the full-assignment histogram, is
    // not recorded when the reply carries only a generation, so the two remain comparable. Park a
    // subscriber that already knows the cell's assignment, advance time past the watch timeout so
    // it receives a generation-only reply, and confirm the speculative-diff histogram sum is
    // unchanged.
    val state = TestState()
    val assignment: Assignment = createAssignment(
      50,
      assignerServiceInfoOpt = None,
      ("" -- ∞) @@ 50 -> Seq("pod0")
    )
    state.cell.setValue(assignment)
    val speculativeBefore: Double = getSpeculativeDiffSizeSum

    val fut: Future[ClientResponseP] = state.handler.handleWatch(
      createRPCContext(),
      createClientRequest(assignment.generation, createSliceletData("pod0"), "pod0"),
      state.cell
    )
    state.drainSec()
    state.sec.getClock.advanceBy(getMaxWatchRequestTimeoutWithJitter)
    val response: ClientResponse =
      ClientResponse.fromProto(TestUtils.awaitResult(fut, Duration.Inf))
    state.drainSec()

    assert(response.syncState == SyncAssignmentState.KnownGeneration(assignment.generation))
    assertResult(speculativeBefore)(getSpeculativeDiffSizeSum)
  }
}
