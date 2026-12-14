package com.databricks.dicer.common

import scala.concurrent.duration._

import java.net.{URI, URISyntaxException}
import java.time.Instant
import com.databricks.api.proto.dicer.common.ClientRequestP.SliceletDataP.SliceLoadP
import com.databricks.api.proto.dicer.common.ClientRequestP.{
  ClientFeatureSupportP,
  SliceletDataP,
  SubscriberDataP
}
import com.databricks.api.proto.dicer.common.{
  ClientRequestP,
  ClientResponseP,
  GenerationP,
  SyncAssignmentStateP,
  TargetP
}
import com.databricks.caching.util.TestUtils.{assertThrow, loadTestData}
import com.databricks.caching.util.{CachingErrorCode, HyperLogLog, MetricUtils, Severity}
import com.google.protobuf.ByteString
import com.databricks.dicer.common.SliceletData.{KeyLoad, SliceMetrics}
import com.databricks.dicer.common.testing.{SliceTestUtils}
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveStringFluent,
  createLooseGeneration,
  createTestSquid,
  toSliceKey
}
import com.databricks.dicer.common.test.{
  ClientRequestTestDataP,
  ClientResponseTestDataP,
  SliceLoadTestDataP,
  SliceletDataTestDataP
}
import com.databricks.dicer.common.test.ClientRequestTestDataP.InvalidClientRequestTestCaseP
import com.databricks.dicer.common.test.ClientResponseTestDataP.{
  InvalidClientResponseTestCaseP,
  RoundTrippingTestCaseP
}
import com.databricks.dicer.common.test.SliceLoadTestDataP.ProtoValidityTestCaseP
import com.databricks.dicer.external.{Slice, Target}
import com.databricks.testing.DatabricksTest
import com.google.protobuf.InvalidProtocolBufferException

import scala.concurrent.duration._
import scala.util.control.NonFatal

/** Tests for [[ClientRequest]], [[ClientResponse]], [[SliceletData]] and their protos. */
class ClientRequestSuite extends DatabricksTest {

  /** Shared, language-neutral test data for [[ClientRequest]], from client_request_test_data. */
  private val CLIENT_REQUEST_TEST_DATA: ClientRequestTestDataP =
    loadTestData[ClientRequestTestDataP](
      "dicer/common/test/data/client_request_test_data.textproto"
    )

  /** Shared, language-neutral test data for [[ClientResponse]], from client_response_test_data. */
  private val CLIENT_RESPONSE_TEST_DATA: ClientResponseTestDataP =
    loadTestData[ClientResponseTestDataP](
      "dicer/common/test/data/client_response_test_data.textproto"
    )

  /** A valid Kubernetes cluster URI used as the cluster of test requests and Slicelets. */
  private val CLUSTER_URI1 = URI.create("kubernetes-cluster:test-env/cloud1/public/region8/clustertype2/01")

  /** A valid Kubernetes cluster URI that differs from [[CLUSTER_URI1]]. */
  private val CLUSTER_URI2 = URI.create("kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01")

  test("Invalid ClientRequest") {
    // Test plan: Verify that ClientRequest validation fails with the right exception and the
    // relevant error string (or at least a snippet of it) when given an invalid proto.
    val testCases: Seq[InvalidClientRequestTestCaseP] = CLIENT_REQUEST_TEST_DATA.invalidCases

    for (testCase <- testCases) {
      val testName: String = testCase.caseName.getOrElse(fail("expect a name for each test case"))
      val expectedErrorMsg: String =
        testCase.expectedErrorMessage.getOrElse(fail("expect a non-empty error message"))
      val unmarshaller = TargetUnmarshaller.CLIENT_UNMARSHALLER
      assertThrow[IllegalArgumentException](expectedErrorMsg) {
        val proto: ClientRequestP = testCase.getClientRequest
        ClientRequest.fromProto(unmarshaller, proto)
        fail(s"Expect $testName to throw an exception, but it succeeded.")
      }
    }
  }

