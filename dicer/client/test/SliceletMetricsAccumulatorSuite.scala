package com.databricks.dicer.client
import java.time.Instant

import scala.concurrent.duration.Duration.Inf
import scala.concurrent.{Future}

import com.databricks.dicer.assigner.ProposedAssignment
import com.databricks.dicer.common.testing.SliceTestUtils.{
  createAssignment,
  createRandomProposal,
  createTestSquid,
  toSliceKey
}
import scala.concurrent.duration._
import scala.util.Random
import scala.util.control.NonFatal

import com.databricks.api.proto.dicer.common.ClientRequestP.SliceletDataP.SliceLoadP
import com.databricks.caching.util.{
  CachingErrorCode,
  ExecutorUtil,
  FakeTypedClock,
  MetricUtils,
  RealtimeTypedClock,
  Severity
}
import com.databricks.caching.util.TestUtils
import com.databricks.caching.util.TestUtils.{TestName, assertThrow, loadTestData}
import com.databricks.dicer.client.TestClientUtils.{
  getAttributedLoadMetric,
  getUnattributedLoadMetric
}
import com.databricks.dicer.common.SliceletData.{KeyLoad, LoadDistribution}
import com.databricks.dicer.common.{
  Assignment,
  Generation,
  Incarnation,
  SliceAssignment,
  SliceHelper,
  SliceWithResources,
  SliceletData
}
import com.databricks.dicer.external.{Slice, SliceKey, Target}
import com.databricks.dicer.friend.{SliceMap, Squid}
import com.databricks.dicer.friend.SliceMap.GapEntry
import com.databricks.dicer.common.test.SimpleDiffAssignmentP.SimpleSliceAssignmentP
import com.databricks.dicer.common.test.SliceletLoadAccumulatorTestDataP
import com.databricks.dicer.common.test.SliceletLoadAccumulatorTestDataP.ActionP.Action
import com.databricks.dicer.common.test.SliceletLoadAccumulatorTestDataP.{
  CheckAttributedLoadsP,
  CheckUnattributedLoadP,
  ExpectedSliceInfoP,
  FactoryParameterP,
  ValidCaseP,
  messageCompanion
}
import com.databricks.testing.DatabricksTest
import org.scalatest.TestData

/**
 * Tests for [[SliceletMetricsAccumulator]], driven largely by test cases from .textproto files
 * shared with the Rust implementation.
 */
class SliceletMetricsAccumulatorSuite extends DatabricksTest with TestName {

  /** The basic (non-distribution) test data from .textproto. */
  private val TEST_DATA: SliceletLoadAccumulatorTestDataP =
    loadTestData[SliceletLoadAccumulatorTestDataP](
      "dicer/common/test/data/slicelet_load_accumulator_test_data.textproto"
    )

  /** The load-distribution test data from .textproto. */
  private val DISTRIBUTION_TEST_DATA: SliceletLoadAccumulatorTestDataP =
    loadTestData[SliceletLoadAccumulatorTestDataP](
      "dicer/common/test/data/slicelet_load_accumulator_distribution_test_data.textproto"
    )

  /** The sequence number used by [[getNextUniqueTargetName]]. */
  private var sequenceNumber: Int = 0

  override def beforeEach(testData: TestData): Unit = {
    super.beforeEach(testData)
    SliceletMetrics.forTest.clearAttributedLoadMetric()
    SliceletMetrics.forTest.clearUnattributedLoadMetric()
  }

  /** Returns a target name that no earlier call returned. */
  private def getNextUniqueTargetName: String = {
    sequenceNumber += 1
    s"target-$sequenceNumber"
  }

