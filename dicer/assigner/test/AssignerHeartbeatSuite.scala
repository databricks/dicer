package com.databricks.dicer.assigner

import com.databricks.dicer.assigner.testing.{PreferredAssignerTestUtils}

import com.databricks.api.proto.dicer.assigner.HeartbeatResponseP
import com.databricks.api.proto.dicer.common.AssignmentServiceGrpc.AssignmentServiceStub
import com.databricks.caching.util.{
  AssertionWaiter,
  FakeSequentialExecutionContextPool,
  FakeTypedClock
}
import com.databricks.caching.util.FakeSequentialExecutionContextPool.UncaughtExceptionInterceptor
import com.databricks.caching.util.TestUtils.TestName
import com.databricks.dicer.client.{WatchAddress, WatchStubManager, WatchStubManagerConfig}
import com.databricks.dicer.common.{ClientType, Generation, Incarnation}
import com.databricks.dicer.common.testing.{InternalDicerTestEnvironment, TestAssigner}
import com.databricks.dicer.external.Target
import com.databricks.rpc.testing.TestTLSOptions
import com.databricks.testing.DatabricksTest
import com.databricks.api.proto.dicer.assigner.PreferredAssignerServiceGrpc.PreferredAssignerServiceStub

import io.grpc.{Status, StatusRuntimeException}

import java.net.{ServerSocket, URI}
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import scala.collection.mutable
import scala.concurrent.Promise
import scala.concurrent.duration.Duration
import scala.util.Try
import com.databricks.caching.util.TestUtils
/**
 * Tests the behavior of the assigner when receiving heartbeat requests, on the main RPC server and
 * on the preferred assigner RPC server.
 *
 * @note This suite only tests the behavior when the preferred assigner mode is disabled, and
 *       verifies that the heartbeat RPC flows.
 *       See `EtcdPreferredAssignerIntegrationSuite` for tests when the preferred assigner mode is
 *       enabled.
 */
class AssignerHeartbeatSuite extends DatabricksTest with TestName {

  /** An arbitrary store incarnation for the disabled test assigner. */
  private val STORE_INCARNATION = Incarnation(40)

  /** A test environment where the preferred assigner mode is disabled. */
  private val preferredAssignerDisabledTestEnv = InternalDicerTestEnvironment.create(
    PreferredAssignerTestUtils.createAssignerConfig(
      preferredAssignerEnabled = false,
      preferredAssignerStoreIncarnation = STORE_INCARNATION
    )
  )

  /** The opId used in the heartbeat requests. */
  private var opId: Long = 1L

  /** A helper class for creating PreferredAssigner stubs. */
  private val preferredAssignerServerHelper = new PreferredAssignerServerHelper(
    assignerTlsOptionsOpt = Some(TestTLSOptions.clientTlsOptions)
  )

  /**
   * The managers of the stubs that [[createWatchStub]] returns. The suite keeps them reachable
   * because a manager's channel closes its connections when it is garbage collected, which would
   * end the Watch requests that a test holds open.
   */
  private val watchStubManagers = mutable.ArrayBuffer[WatchStubManager]()

  /** Returns a new opId, greater than all opIds returned before, for a heartbeat request. */
  private def getNextOpId: Long = {
    opId += 1
    opId
  }

  /** An arbitrary assigner to name as the preferred assigner in heartbeat requests. */
  private val ARBITRARY_ASSIGNER = AssignerInfo(
    UUID.fromString("00000000-1234-5678-abcd-68454e98b111"),
    new URI("http://assigner-1:1234")
  )