  test("ClientRequest roundtripping") {
    // Test plan: Ensure that the client request class and the proto roundtrip for valid objects.
    val testCases: Seq[ClientRequestP] = CLIENT_REQUEST_TEST_DATA.roundTrippingCases

    for (clusterUri <- Seq(CLUSTER_URI1, CLUSTER_URI2)) {
      // Add the cluster URI to the proto for the test cases that do not have it.
      for (requestProto <- testCases) {
        // Determine the appropriate unmarshaller based on the request type
        val unmarshaller: TargetUnmarshaller = requestProto.subscriberDataP match {
          case SubscriberDataP.ClerkFields(_) =>
            // Clerk requests will be unmarshalled by the client unmarshaller.
            TargetUnmarshaller.CLIENT_UNMARSHALLER
          case SubscriberDataP.SliceletFields(_) =>
            // Slicelet requests will be unmarshalled by an assigner unmarshaller.
            TargetUnmarshaller.createAssignerUnmarshaller(clusterUri)
          case SubscriberDataP.Empty =>
            fail("Unexpected empty SubscriberDataP")
        }

        val request: ClientRequest = ClientRequest.fromProto(unmarshaller, requestProto)
        val roundtrip: ClientRequestP = request.toProto
        val finalRoundtrip: ClientRequest = ClientRequest.fromProto(unmarshaller, roundtrip)
        assert(request == finalRoundtrip)
      }
    }
  }

  test("ClientRequest supportsSerializedAssignment defaults to false") {
    // Test plan: Verify that supportsSerializedAssignment defaults to false when:
    // 1. client_feature_support is omitted entirely
    // 2. client_feature_support is present but empty (defaultInstance)
    val protoWithoutClientFeatureSupport = ClientRequestP(
      target = Some(TargetP(name = Some("softstore"))),
      syncAssignmentState = Some(
        new SyncAssignmentStateP(
          state = SyncAssignmentStateP.State.KnownGeneration(
            new GenerationP(incarnation = Some(10L), number = Some(42L))
          )
        )
      ),
      subscriberDebugName = Some("subscriber"),
      chosenRpcTimeoutMillis = Some(600000L),
      subscriberDataP = ClientRequestP.SubscriberDataP.ClerkFields(new ClientRequestP.ClerkDataP)
    )

    val request1 = ClientRequest.fromProto(
      TargetUnmarshaller.CLIENT_UNMARSHALLER,
      protoWithoutClientFeatureSupport
    )
    assert(!request1.supportsSerializedAssignment)

    val protoWithEmptyClientFeatureSupport = protoWithoutClientFeatureSupport.copy(
      clientFeatureSupport = Some(ClientFeatureSupportP.defaultInstance)
    )
    val request2 = ClientRequest.fromProto(
      TargetUnmarshaller.CLIENT_UNMARSHALLER,
      protoWithEmptyClientFeatureSupport
    )
    assert(!request2.supportsSerializedAssignment)
  }

  test("SliceletData roundtripping") {
    val testData: Seq[SliceletDataP] =
      loadTestData[SliceletDataTestDataP](
        "dicer/common/test/data/slicelet_data_test_data.textproto"
      ).roundTrippingCases

    // Test plan: Ensure that the SliceletData class and the proto roundtrip for a valid object.
    for (data <- testData) {
      assert(SliceletData.fromProto(data, Target("test-target")).toProto == data)
    }
  }

  private val SLICE_LOAD_TEST_DATA: SliceLoadTestDataP =
    loadTestData[SliceLoadTestDataP]("dicer/common/test/data/slice_load_test_data.textproto")

  test("Invalid SliceMetrics proto") {
    // Test plan: verify that the `SliceMetrics.fromProto` method throws an exception when
    // given an invalid proto.
    val invalidCases: Seq[ProtoValidityTestCaseP] = SLICE_LOAD_TEST_DATA.invalidCases

    for (caseP: ProtoValidityTestCaseP <- invalidCases) {
      val sliceLoadProto = caseP.sliceLoad.getOrElse(fail("expect non empty SliceLoadP"))
      val expectedErrorMsg: String =
        caseP.expectedError.getOrElse(fail("expect non empty error message"))
      val debugCaseName: String = caseP.debugName.getOrElse(fail("expect non empty debug name"))

      try {
        SliceMetrics.fromProto(sliceLoadProto)
        fail(s"Expected exception for case: $debugCaseName")
      } catch {
        case exception: IllegalArgumentException =>
          assert(
            exception.getMessage.contains(expectedErrorMsg),
            s"Case $debugCaseName Expected error message '$expectedErrorMsg', " +
            s"but got: ${exception.getMessage}"
          )
      }
    }
  }