  /** Performs actions for the accumulator based on the proto. */
  private def performActions(
      accumulator: SliceletMetricsAccumulator,
      target: Target,
      fakeClock: FakeTypedClock,
      startTime: Instant,
      validCase: ValidCaseP): Unit = {

    // Track the last recorded unattributed / total attributed load for decay checks, updated in
    // `CheckUnattributedLoad` and `CheckAttributedLoads`.
    var lastUnattributedLoadOpt: Option[Double] = None
    var lastTotalAttributedLoadOpt: Option[Double] = None

    for (actionProto <- validCase.actions) {
      actionProto.action match {
        case Action.IncrementPrimaryLoad(proto) =>
          // Default to MIN if no key is specified.
          val key: SliceKey = proto.bytesKey.map(SliceKey.fromRawBytes).getOrElse(SliceKey.MIN)
          accumulator.incrementPrimaryRateBy(key, proto.getValue)

        case Action.AdvanceClock(proto) =>
          // The default advance time is 1 second.
          fakeClock.advanceBy(proto.seconds.getOrElse(1).toLong.seconds)

        case Action.ChangeAssignment(proto) =>
          val assignment: Assignment = createAssignment(
            generation = Generation.fromProto(proto.getGeneration),
            assignerServiceInfoOpt = None,
            entries = proto.newAssignment.map((proto: SimpleSliceAssignmentP) => {
              val sliceWithResources: SliceWithResources = SliceWithResources(
                slice = SliceHelper.fromProto(proto.getSlice),
                resources = proto.resources.map(createTestSquid(_)).toSet
              )
              SliceAssignment(
                sliceWithResources,
                Generation.fromProto(proto.getGeneration),
                subsliceAnnotationsByResource = Map.empty,
                primaryRateLoadOpt = proto.primaryRateLoadOpt
              )
            })
          )
          val squid: Squid = createTestSquid(proto.getCurrentSquid)

          accumulator.onAssignmentChanged(squid, assignment)

        case Action.CheckUnattributedLoad(proto) =>
          lastUnattributedLoadOpt = Some(
            checkUnattributedLoad(accumulator, target, proto, lastUnattributedLoadOpt)
          )

        case Action.CheckAttributedLoads(proto) =>
          lastTotalAttributedLoadOpt = Some(
            checkAttributedLoads(accumulator, target, proto, startTime, lastTotalAttributedLoadOpt)
          )

        case action => fail(s"unknown action $action")
      }
    }
    verifyNoUnexpectedCachingErrors(target)
  }

  /** Verifies that there are no unexpected caching errors for load reporting. */
  private def verifyNoUnexpectedCachingErrors(target: Target): Unit = {
    for (severity: Severity <- Seq(Severity.DEGRADED, Severity.CRITICAL)) {
      val errorCount: Int = MetricUtils.getPrefixLoggerErrorCount(
        severity,
        CachingErrorCode.SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
        prefix = target.toString
      )
      assert(errorCount == 0)
    }
  }

  /** Checks the unattributed load based on the proto data, and returns the load. */
  private def checkUnattributedLoad(
      accumulator: SliceletMetricsAccumulator,
      target: Target,
      proto: CheckUnattributedLoadP,
      lastRecordedLoadOpt: Option[Double]): Double = {
    val debugMessage: String =
      "Debugging hint: " + proto.debugMsg.getOrElse(fail("expected debug message"))
    val (_, unattributedMetrics): (_, SliceletData.SliceMetrics) = accumulator.readSliceMetrics()

    proto.expectedValue.map { expected: Double =>
      assert(unattributedMetrics.primaryRateLoad == expected, debugMessage)
    }

    if (proto.getExpectedDecay) {
      // Verify that the unattributed load has decayed since the last check.
      val lastRecordedLoad: Double =
        lastRecordedLoadOpt.getOrElse(fail("last unattributed load not set"))
      assert(unattributedMetrics.primaryRateLoad < lastRecordedLoad, debugMessage)
    }

    proto.expectedCounterValue.map { expected: Long =>
      assert(getUnattributedLoadMetric(target) == expected)
    }

    assert(
      unattributedMetrics.loadDistributionOpt.isEmpty,
      s"$debugMessage: unattributed load must not include a distribution"
    )

    // Return the primary rate load for further assertions (like decay check) if needed.
    unattributedMetrics.primaryRateLoad
  }