  /**
   * Sends the heartbeat request to the RPC server at `receiverUri` and verifies the response
   * against the expected response.
   */
  private def sendHeartbeatAndVerifyResponse(
      receiverUri: URI,
      heartbeatRequest: HeartbeatRequest,
      expectedHeartbeatResponse: HeartbeatResponse): Unit = {
    AssertionWaiter("Assigner parrots back the opId in heartbeat response").await {
      val stub: PreferredAssignerServiceStub =
        preferredAssignerServerHelper.createStub(receiverUri)

      val heartbeatResponse: HeartbeatResponseP =
        TestUtils.awaitResult(stub.heartbeat(heartbeatRequest.toProto), Duration.Inf)
      val response = HeartbeatResponse.fromProto(heartbeatResponse)
      assert(response.opId == expectedHeartbeatResponse.opId)
      assert(response.preferredAssignerValue == expectedHeartbeatResponse.preferredAssignerValue)
    }
  }

  /**
   * Returns a heartbeat request with a new opId, and the response that an assigner with the
   * preferred assigner mode disabled sends to it.
   */
  private def createModeDisabledHeartbeat(): (HeartbeatRequest, HeartbeatResponse) = {
    val opIdThisTime: Long = getNextOpId
    val heartbeatRequest = HeartbeatRequest(
      opIdThisTime,
      PreferredAssignerValue.SomeAssigner(ARBITRARY_ASSIGNER, Generation(STORE_INCARNATION, 1L))
    )
    val expectedHeartbeatResponse =
      HeartbeatResponse(opIdThisTime, PreferredAssignerValue.ModeDisabled(Generation.EMPTY))
    (heartbeatRequest, expectedHeartbeatResponse)
  }

  /**
   * Returns a test environment with one assigner. The assigner has the preferred assigner mode
   * disabled, starts the preferred assigner RPC server on an ephemeral port, and adds
   * `extraConfigEntries` to its configuration.
   */
  private def createTestEnvWithPreferredAssignerServer(
      extraConfigEntries: Seq[(String, Any)] = Seq.empty): InternalDicerTestEnvironment = {
    InternalDicerTestEnvironment.create(
      PreferredAssignerTestUtils.createAssignerConfig(
        preferredAssignerStoreIncarnation = STORE_INCARNATION,
        preferredAssignerEnabled = false,
        extraConfigEntries = extraConfigEntries
      )
    )
  }

  /** Returns the local URI of the preferred assigner RPC server of `assigner`. */
  private def getPreferredAssignerServerUri(assigner: TestAssigner): URI = {
    val port: Int =
      TestUtils.awaitResult(assigner.forTest.getPreferredAssignerRpcPort, Duration.Inf)
    AssignerUri(host = assigner.localUri.getHost, port = port).toUri
  }

  /**
   * Returns a stub that sends Clerk Watch requests for `target` to `address`. The stub connects to
   * `address` directly, as a Clerk does after a redirect to the preferred assigner, so that no
   * address resolution can change its connection while a test holds a request open. The suite
   * keeps the stub's [[WatchStubManager]] in [[watchStubManagers]].
   */
  private def createWatchStub(address: URI, target: Target): AssignmentServiceStub = {
    val watchStubManager = new WatchStubManager(
      WatchStubManagerConfig(
        clientType = ClientType.Clerk,
        targetName = target.name,
        watchAddress = WatchAddress.fromAddress(address.toString),
        tlsOptionsOpt = Some(TestTLSOptions.clientTlsOptions),
        watchFromDataPlane = false,
        sourceIpOpt = None,
        disableMaxNumConcurrentRequests = false
      )
    )
    watchStubManagers += watchStubManager
    watchStubManager.createWatchStub(
      redirectAddressOpt = Some(address),
      target = target,
      clientIdOpt = None
    )
  }

  /** Returns a port that no socket on this host listens on at the time of the call. */
  private def findUnusedPort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  /** Returns whether `e`, or one of its causes, reports that a port is already in use. */
  private def isAddressInUseFailure(e: Throwable): Boolean = {
    Option(e.getMessage).exists((message: String) => message.contains("Address already in use")) ||
    Option(e.getCause).exists((cause: Throwable) => isAddressInUseFailure(cause))
  }