  test("SliceMetrics rejects window timestamps outside the allowed range") {
    // Test plan: verify that the `SliceMetrics` constructor accepts the earliest and latest allowed
    // window timestamps and rejects timestamps one second outside them. Do this by creating a
    // SliceMetrics whose window covers the whole allowed range, then ones that start one second too
    // early or end one second too late.
    val minTimestamp: Instant = Instant.ofEpochSecond(SliceMetrics.MIN_WINDOW_EPOCH_SECONDS)
    val maxTimestamp: Instant = Instant.ofEpochSecond(SliceMetrics.MAX_WINDOW_EPOCH_SECONDS)
    def createSliceMetrics(
        windowLowInclusive: Instant,
        windowHighExclusive: Instant): SliceMetrics = {
      SliceMetrics(
        primaryRateLoad = 1.0,
        windowLowInclusive,
        windowHighExclusive,
        slice = "a" -- "c",
        topKeys = Seq.empty,
        numReplicas = 1,
        loadDistributionOpt = None
      )
    }

    val fullRange: SliceMetrics = createSliceMetrics(minTimestamp, maxTimestamp)
    assert(fullRange.windowDuration == SliceMetrics.MAX_WINDOW_EPOCH_SECONDS.seconds)
    assertThrow[IllegalArgumentException]("Window timestamp must be within") {
      createSliceMetrics(minTimestamp.minusSeconds(1), maxTimestamp)
    }
    assertThrow[IllegalArgumentException]("Window timestamp must be within") {
      createSliceMetrics(minTimestamp, maxTimestamp.plusSeconds(1))
    }
  }

  test("SliceMetrics.ageAt") {
    // Test plan: verify that `ageAt` returns how long before `now` the window ended, returns zero
    // for a window that ends after `now`, and caps the age at the largest `FiniteDuration` when
    // `now` is far later than any allowed window timestamp. Do this by calling `ageAt` on one
    // SliceMetrics with each kind of `now`.
    val windowHighExclusive: Instant = Instant.ofEpochSecond(1000)
    val sliceMetrics = SliceMetrics(
      primaryRateLoad = 1.0,
      windowLowInclusive = windowHighExclusive.minusSeconds(60),
      windowHighExclusive,
      slice = "a" -- "c",
      topKeys = Seq.empty,
      numReplicas = 1,
      loadDistributionOpt = None
    )

    assert(sliceMetrics.ageAt(windowHighExclusive.plusMillis(1500)) == 1500.millis)
    assert(sliceMetrics.ageAt(windowHighExclusive) == Duration.Zero)
    assert(sliceMetrics.ageAt(windowHighExclusive.minusSeconds(5)) == Duration.Zero)
    assert(sliceMetrics.ageAt(Instant.MAX) == Duration.fromNanos(Long.MaxValue))
  }

  test("SliceMetrics.slice default value") {
    // Test plan: Verify that when `slice` field is missing in the SliceLoadP proto message,
    // the SliceMetrics can still be successfully parsed from it and the value of `slice` will
    // be a full slice.
    val emptySliceCase: SliceLoadP = SLICE_LOAD_TEST_DATA.getEmptySliceCase

    assert(emptySliceCase.slice.isEmpty)
    assert(SliceMetrics.fromProto(emptySliceCase).slice == Slice.FULL)
  }

  test("SliceMetrics.numReplicas default value") {
    // Test plan: Verify that when `numReplicas` field is missing in the SliceLoadP proto message,
    // the SliceMetrics can still be successfully parsed from it and the value of `numReplicas` will
    // be 1.
    val protoWithoutNumReplicas: SliceLoadP = SLICE_LOAD_TEST_DATA.getEmptyNumReplicasCase

    assert(protoWithoutNumReplicas.numReplicas.isEmpty)
    assert(SliceMetrics.fromProto(protoWithoutNumReplicas).numReplicas == 1)
  }