  /**
   * Checks the attributed loads based on the proto data, and returns the sum load across all
   * attributed Slices.
   */
  private def checkAttributedLoads(
      accumulator: SliceletMetricsAccumulator,
      target: Target,
      proto: CheckAttributedLoadsP,
      startTime: Instant,
      lastRecordedTotalLoadOpt: Option[Double]): Double = {
    val debugMessage: String = proto.debugMsg.getOrElse(fail("expected debug message"))
    val (attributedMetrics, _): (Seq[SliceletData.SliceMetrics], _) = accumulator.readSliceMetrics()

    proto.expectedSize.map { expected: Long =>
      assert(attributedMetrics.length == expected, debugMessage)
    }

    // Compare the expected slice info with the actual attributed loads.
    if (proto.expectedSliceInfo.nonEmpty) {
      assert(proto.expectedSliceInfo.length == attributedMetrics.length)
      attributedMetrics.zip(proto.expectedSliceInfo).map {
        case (actualLoad: SliceletData.SliceMetrics, expected: ExpectedSliceInfoP) =>
          // Verify the slices match.
          assert(
            actualLoad.slice == SliceHelper.fromProto(expected.getSlice),
            debugMessage
          )
          expected.approximatePrimaryLoad.map { approximate: Double =>
            // Verify the primary rate load is approximately equal to the expected value, allowing
            // a 0.1 margin of error.
            assert(actualLoad.primaryRateLoad > approximate - 0.1, debugMessage)
            assert(actualLoad.primaryRateLoad < approximate + 0.1, debugMessage)
          }

          if (expected.topSliceKeys.nonEmpty) {
            val topSliceKeys: Set[SliceKey] = expected.topSliceKeys.map { bytes =>
              SliceKey.fromRawBytes(bytes)
            }.toSet
            val actual: Set[SliceKey] = actualLoad.topKeys.map((_: KeyLoad).key).toSet
            assert(
              actual == topSliceKeys,
              s"$debugMessage: expected top keys $topSliceKeys but got $actual"
            )
          }

          val expectedDistributionOpt: Option[LoadDistribution] =
            expected.expectedLoadDistribution.map(LoadDistribution.fromProto)
          val distributionsMatch: Boolean =
            (actualLoad.loadDistributionOpt, expectedDistributionOpt) match {
              case (None, None) => true
              case (Some(actual: LoadDistribution), Some(expected: LoadDistribution)) =>
                val sameLengthAndMaxError: Boolean =
                  math.abs(actual.maxErrorFraction - expected.maxErrorFraction) <= 1e-9 &&
                  actual.points.size == expected.points.size
                // Allow floating-point rounding in cumulative fractions from EWMA amplification
                // and normalization.
                val samePoints: Boolean = actual.points.zip(expected.points).forall {
                  case (
                      actualPoint: LoadDistribution.CdfPoint,
                      expectedPoint: LoadDistribution.CdfPoint
                      ) =>
                    val fractionDiff: Double =
                      actualPoint.cumulativeLoadFraction - expectedPoint.cumulativeLoadFraction
                    actualPoint.key == expectedPoint.key && math.abs(fractionDiff) <= 1e-9
                }
                sameLengthAndMaxError && samePoints
              case _ => false
            }
          assert(
            distributionsMatch,
            s"$debugMessage: Slice ${actualLoad.slice}: expected distribution " +
            s"$expectedDistributionOpt, but got ${actualLoad.loadDistributionOpt}"
          )
      }
    }

    val actualTotalLoad: Double =
      attributedMetrics.map((_: SliceletData.SliceMetrics).primaryRateLoad).sum
    if (proto.getExpectedDecay) {
      // Verify that the unattributed load has decayed since the last check.
      val lastRecordedTotalLoad: Double =
        lastRecordedTotalLoadOpt.getOrElse(fail("last total attributed load not set"))
      assert(actualTotalLoad < lastRecordedTotalLoad, debugMessage)
    }

    proto.expectedCounterValue.map { expected: Long =>
      assert(getAttributedLoadMetric(target) == expected)
    }

    if (proto.expectedLoads.nonEmpty) {
      val expectedAttributedLoads: Seq[SliceletData.SliceMetrics] =
        proto.expectedLoads.map { expectedLoad: SliceLoadP =>
          SliceletData.SliceMetrics.forTest
            .SliceMetricsFromProto(expectedLoad)
            .copy(
              // Adjust the window times to match the start time of the test.
              windowLowInclusive = Instant.ofEpochMilli(
                startTime.toEpochMilli + expectedLoad.getWindowLowInclusiveSeconds * 1000
              ),
              windowHighExclusive = Instant.ofEpochMilli(
                startTime.toEpochMilli + expectedLoad.getWindowHighExclusiveSeconds * 1000
              )
            )
        }

      // Compare the attributed loads read from the accumulator with the expected ones, ignoring
      // the ordering of top keys.
      assert(attributedMetrics.length == expectedAttributedLoads.length)
      attributedMetrics.zip(expectedAttributedLoads).map {
        case (actual, expect) =>
          assert(actual.slice == expect.slice, debugMessage)
          assert(actual.primaryRateLoad == expect.primaryRateLoad, debugMessage)
          assert(actual.numReplicas == expect.numReplicas, debugMessage)
          assert(
            actual.windowLowInclusive == expect.windowLowInclusive,
            debugMessage
          )
          assert(
            actual.windowHighExclusive == expect.windowHighExclusive,
            debugMessage
          )
          // Compare top keys, ignoring the order.
          assert(actual.topKeys.toSet == expect.topKeys.toSet, debugMessage)
      }
    }

    // Return the total primary rate load for further assertions (like decay check) if needed.
    actualTotalLoad
  }

