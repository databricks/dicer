package com.databricks.dicer.assigner

import java.net.URI
import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.collection.mutable.ArrayBuffer
import scala.concurrent.Future
import scala.concurrent.duration._

import io.grpc.Deadline
import io.prometheus.client.CollectorRegistry

import com.databricks.api.proto.dicer.common.AssignmentServiceGrpc.AssignmentServiceStub
import com.databricks.api.proto.dicer.common.ClientResponseP
import com.databricks.caching.util.{
  AssertionWaiter,
  FakeSequentialExecutionContext,
  FakeSequentialExecutionContextPool,
  FakeTypedClock,
  MetricUtils,
  TestUtils
}
import com.databricks.caching.util.TestUtils.TestName
import com.databricks.conf.Configs
import com.databricks.dicer.assigner.conf.DicerAssignerConf
import com.databricks.dicer.client.{
  RealBlockingReadinessProvider,
  SliceletImpl,
  TestClientUtils,
  WatchAddress,
  WatchStubManager,
  WatchStubManagerConfig
}
import com.databricks.dicer.common.{
  Assignment,
  ClerkData,
  ClientRequest,
  ClientResponse,
  ClientType,
  Generation,
  Incarnation,
  SyncAssignmentState
}
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.common.testing.{InternalDicerTestEnvironment, TestAssigner}
import com.databricks.dicer.common.testing.SliceTestUtils.sampleProposal
import com.databricks.dicer.external.{SliceletConf, Target}
import com.databricks.rpc.testing.TestSslArguments
import com.databricks.rpc.tls.TLSOptionsMigration
import com.databricks.testing.DatabricksTest
import com.databricks.dicer.assigner.AssignerBoundedAssignmentSyncingSuite.ASSIGNER_CLUSTER_URI

/**
 * Integration tests verifying that the Assigner limits requests for client assignments.
 * These tests are separate from [[AssignerSuite]] because they need a fake clock and different
 * assignment request rates.
 */
class AssignerBoundedAssignmentSyncingSuite extends DatabricksTest with TestName {

  /** Fake clock backing the test environment's SEC pool. */
  private val fakeClock = new FakeTypedClock()

  /** Shared test environment, backed by a SEC pool with a fake clock. */
  private val testEnv =
    InternalDicerTestEnvironment.create(
      assignerClusterUri = ASSIGNER_CLUSTER_URI,
      numAssigners = 0,
      secPool = FakeSequentialExecutionContextPool.create(
        "boundedAssignmentSyncingTestPool",
        numThreads = 4,
        fakeClock
      )
    )

  /** Creates a watch stub for `target` pointed at `assigner`. */
  private def createStub(assigner: TestAssigner, target: Target): AssignmentServiceStub = {
    new WatchStubManager(
      WatchStubManagerConfig(
        clientType = ClientType.Slicelet,
        targetName = "assigner-bounded-assignment-syncing-suite-test",
        watchAddress = WatchAddress.fromAddress(s"http://localhost:${assigner.localUri.getPort}"),
        tlsOptionsOpt = TLSOptionsMigration.convert(TestSslArguments.clientSslArgs),
        watchFromDataPlane = false,
        sourceIpOpt = None,
        disableMaxNumConcurrentRequests = false
      )
    ).createWatchStub(redirectAddressOpt = None, target = target, clientIdOpt = None)
  }

  /** Counts Slicelet watch outcomes whose responses contain only a generation. */
  private def getNumWatchRequestOutcomes(
      target: Target,
      requestState: String,
      responseOutcome: String): Double = {
    MetricUtils.getMetricValue(
      CollectorRegistry.defaultRegistry,
      "dicer_client_watch_request_outcomes_total",
      Map(
        "targetCluster" -> target.getTargetClusterLabel,
        "targetName" -> target.getTargetNameLabel,
        "targetInstanceId" -> target.getTargetInstanceIdLabel,
        "clientType" -> "slicelet",
        "requestState" -> requestState,
        "responseOutcome" -> responseOutcome,
        "responseHasAssignment" -> "false"
      )
    )
  }

  gridTest("Assignment requests respect the configured rate")(
    Seq((Long.MaxValue, 10), (2L, 2), (5L, 5))
  ) { testCase: (Long, Int) =>
    // Test plan: Verify that the Assigner applies the configured assignment request rate.
    // Send ten concurrent watches while its assignment cell is empty. Verify that only the
    // allowed burst requests client assignments. Repeat after refill to verify retries when
    // clients do not send the requested assignments.
    val (rate, expectedTrueGenerationResponses): (Long, Int) = testCase
    val target = Target(getSafeName)
    val conf: TestAssigner.Config = TestAssigner.Config.create(
      assignerConf = new DicerAssignerConf(
        Configs.parseMap("databricks.dicer.assigner.assignmentRequestsPerSecond" -> rate)
      )
    )
    val (assigner, _): (TestAssigner, Int) = testEnv.addAssigner(conf)
    // Block assignment writes so the Assigner has no assignment for this target in either round.
    TestUtils.awaitResult(assigner.blockAssignment(target), Duration.Inf)
    val stub: AssignmentServiceStub = createStub(assigner, target)
    // Any non-empty generation places the client ahead of the Assigner's empty assignment cell.
    val generation = Generation(Incarnation(3), 42)
    val request = ClientRequest(
      target = target,
      syncAssignmentState = SyncAssignmentState.KnownGeneration(generation),
      subscriberDebugName = "client",
      timeout = 1.millisecond,
      subscriberData = ClerkData,
      supportsSerializedAssignment = true,
      alternativeTargetOpt = None,
      clusterUriOpt = None,
      regionUriOpt = None
    )
    for (round: Int <- 0 until 2) {
      if (round > 0) {
        // Restore the burst capacity even though no client has supplied an assignment.
        fakeClock.advanceBy(1.second)
      }
      val futures = new ArrayBuffer[Future[ClientResponseP]]()
      for (_ <- 0 until 10) {
        futures += stub
          .withDeadline(Deadline.after(1.minute.toNanos, NANOSECONDS))
          .watch(request.toProto)
      }
      // RPCs can arrive after a clock advance. Small steps let their watches expire without
      // refilling a token: this retry budget advances less than 200 ms of fake time.
      AssertionWaiter("Watch responses", timeout = 10.seconds, pollInterval = 100.milliseconds)
        .await {
          fakeClock.advanceBy(1.millisecond)
          for (future: Future[ClientResponseP] <- futures) {
            assert(future.isCompleted)
          }
        }
      var trueGenerationResponses = 0
      for (future: Future[ClientResponseP] <- futures) {
        val response: ClientResponse = ClientResponse.fromProto(future.value.get.get)
        if (response.syncState == SyncAssignmentState.KnownGeneration(Generation.EMPTY)) {
          trueGenerationResponses += 1
        } else {
          assert(response.syncState == SyncAssignmentState.KnownGeneration(generation))
        }
      }
      assert(trueGenerationResponses == expectedTrueGenerationResponses)
    }
    testEnv.clear()
  }