  test("Disabled preferred assigner always returns PreferredAssignerValue.ModeDisabled") {
    // Test plan: verify that an assigner with the preferred assigner feature disabled always
    // responds with the `PreferredAssignerValue.ModeDisabled` carrying the empty generation,
    // regardless of the preferred assigner value in the heartbeat request.
    val arbitraryGenerationNumber = 4L // An arbitrary number to use in Generations.

    // The single assigner in the test environment is in PA mode disabled.
    val testAssigner: TestAssigner = preferredAssignerDisabledTestEnv.testAssigner

    // The expected response value for the PA mode disabled.
    val expectedResponseValue =
      PreferredAssignerValue.ModeDisabled(Generation.EMPTY)

    // For arbitrary incarnations and arbitrary generation numbers:
    for (incarnation: Incarnation <- Seq(
        Incarnation(STORE_INCARNATION.value - 3),
        Incarnation(STORE_INCARNATION.value - 2),
        Incarnation(STORE_INCARNATION.value - 1),
        STORE_INCARNATION,
        Incarnation(STORE_INCARNATION.value + 1),
        Incarnation(STORE_INCARNATION.value + 2)
      )) {
      for (number: Long <- Seq(
          arbitraryGenerationNumber,
          arbitraryGenerationNumber + 1,
          arbitraryGenerationNumber + 2
        )) {
        val generation = Generation(incarnation, number)

        // Verify that the assigner responds with the PA mode disabled value, no matter what
        // the heartbeat request preferred assigner value is.
        val preferredAssignerValue =
          PreferredAssignerValue.SomeAssigner(ARBITRARY_ASSIGNER, generation)
        val opIdThisTime: Long = getNextOpId
        val heartbeatRequest = HeartbeatRequest(opIdThisTime, preferredAssignerValue)
        val expectedHeartbeatResponse = HeartbeatResponse(opIdThisTime, expectedResponseValue)

        sendHeartbeatAndVerifyResponse(
          testAssigner.localUri,
          heartbeatRequest,
          expectedHeartbeatResponse
        )
      }
    }
  }

  test("Preferred assigner RPC server answers heartbeats like the main RPC server") {
    // Test plan: verify that the preferred assigner RPC server handles heartbeats in the same way
    // as the main RPC server. Start an assigner with the preferred assigner RPC server on an
    // ephemeral port. Send a heartbeat to each server, and verify that each server responds with
    // the opId of the request and `PreferredAssignerValue.ModeDisabled`.
    val testEnv: InternalDicerTestEnvironment = createTestEnvWithPreferredAssignerServer()
    try {
      val testAssigner: TestAssigner = testEnv.testAssigner
      val preferredAssignerServerUri: URI = getPreferredAssignerServerUri(testAssigner)
      assert(preferredAssignerServerUri.getPort != testAssigner.localUri.getPort)

      for (receiverUri: URI <- Seq(preferredAssignerServerUri, testAssigner.localUri)) {
        val (heartbeatRequest, expectedHeartbeatResponse): (HeartbeatRequest, HeartbeatResponse) =
          createModeDisabledHeartbeat()
        sendHeartbeatAndVerifyResponse(receiverUri, heartbeatRequest, expectedHeartbeatResponse)
      }
    } finally {
      testEnv.stop()
    }
  }