  test("SliceMetrics roundtripping") {
    // Test plan: Verify that SliceMetrics.fromProto does not throw an exception when given a
    // valid proto, and that the SliceMetrics class and the proto round-trip correctly.
    // Note: Strictly speaking, SliceMetrics.fromProto and SliceMetrics.toProto are not fully
    // symmetric, since an empty slice is represented as a full slice in the proto, and the
    // unspecified numReplicas field defaults to 1. This test is intended to ensure that
    // round-tripping works for the case where the slice is not empty and numReplicas is specified.
    // See `SliceMetrics.slice default value` and `SliceMetrics.numReplicas default value` for
    // the special cases.
    val validCases: Seq[SliceLoadP] = SLICE_LOAD_TEST_DATA.roundTrippingCases

    for (sliceLoadP: SliceLoadP <- validCases) {
      val sliceMetrics = SliceMetrics.fromProto(sliceLoadP)
      val sliceLoadProto: SliceLoadP = sliceMetrics.toProto

      assert(sliceLoadProto == sliceLoadP)
      // Also test that the `toProto` method returns a valid proto.
      assert(SliceMetrics.fromProto(sliceMetrics.toProto) == sliceMetrics)
    }

    // Test combinations of various valid parameters.
    for (primaryRateLoad: Double <- Seq(820.0, 750.0, 430.0, 1024.0, 2048.0);
      topKeys: Seq[KeyLoad] <- Seq(Seq(KeyLoad("apple", 50), KeyLoad("banana", 30)), Seq());
      numReplicas: Int <- Seq(1, 2, 10, 100)) {
      // Get current Instant, but with seconds precision.
      val now = Instant.ofEpochSecond(Instant.now().getEpochSecond)
      val sliceMetrics = SliceMetrics(
        primaryRateLoad,
        windowLowInclusive = now.minusSeconds(1),
        windowHighExclusive = now,
        slice = "a" -- "c",
        topKeys,
        numReplicas,
        loadDistributionOpt = None
      )
      assert(sliceMetrics == SliceMetrics.fromProto(sliceMetrics.toProto))
    }
  }

  test("Invalid ClientResponse") {
    // Test plan: Verify that ClientResponse validation fails with the right exception and the
    // relevant error string (or at least a snippet of it) when given an invalid proto.
    val testCases: Seq[InvalidClientResponseTestCaseP] = CLIENT_RESPONSE_TEST_DATA.invalidCases

    for (testCase <- testCases) {
      val testName: String = testCase.caseName.getOrElse(fail("expect a name for each test case"))
      val expectedErrorMsg: String =
        testCase.expectedErrorMessage.getOrElse(fail("expect a non-empty error message"))
      try {
        ClientResponse.fromProto(testCase.getClientResponse)
        fail(s"Expected exception for case: $testName")
      } catch {
        case exception: IllegalArgumentException =>
          assert(
            exception.getMessage.contains(expectedErrorMsg),
            s"Case $testName Expected error message '$expectedErrorMsg', " +
            s"but got: ${exception.getMessage}"
          )
        case exception: URISyntaxException =>
          assert(
            testName.contains("Invalid redirect URI"), // The specific case that can throw this
            s"Case $testName: unexpected exception thrown for case, $exception"
          )
        case NonFatal(e) =>
          fail(s"Case $testName: unexpected exception thrown for case, $e")
      }
    }
  }

  test("ClientResponse roundtripping") {
    // Test plan: Ensure that the response class and the proto roundtrip for a valid object.
    val testCases: Seq[RoundTrippingTestCaseP] = CLIENT_RESPONSE_TEST_DATA.roundTrippingCases

    for (testCase <- testCases) {
      val caseName: String = testCase.caseName.getOrElse(fail("expect a name for each test case"))
      val responseProto = testCase.getClientResponse
      val response: ClientResponse = ClientResponse.fromProto(responseProto)
      val roundtrip: ClientResponseP = response.toProto
      val finalRoundtrip: ClientResponse = ClientResponse.fromProto(roundtrip)
      assert(
        response == finalRoundtrip,
        s"Roundtrip failed for case: $caseName. " +
        s"Original proto: $responseProto, Roundtrip proto: $roundtrip"
      )
    }
  }