  /** Runs a series of valid cases. */
  private def runValidCases(validCases: Seq[ValidCaseP]): Unit = {
    for (validCase <- validCases) {
      val target = Target(getNextUniqueTargetName)
      val fakeClock = new FakeTypedClock

      // Resolve the factory parameters for SliceletMetricsAccumulator.
      val (cdfPointBudget, maxKeyLengthBytes): (Int, Int) = validCase.factoryParameterOpt match {
        case Some(factoryParameter: FactoryParameterP) =>
          val cdfPointBudget: Int =
            factoryParameter.cdfPointBudget.getOrElse(fail("cdf_point_budget is required")).toInt
          val maxKeyLengthBytes: Int = factoryParameter.maxKeyLengthBytes
            .getOrElse(fail("max_key_length_bytes is required"))
            .toInt
          (cdfPointBudget, maxKeyLengthBytes)
        // Empty factory parameters config means using default parameters as follows.
        case None => (0, Int.MaxValue)
      }

      val accumulator = new SliceletMetricsAccumulator(
        fakeClock,
        target,
        new SliceletMetrics(target),
        cdfPointBudget,
        maxKeyLengthBytes
      )
      val testName: String =
        validCase.name.getOrElse(fail("expected test name for valid case"))
      val startTime: Instant = fakeClock.instant()

      try {
        performActions(accumulator, target, fakeClock, startTime, validCase)
      } catch {
        case NonFatal(e) =>
          fail(s"expected no exception for test case $testName, but got ${e.getMessage}")
      }
    }
  }

  test("Basic valid cases") {
    // Test plan: Verify that SliceletMetricsAccumulator correctly handles basic valid cases that do
    // not create load distributions -- no exceptions thrown and all actions execute successfully.
    runValidCases(TEST_DATA.validCases)
  }