  test("Stopping the assigner stops its preferred assigner RPC server") {
    // Test plan: verify that a stopped assigner does not answer heartbeats on its preferred
    // assigner RPC server. Start an assigner with that server, and verify that the server answers a
    // heartbeat. Then stop the assigner, and verify that heartbeats to the server fail.
    val testEnv: InternalDicerTestEnvironment = createTestEnvWithPreferredAssignerServer()
    try {
      val preferredAssignerServerUri: URI = getPreferredAssignerServerUri(testEnv.testAssigner)
      val (heartbeatRequest, expectedHeartbeatResponse): (HeartbeatRequest, HeartbeatResponse) =
        createModeDisabledHeartbeat()
      sendHeartbeatAndVerifyResponse(
        preferredAssignerServerUri,
        heartbeatRequest,
        expectedHeartbeatResponse
      )

      testEnv.stopAssigner(index = 0)
      val stub: PreferredAssignerServiceStub =
        preferredAssignerServerHelper.createStub(preferredAssignerServerUri)
      AssertionWaiter("The stopped assigner does not answer heartbeats").await {
        intercept[StatusRuntimeException] {
          TestUtils.awaitResult(
            stub.withDeadlineAfter(1, SECONDS).heartbeat(heartbeatRequest.toProto),
            Duration.Inf
          )
        }
      }
    } finally {
      testEnv.stop()
    }
  }

  test("A failed startup stops the preferred assigner RPC server") {
    // Test plan: verify that an assigner whose main RPC server fails to start leaves no RPC server
    // running, as an assigner with only the main RPC server does, and reports the original
    // startup failure. Hold a port, and start an assigner whose main RPC server uses that port and
    // whose preferred assigner RPC server uses an unused port. Capture the uncaught startup
    // failure, verify that it reports the port in use, and verify that the preferred assigner RPC
    // port can be bound again.
    val startupFailure = Promise[Throwable]()
    val interceptor = new UncaughtExceptionInterceptor {
      override def interceptUncaughtException(
          source: String,
          debugName: String,
          e: Throwable): Boolean = {
        // Intercept only the expected startup failure, so that any other uncaught exception keeps
        // the default handling.
        val isStartupFailure: Boolean = isAddressInUseFailure(e)
        if (isStartupFailure) {
          startupFailure.trySuccess(e)
        }
        isStartupFailure
      }
    }
    val occupiedSocket = new ServerSocket(0)
    val preferredAssignerRpcPort: Int = findUnusedPort()
    val config: TestAssigner.Config = PreferredAssignerTestUtils.createAssignerConfig(
      preferredAssignerStoreIncarnation = STORE_INCARNATION,
      preferredAssignerEnabled = false,
      designatedDicerAssignerRpcPort = Some(occupiedSocket.getLocalPort),
      designatedPreferredAssignerRpcPort = Some(preferredAssignerRpcPort)
    )
    val testEnv: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create(
      config,
      numAssigners = 0,
      secPool = FakeSequentialExecutionContextPool
        .create(getSafeName, numThreads = 4, new FakeTypedClock(), interceptor)
    )
    try {
      testEnv.addAssigner(config)

      val failure: Throwable = TestUtils.awaitResult(startupFailure.future, Duration.Inf)
      assert(isAddressInUseFailure(failure))
      AssertionWaiter("The preferred assigner RPC port is free again").await {
        assert(Try(new ServerSocket(preferredAssignerRpcPort).close()).isSuccess)
      }
    } finally {
      occupiedSocket.close()
      testEnv.stop()
    }
  }

  test("Preferred assigner RPC server does not serve Watch requests") {
    // Test plan: verify that the preferred assigner RPC server serves only
    // PreferredAssignerService. Send a Watch request to that server, and verify that the request
    // fails as unimplemented.
    val testEnv: InternalDicerTestEnvironment = createTestEnvWithPreferredAssignerServer()
    try {
      val testAssigner: TestAssigner = testEnv.testAssigner
      val target = Target(getSafeName)
      val watchStub: AssignmentServiceStub =
        createWatchStub(getPreferredAssignerServerUri(testAssigner), target)

      val exception: StatusRuntimeException = intercept[StatusRuntimeException] {
        TestUtils.awaitResult(
          watchStub
            .withDeadlineAfter(10, SECONDS)
            .watch(PreferredAssignerTestUtils.createClerkClientRequest(target).toProto),
          Duration.Inf
        )
      }
      assert(exception.getStatus.getCode == Status.Code.UNIMPLEMENTED)
    } finally {
      testEnv.stop()
    }
  }

}