  test("ClientResponse with valid serialized assignment") {
    // Test plan: Ensure that ClientResponse with serialized_known_assignment can be parsed
    // correctly and that the parsed assignment is consistent with the initial one.

    // Create a random assignment and convert to a ClientResponseP.
    val generation: Generation = 43
    val sliceAssignment: SliceAssignment = SliceTestUtils.createRandomSliceAssignment(
      slice = Slice.FULL,
      subslices = Vector.empty,
      generation = generation,
      rng = new scala.util.Random(2)
    )
    val assignment: Assignment = SliceTestUtils.createAssignment(
      generation = generation,
      assignerServiceInfoOpt = None,
      entries = Vector(sliceAssignment)
    )
    val diffAssignment: DiffAssignment = assignment.toDiff(Generation.EMPTY)
    val (_, syncAssignmentStateP): (SyncAssignmentStateP, SyncAssignmentStateP) =
      SyncAssignmentState.KnownAssignment.toCachedProtos(diffAssignment)
    val responseP: ClientResponseP =
      ClientResponse.createProtoWithSyncStateP(syncAssignmentStateP, 10.seconds, Redirect.EMPTY)

    // Parse the response that contains the serialized assignment.
    val response: ClientResponse = ClientResponse.fromProto(responseP)
    response.syncState match {
      case SyncAssignmentState.KnownAssignment(roundTripDiff: DiffAssignment) =>
        assertResult(diffAssignment)(roundTripDiff)
      case SyncAssignmentState.KnownGeneration(_: Generation) =>
        fail("This should be an assignment")
    }
  }

  test("ClientResponse with malformed serialized assignment") {
    // Test plan: Ensure that ClientResponse with malformed serialized_known_assignment throws
    // the appropriate exception when being parsed.
    val serializedAssignment: com.google.protobuf.ByteString =
      ByteString.copyFrom(Array[Byte]('h', 'e', 'l', 'l', 'o'))
    val syncAssignmentStateP: SyncAssignmentStateP = new SyncAssignmentStateP(
      state = SyncAssignmentStateP.State.KnownSerializedAssignment(serializedAssignment)
    )
    val responseP: ClientResponseP =
      ClientResponse.createProtoWithSyncStateP(syncAssignmentStateP, 10.seconds, Redirect.EMPTY)
    assertThrow[InvalidProtocolBufferException]("Protocol message tag had invalid wire type") {
      ClientResponse.fromProto(responseP)
    }
  }

  test("ClientRequest.getClientType") {
    // Test plan: Verify that getClientType returns ClientType.Clerk for a ClientRequest with
    // ClerkData subscriber data and returns ClientType.Slicelet for a ClientRequest with
    // SliceletData subscriber data.
    val clerkRequest = ClientRequest(
      target = Target("test-target"),
      syncAssignmentState = SyncAssignmentState.KnownGeneration(Generation.EMPTY),
      subscriberDebugName = "test-clerk",
      timeout = 10.seconds,
      subscriberData = ClerkData,
      supportsSerializedAssignment = false,
      alternativeTargetOpt = None,
      clusterUriOpt = None,
      regionUriOpt = None
    )

    assert(clerkRequest.getClientType == ClientType.Clerk)

    val sliceletData = SliceletData(
      squid = createTestSquid(CLUSTER_URI1.toString),
      state = SliceletState.Running,
      kubernetesNamespace = "test-namespace",
      attributedMetrics = Vector.empty,
      unattributedMetricsOpt = None,
      keyCardinalityEstimateOpt = None
    )
    val sliceletRequest = ClientRequest(
      target = Target("test-target"),
      syncAssignmentState = SyncAssignmentState.KnownGeneration(Generation.EMPTY),
      subscriberDebugName = "test-slicelet",
      timeout = 10.seconds,
      subscriberData = sliceletData,
      supportsSerializedAssignment = false,
      alternativeTargetOpt = None,
      clusterUriOpt = None,
      regionUriOpt = None
    )

    assert(sliceletRequest.getClientType == ClientType.Slicelet)
  }

  test("ClientRequest drops an unrecognized clusterUriOpt to None") {
    // Test plan: Verify that deserializing drops a cluster_uri that is unset or malformed to None,
    // parsing successfully rather than rejecting the request. Verify this by parsing each dropped
    // cluster uri test case and asserting the cluster URI option is empty.
    val testCases: Seq[ClientRequestP] = CLIENT_REQUEST_TEST_DATA.droppedClusterUriCases

    for (requestProto <- testCases) {
      val parsed: ClientRequest =
        ClientRequest.fromProto(TargetUnmarshaller.CLIENT_UNMARSHALLER, requestProto)
      assert(parsed.clusterUriOpt.isEmpty)
    }
  }