  test("Load distribution cases") {
    // Test plan: Check CDF points, error bounds, and total load against the shared
    // Scala/Rust cases.
    runValidCases(DISTRIBUTION_TEST_DATA.validCases)
  }

  test("Zero max key length is rejected") {
    // Test plan: Verify that a zero maxKeyLengthBytes is rejected by the SliceletMetricsAccumulator
    // constructor.
    val target = Target(getNextUniqueTargetName)
    assertThrow[IllegalArgumentException]("max_key_length_bytes must be positive") {
      new SliceletMetricsAccumulator(
        new FakeTypedClock,
        target,
        new SliceletMetrics(target),
        cdfPointBudget = 0,
        maxKeyLengthBytes = 0
      )
    }
  }

  test("Unattributed top keys exceeding max length are dropped") {
    // Test plan: Record unattributed load for a key at the length limit and an oversized key.
    // Verify that both count toward total load, only the shorter key is reported, and the longer
    // key fires an alert. Check the retained key's contribution again after a half-life.
    val target = Target(getNextUniqueTargetName)
    val fakeClock = new FakeTypedClock
    val accumulator = new SliceletMetricsAccumulator(
      fakeClock,
      target,
      new SliceletMetrics(target),
      cdfPointBudget = 0,
      maxKeyLengthBytes = 4
    )

    accumulator.incrementPrimaryRateBy(toSliceKey("wxyz"), value = 1)
    accumulator.incrementPrimaryRateBy(toSliceKey("wxyzab"), value = 1)

    // Advance the time to pass the buffer so that the incremented load will be reported by the
    // accumulator.
    fakeClock.advanceBy(1.second)

    val (attributed, unattributed): (Vector[SliceletData.SliceMetrics], SliceletData.SliceMetrics) =
      accumulator.readSliceMetrics()
    assert(attributed.isEmpty)
    assert(math.abs(unattributed.primaryRateLoad - 2.0) <= 1e-9)
    // Only the key within the limit is reported.
    assert(unattributed.topKeys.map((_: KeyLoad).key) == Seq(toSliceKey("wxyz")))
    assert(math.abs(unattributed.topKeys.head.underestimatedPrimaryRateLoad - 2.0) <= 1e-9)

    // Oversized keys do not affect the relative contributions of retained top keys.
    fakeClock.advanceBy(119.seconds)
    accumulator.incrementPrimaryRateBy(toSliceKey("wxyz"), value = 1)
    fakeClock.advanceBy(1.second)
    val (_, afterDecay): (Vector[SliceletData.SliceMetrics], SliceletData.SliceMetrics) =
      accumulator.readSliceMetrics()
    assert(
      math.abs(
        afterDecay.topKeys.head.underestimatedPrimaryRateLoad /
        afterDecay.primaryRateLoad - 1.0
      ) <= 1e-9
    )

    // Only the longer key fires an alert.
    val keyTooLongAlertCount: Int = MetricUtils.getPrefixLoggerErrorCount(
      Severity.DEGRADED,
      CachingErrorCode.SLICELET_LOAD_ACCUMULATOR_KEY_TOO_LONG,
      prefix = target.toString
    )
    assert(keyTooLongAlertCount == 1)
  }