  test("Slicelets restore assignments to an older Assigner with assignment request limiting") {
    // Test plan: Verify that an Assigner can obtain a newer assignment from real Slicelets with
    // assignment request limiting enabled. Give the Slicelets a newer assignment, then advance
    // server time until the Assigner learns their assignment.
    // Verify the Slicelet outcomes show a request for an assignment and a successful response
    // to a request containing that assignment.
    val target = Target(getSafeName)
    // Keep real gRPC deadlines beyond the assertion timeout. Server watches use the fake clock.
    val watchRpcTimeout: FiniteDuration = 1.minute
    val conf: TestAssigner.Config = TestAssigner.Config.create(
      assignerConf = new DicerAssignerConf(
        Configs.parseMap(
          "databricks.dicer.assigner.assignmentRequestsPerSecond" -> 1L,
          "databricks.dicer.internal.cachingteamonly.watchServerSuggestedRpcTimeoutMillis" ->
          watchRpcTimeout.toMillis
        )
      )
    )
    val (assigner, _): (TestAssigner, Int) = testEnv.addAssigner(conf)
    // Frozen assignments prevent assignment generation from changing the expected result.
    val serverAssignment: Assignment =
      TestUtils.awaitResult(assigner.setAndFreezeAssignment(target, sampleProposal()), Duration.Inf)
    val clientAssignment: Assignment = serverAssignment.copy(
      generation = Generation(
        serverAssignment.generation.incarnation,
        serverAssignment.generation.number.value + 1
      )
    )

    // Separate clocks let the test expire server watches without expiring client requests.
    val sliceletClock = new FakeTypedClock()
    val slicelets = new ArrayBuffer[SliceletImpl]()
    for (index: Int <- 0 until 3) {
      val sliceletConf: SliceletConf = TestClientUtils.createTestSliceletConf(
        assignerPort = assigner.localUri.getPort,
        sliceletHost = s"slicelet-$index",
        clientTlsFilePathsOpt = testEnv.tlsFilePathsOpt,
        serverTlsFilePathsOpt = testEnv.tlsFilePathsOpt,
        watchFromDataPlane = false,
        watchRpcTimeoutOpt = Some(watchRpcTimeout)
      )
      val slicelet = SliceletImpl.create(
        sec = FakeSequentialExecutionContext.create(s"slicelet-$index", Some(sliceletClock)),
        assignerWatchAddress = WatchAddress.fromHostPort(
          "localhost",
          assigner.localUri.getPort,
          schemeOpt = Some("https")
        ),
        sliceletConf = sliceletConf,
        target = target,
        readinessProvider = RealBlockingReadinessProvider
      )
      slicelets += slicelet
      slicelet.start(selfPort = 0, listenerOpt = None)
    }
    // Wait for startup before supplying an assignment to each Slicelet's watch state machine.
    AssertionWaiter("Slicelets receive the initial assignment").await {
      for (slicelet: SliceletImpl <- slicelets) {
        assert(slicelet.forTest.getLatestAssignmentOpt.contains(serverAssignment))
      }
    }
    for (slicelet: SliceletImpl <- slicelets) {
      slicelet.forTest.injectAssignment(clientAssignment)
    }
    AssertionWaiter("Assigner obtains the Slicelets' assignment").await {
      fakeClock.advanceBy(1.second)
      assert(
        TestUtils
          .awaitResult(assigner.getAssignment(target), Duration.Inf)
          .contains(clientAssignment)
      )
      for (slicelet: SliceletImpl <- slicelets) {
        assert(slicelet.forTest.getLatestAssignmentOpt.contains(clientAssignment))
      }
      for (entry <- Seq("generationOnly" -> "serverBehind", "knownAssignment" -> "inSync")) {
        val (requestState, responseOutcome): (String, String) = entry
        assert(getNumWatchRequestOutcomes(target, requestState, responseOutcome) > 0.0)
      }
    }
    for (slicelet: SliceletImpl <- slicelets) {
      slicelet.forTest.cancel()
    }
    testEnv.clear()
  }

}

object AssignerBoundedAssignmentSyncingSuite {

  /** URI of the kubernetes cluster where the Assigner will run. */
  private val ASSIGNER_CLUSTER_URI: URI = new URI(
    "kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01"
  )
}