  test("ClientRequest drops an unrecognized regionUriOpt to None") {
    // Test plan: Verify that deserializing drops a region_uri that is unset, malformed, or
    // well-formed but absent from IDM to None, parsing successfully rather than rejecting the
    // request. Verify this by parsing each dropped region URI test case and asserting the region
    // URI option is empty.
    val testCases: Seq[ClientRequestP] = CLIENT_REQUEST_TEST_DATA.droppedRegionUriCases

    for (requestProto <- testCases) {
      val parsed: ClientRequest =
        ClientRequest.fromProto(TargetUnmarshaller.CLIENT_UNMARSHALLER, requestProto)
      assert(parsed.regionUriOpt.isEmpty)
    }
  }

  test("SliceletState.fromProto normalizes UNKNOWN to Running and fires a DEGRADED alert") {
    // Test plan: Verify that SliceletState.fromProto normalizes SliceletDataP.State.UNKNOWN to
    // SliceletState.Running and increments the PrefixLogger error count metric with
    // Severity.DEGRADED and CachingErrorCode.SLICELET_UNKNOWN_PROTO_STATE. This state arises when
    // a Slicelet binary is newer than the Assigner (forward compatibility). Do this by capturing
    // the initial metric value, calling fromProto with UNKNOWN, and asserting that the returned
    // state is Running and the metric was incremented by 1.
    // Setup: Capture the initial metric value before invoking fromProto.
    val initialErrorCount: Int =
      MetricUtils.getPrefixLoggerErrorCount(
        Severity.DEGRADED,
        CachingErrorCode.SLICELET_UNKNOWN_PROTO_STATE,
        ""
      )

    // Verify: UNKNOWN is normalized to Running and the DEGRADED alert metric is incremented.
    val result: SliceletState =
      SliceletState.fromProto(SliceletDataP.State.UNKNOWN, Target("test-target"))
    assert(result == SliceletState.Running)
    assert(
      MetricUtils.getPrefixLoggerErrorCount(
        Severity.DEGRADED,
        CachingErrorCode.SLICELET_UNKNOWN_PROTO_STATE,
        ""
      ) == initialErrorCount + 1
    )
  }

  test("roundtrip key cardinality estimate") {
    // Test plan: Verify that SliceletData round-trips its HyperLogLog key cardinality estimate
    // through SliceletDataP. Do this by adding 1001 keys to an HLL, converting SliceletData to
    // proto and back, and checking that the estimates match.
    val hll = new HyperLogLog()
    for (i <- 0 to 1000) {
      hll.add(ByteString.copyFrom(BigInt(i.toLong).toByteArray))
    }

    val sliceletData = SliceletData(
      squid = createTestSquid(CLUSTER_URI1.toString),
      state = SliceletState.Running,
      kubernetesNamespace = "test-namespace",
      attributedMetrics = Vector.empty,
      unattributedMetricsOpt = None,
      keyCardinalityEstimateOpt = Some(hll)
    )

    val sliceletDataProto = sliceletData.toProto

    val roundtripped = SliceletData.fromProto(sliceletDataProto, Target("test-target"))

    assert(hll.estimate() == roundtripped.keyCardinalityEstimateOpt.get.estimate())
  }

  test("drop malformed key cardinality estimate") {
    // Test plan: Verify that SliceletData.fromProto drops a malformed key cardinality estimate
    // instead of throwing. Do this by replacing the serialized HLL bytes in a valid proto with
    // garbage and checking that keyCardinalityEstimateOpt is empty.
    val sliceletData = SliceletData(
      squid = createTestSquid(CLUSTER_URI1.toString),
      state = SliceletState.Running,
      kubernetesNamespace = "test-namespace",
      attributedMetrics = Vector.empty,
      unattributedMetricsOpt = None,
      keyCardinalityEstimateOpt = Some(new HyperLogLog())
    )

    val sliceletDataProto = sliceletData.toProto.update(
      _.keyCardinalityEstimate.inner := ByteString.copyFrom(Array[Byte](4))
    )

    val roundtripped = SliceletData.fromProto(sliceletDataProto, Target("test-target"))

    assert(roundtripped.keyCardinalityEstimateOpt.isEmpty)
  }
}