  test("SliceletMetricsAccumulator is thread-safe") {
    // Test plan: Verify that `SliceletMetricsAccumulator` is thread-safe by issuing many concurrent
    // calls to **all** public methods, and checking that
    //  - the final assignment has the highest generation number.
    //  - execution completes with no deadlocks or exceptions.

    // Setup: Use randomness in the test, but log the seed, so that test failures can be repro'd.
    val seed: Long = Random.nextLong()
    logger.info(s"Creating RNG with seed $seed")
    val rng = new Random(seed)
    val ec = ExecutorUtil.createContextPropagatingExecutionContext(getSafeName + "-Executor", 8)

    val target = Target(getSafeName)

    val squids =
      IndexedSeq(createTestSquid("s-00"), createTestSquid("s-01"), createTestSquid("s-02"))

    // The test assumes that the squid of the current Slicelet (i.e. SliceletMetricsAccumulator) is
    // squid1.
    val currentSquid = squids(1)

    // SliceletMetricsAccumulator does not take a Squid as an argument, but its
    // `onAssignmentChanged` method does. In production, the Squid is immutable and has the same
    // lifetime as the Slicelet, so we just need to ensure that every time we call
    // `onAssignmentChanged`, we pass the currentSquid.
    val accumulator = new SliceletMetricsAccumulator(
      RealtimeTypedClock,
      target,
      new SliceletMetrics(target),
      cdfPointBudget = 100,
      maxKeyLengthBytes = 64
    )

    // Setup: create a random array with 1000 unique generation numbers.
    // Ensure generations are unique to avoid non-deterministic behavior when multiple assignments
    // have the same highest generation.
    val numbers: Seq[Int] = 1 to 1000
    val shuffledNumbers = Random.shuffle(numbers)

    val generations: Array[Generation] =
      shuffledNumbers.map((number: Int) => Generation(Incarnation(42), number)).toArray

    // Setup: create a random assignment for each generation.
    val randomAssignments: Array[Assignment] = generations.map { generation =>
      ProposedAssignment(
        predecessorOpt = None,
        sliceMap = createRandomProposal(
          numSlices = 10,
          resources = squids,
          numMaxReplicas = 3,
          rng = rng
        ),
        assignerServiceInfoOpt = None
      ).commit(
        isFrozen = false,
        generation = generation
      )
    }

    // Setup: concurrently executes all methods:
    //  - reports load on the current Squid,
    //  - updates the assignment,
    //  - reads load.
    val futures: Seq[Future[Unit]] = (1 to generations.length * 100).map { i =>
      Future {
        // Try to report load on various keys
        accumulator.incrementPrimaryRateBy(key = i % 100, value = 1)
        if (i % 100 == 0) {
          val assignment = randomAssignments(i / 100 - 1)
          accumulator.onAssignmentChanged(currentSquid, assignment)
        } else if (i % 100 == 66) {
          // Periodically read load to exercise the read path
          accumulator.readSliceMetrics()
        }
        () // returns nothing
      }(ec)
    }

    // Should complete without deadlocks or exceptions
    TestUtils.awaitResult(Future.sequence(futures)(implicitly, ec), Inf)

    val (attributed_loads, _): (Vector[SliceletData.SliceMetrics], _) =
      accumulator.readSliceMetrics()

    // Get the assigned slice map for this Squid from the accumulator.
    val assignedSlicesMap: SliceMap[GapEntry[Slice]] =
      SliceMap.createFromOrderedDisjointEntries(
        attributed_loads.map { (_: SliceletData.SliceMetrics).slice },
        slice => slice // each entry is already a Slice, so return it as-is
      )

    // Gets the assignment with the highest generation number.
    val highestGenerationAssignment: Assignment =
      randomAssignments.maxBy((_: Assignment).generation)

    // Verify that the final assigned slices matches the assignment with the highest generation.
    val expectedAssignedSlices: Seq[Slice] =
      highestGenerationAssignment
        .getAssignedSliceAssignments(currentSquid)
        .map((_: SliceAssignment).slice)

    val expectedAssignedSlicesMap: SliceMap[GapEntry[Slice]] =
      SliceMap.createFromOrderedDisjointEntries(
        expectedAssignedSlices,
        slice => slice // each entry is already a Slice, so return it as-is
      )

    // Compare the two slice maps by checking that they have the same entries
    assert(assignedSlicesMap.entries.size == expectedAssignedSlicesMap.entries.size)
    assert(
      assignedSlicesMap == expectedAssignedSlicesMap,
      s"expected $expectedAssignedSlicesMap, but got $assignedSlicesMap"
    )
  }
}
