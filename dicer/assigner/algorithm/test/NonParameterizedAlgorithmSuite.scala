package com.databricks.dicer.assigner.algorithm

import scala.concurrent.duration._

import com.databricks.api.proto.dicer.external.LoadBalancingMetricConfigP.ImbalanceToleranceHintP
import com.databricks.caching.util.TestUtils.assertThrow
import com.databricks.dicer.assigner.{ProposedAssignment, ProposedSliceAssignment}
import com.databricks.dicer.assigner.config.{ChurnConfig, InternalTargetConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.{
  KeyReplicationConfig,
  LoadBalancingConfig,
  LoadBalancingMetricConfig,
  ReplicationThresholdOverride,
  SizeLimitMetricConfig
}
import com.databricks.dicer.common.{Assignment, Generation, SliceAssignment, SliceWithResources}
import com.databricks.dicer.common.SliceKeyHelper.RichSliceKey
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
  ProposedAssignmentEntry,
  ProposedSliceAssignmentFluent,
  SliceAssignmentSliceFluent,
  assertDesirableAssignmentProperties,
  createAssignment,
  createLooseGeneration,
  createProposal,
  createResources,
  toProposedAssignmentEntry,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.{Slice, SliceKey, Target}
import com.databricks.dicer.friend.{SliceMap, Squid}

/** Tests which are not parameterized over different key replication configs. */
class NonParameterizedAlgorithmSuite extends AlgorithmSuiteBase {

  /**
   * A steady-state assignment for the size split tests.
   *
   * @param resources The resources the assignment is on.
   * @param predecessor The assignment: each resource has 40 Slices, between the minimum and
   *                    maximum average Slice replicas per resource, so that neither the
   *                    minimum-replicas split nor the merge phase changes the Slices.
   * @param sizeHeavySlice The only Slice with size.
   * @param sizeMap The sizes: all of the size is spread uniformly over `sizeHeavySlice`.
   */
  private case class SizeSplitScenario(
      resources: Resources,
      predecessor: Assignment,
      sizeHeavySlice: Slice,
      sizeMap: SizeMap)

  /** Returns a new [[SizeSplitScenario]]. */
  private def createSizeSplitScenario(): SizeSplitScenario = {
    val numResources: Int = 10
    val slicesPerResource: Int = 40
    assert(slicesPerResource > Algorithm.MIN_AVG_SLICE_REPLICAS)
    assert(slicesPerResource < Algorithm.MAX_AVG_SLICE_REPLICAS)
    val resources: Resources = createResources((0 until numResources).map { i: Int =>
      s"resource$i"
    }: _*)
    // Resource i gets the keys from "i" up to "i + 1", subdivided into `slicesPerResource` Slices.
    val entries: Seq[ProposedAssignmentEntry] = (0 until numResources).map { i: Int =>
      val low: SliceKey = if (i == 0) SliceKey.MIN else toSliceKey(i.toString)
      val range: Slice =
        if (i == numResources - 1) low -- ∞ else low -- toSliceKey((i + 1).toString)
      (range -> Seq(s"resource$i")).subdivide(slicesPerResource)
    }
    val predecessor: Assignment = commitProposal(
      ProposedAssignment(
        predecessorOpt = None,
        sliceMap = createProposal(entries.head, entries.tail: _*),
        assignerServiceInfoOpt = None
      )
    )
    val sizeHeavySlice: Slice =
      predecessor.sliceAssignments(numResources * slicesPerResource / 2).slice
    val sizeMap: SizeMap =
      SizeMap.newBuilder().putSize(SizeMap.Entry(sizeHeavySlice, 500.0)).build()
    SizeSplitScenario(resources, predecessor, sizeHeavySlice, sizeMap)
  }

  test("Reassigns slices from unhealthy to healthy resources: multiple asn rounds") {
    // Test plan: Verify that the algorithm reassigns slices from unhealthy to healthy resources
    // across multiple rounds of assignment generation.
    //
    // Verify this with the following schedule of available resources:
    //
    // - resource0, resource1, resource2             (start with 3 healthy resources)
    // -            resource1,          , resource3  (two resources become unhealthy + new resource)
    // - resource0, resource1,          , resource3  (unhealthy resource comes back)
    // - resource0, resource1                        (new resource becomes unhealthy)
    //
    // Verify at each step that the set of slices is assigned to the current set of healthy
    // resources (and generally satisfies desirable properties).
    val targetConfig: InternalTargetConfig = defaultTargetConfig
    var resources: Resources = createResources("resource0", "resource1", "resource2")
    val assignment1: Assignment =
      generateInitialAssignment(target, resources, targetConfig.keyReplicationConfig)
    assertDesirableAssignmentProperties(targetConfig, assignment1, resources)

    // Remove (i.e. make unhealthy) resource1, resource2, add resource3.
    resources = createResources("resource1", "resource3")
    // Load doesn't matter for this test.
    val loadMap: LoadMap = LoadMap.UNIFORM_LOAD_MAP
    val assignment2: Assignment =
      generateAssignment(target, targetConfig, resources, assignment1, loadMap)
    assertDesirableAssignmentProperties(targetConfig, assignment2, resources)

    // Add back resource0.
    resources = createResources("resource0", "resource1", "resource3")
    val assignment3: Assignment =
      generateAssignment(target, targetConfig, resources, assignment2, loadMap)
    assertDesirableAssignmentProperties(targetConfig, assignment3, resources)

    // Remove resource3.
    resources = createResources("resource0", "resource1")
    val assignment4: Assignment =
      generateAssignment(target, targetConfig, resources, assignment2, loadMap)
    assertDesirableAssignmentProperties(targetConfig, assignment4, resources)
  }

  test("Resource effective load is zero when all slices are removed") {
    // Test plan: Verify that the effective load tracked for a resource is computed to be zero when
    // all of the slices assigned to it are removed. Verify this by creating an assignment where
    // slices are assigned to pod0 and pod1 in an alternating fashion, the slices assigned to pod0
    // are very slightly hotter than the slices assigned to pod1, and where the total number of
    // slices exceeds the max so that the algo merges all pairs of slices away from pod1. Check that
    // even when the min desired load is Double.MinPositiveValue (the algo uses
    // Double.MinPositiveValue to ensure it always assigns all resources at least once slice when
    // the min desired load is effectively zero) the algo still assigns slices to pod1, confirming
    // that pod1's load was zero after all slices were removed, causing the algorithm to assign
    // slices to it.
    //
    // This is a regression test for a bug where the load of a resource after all slices were
    // removed would be non-zero and greater than Double.MinPositiveValue due to floating point
    // errors, causing the algorithm to think it didn't need to migrate anything to it in the
    // migration phase when min desired load was effectively zero.

    val proposedAsnBuilder = Vector.newBuilder[ProposedAssignmentEntry]
    var prevKey: SliceKey = ""
    val resource1: Squid = "pod0"
    val resource2: Squid = "pod1"
    val resources: Resources = Resources.create(Seq(resource1, resource2))
    // Algo allows up to 64 slices per resource. Creating 256 over 2 resources will cause it to
    // merge until there are 128 slices.
    for (index <- 0 until 256) {
      val slice: Slice = (prevKey -- index)
      if (index % 2 == 0) {
        proposedAsnBuilder += ((prevKey -- index) -> Seq(resource1)).withPrimaryRateLoad(10.00001)
      } else {
        proposedAsnBuilder += ((prevKey -- index) -> Seq(resource2)).withPrimaryRateLoad(9.99999)
      }
      prevKey = slice.highExclusive.asFinite
    }
    proposedAsnBuilder += ((prevKey -- ∞) -> Seq(resource1)).withPrimaryRateLoad(10.00001)
    val proposedAsn = proposedAsnBuilder.result()
    val predecessor: Assignment =
      commitProposal(
        ProposedAssignment(
          predecessorOpt = None,
          sliceMap = createProposal(proposedAsn.head, proposedAsn.tail: _*),
          assignerServiceInfoOpt = None
        )
      )
    // Setting maxLoadHint to Int.MaxValue here to ensure that min desired load gets computed as
    // effectively zero (Double.MinPositiveValue to ensure that at least something gets assigned to
    // all resources).
    val config: InternalTargetConfig =
      createConfigForLoadBalancing(
        ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        maxLoadHint = Int.MaxValue
      )

    val loadMap = LoadMap
      .newBuilder()
      .putLoad(
        predecessor.sliceAssignments.map { sliceAssignment: SliceAssignment =>
          LoadMap.Entry(sliceAssignment.slice, sliceAssignment.primaryRateLoadOpt.getOrElse(0))
        }: _*
      )
      .build()
    val result: Assignment =
      generateAssignment(target, config, resources, predecessor, loadMap)
    assert(result.assignedResources == resources.availableResources)
  }

  test("Ramp up with no load reported and default load balancing configuration") {
    // Test plan: Verify that the algorithm produces valid assignments that are well-balanced and
    // doesn't crash when no load is reported. Verify this by simulating ramping up then ramping
    // down the number of pods in an assignment to give the code some exercise.
    //
    // This test models a default configured application which is ramping up but not yet reporting
    // any load. In this case the application will have the default load balancing configuration
    // which applies a uniform load reservation amounting to 1% of the configured maxLoadHint.

    val targetConfig: InternalTargetConfig =
      createConfigForLoadBalancing(ChurnConfig.DEFAULT, maxLoadHint = 100)
    val loadMap = LoadMap.newBuilder().build()
    assert(loadMap.getLoad(Slice.FULL) == 0.0)

    // Create an initial assignment with 2 resources. We use `assertDesirableAssignmentProperties`,
    // which accounts for the uniform-load reservation, to verify that the assignments generated in
    // this test are well balanced.
    val assignment1: Assignment =
      generateInitialAssignment(target, createNResources(2), targetConfig.keyReplicationConfig)
    assertDesirableAssignmentProperties(targetConfig, assignment1, createNResources(2))

    // Update the assignment to include 4 resources.
    val assignment2: Assignment =
      generateAssignment(target, targetConfig, createNResources(4), assignment1, loadMap)
    assertDesirableAssignmentProperties(targetConfig, assignment2, createNResources(4))

    // Update the assignment to include 3 resources.
    val assignment3: Assignment =
      generateAssignment(target, targetConfig, createNResources(3), assignment2, loadMap)
    assertDesirableAssignmentProperties(targetConfig, assignment3, createNResources(3))
  }

  test("Algorithm.Config computes the expected split threshold") {
    // Test plan: Verify that Algorithm.Config computes the appropriate split threshold based on the
    // target's maxLoadHint, imbalanceToleranceHint and the average load per resource. Verify this
    // by constructing several such configs and checking that the computed split threshold meets
    // expectations.

    case class TestCase(
        maxLoadHint: Double,
        imbalanceToleranceHintP: ImbalanceToleranceHintP,
        totalLoad: Double,
        numResources: Int,
        expectedSplitThreshold: Double)
    val testCases = Seq[TestCase](
      // Total load is well below maxLoadHint * numResources. Using the default imbalance tolerance
      // hint, the split threshold should be 10% of maxLoadHint.
      TestCase(
        maxLoadHint = 100.0,
        imbalanceToleranceHintP = ImbalanceToleranceHintP.DEFAULT,
        totalLoad = 1000.0,
        numResources = 20,
        expectedSplitThreshold = 10.0
      ),
      // As above, but with TIGHT tolerance. The split threshold should be 2.5% of maxLoadHint.
      TestCase(
        maxLoadHint = 100.0,
        imbalanceToleranceHintP = ImbalanceToleranceHintP.TIGHT,
        totalLoad = 1000.0,
        numResources = 20,
        expectedSplitThreshold = 2.5
      ),
      // As above, but with LOOSE tolerance. The split threshold should be 40% of maxLoadHint.
      TestCase(
        maxLoadHint = 100.0,
        imbalanceToleranceHintP = ImbalanceToleranceHintP.LOOSE,
        totalLoad = 1000.0,
        numResources = 20,
        expectedSplitThreshold = 40.0
      ),
      // When the total load exceeds maxLoadHint * numResources, the split threshold should be
      // relative to the actual average load per resource. Using the default imbalance tolerance,
      // the split threshold should be 10% of the average load per resource.
      TestCase(
        maxLoadHint = 10.0,
        imbalanceToleranceHintP = ImbalanceToleranceHintP.DEFAULT,
        totalLoad = 1000.0,
        numResources = 20,
        expectedSplitThreshold = 5.0
      )
    )
    for (testCase <- testCases) {
      val loadBalancingMetricConfig = LoadBalancingMetricConfig(
        imbalanceToleranceHint = testCase.imbalanceToleranceHintP,
        maxLoadHint = testCase.maxLoadHint
      )
      val loadBalancingConfig = LoadBalancingConfig(
        loadBalancingInterval = 1.minute, // does not affect the current test case
        ChurnConfig.DEFAULT,
        primaryRateMetric = loadBalancingMetricConfig
      )
      val config = Algorithm.Config.create(
        target = Target(getSafeName),
        loadBalancingConfig,
        KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
        testCase.numResources,
        testCase.totalLoad
      )
      assert(
        config.desiredLoadRange.splitThreshold == testCase.expectedSplitThreshold,
        s"unexpected split threshold for test case: $testCase"
      )
    }
  }

  test("calculateDesiredLoadRange requires number of resources to be positive") {
    // Test plan: Verify that `calculateDesiredLoadRange` checks that the number of resources is
    // positive.
    val targetConfig: InternalTargetConfig =
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1)

    assertThrow[IllegalArgumentException]("numResources must be positive") {
      Algorithm.calculateDesiredLoadRange(
        targetConfig.loadBalancingConfig,
        numResources = 0,
        totalAdjustedLoad = 1.0
      )
    }
    assertThrow[IllegalArgumentException]("numResources must be positive") {
      Algorithm.calculateDesiredLoadRange(
        targetConfig.loadBalancingConfig,
        numResources = -1,
        totalAdjustedLoad = 1.0
      )
    }

    Algorithm.calculateDesiredLoadRange(
      targetConfig.loadBalancingConfig,
      numResources = 1,
      totalAdjustedLoad = 1.0
    )
  }

  test("applyDesiredSizeLimit relaxes the size limit hint when it cannot be honored") {
    // Test plan: Verify that the maximum desired size per resource is the size limit hint unless
    // the average size per resource with headroom exceeds it. Do this by applying the size limit to
    // mutable assignments with total sizes on both sides of that boundary, and checking the
    // maximum desired size that each assignment records.
    val resources: Resources = createResources((0 until 10).map { i: Int =>
      s"resource$i"
    }: _*)
    val generation: Generation = createLooseGeneration(42)
    // A single Slice with one replica, so the total target size is the size of that Slice.
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      Seq(("" -- ∞) @@ generation -> Seq("resource0"))
    )
    val targetConfig: InternalTargetConfig = defaultTargetConfig.copy(
      loadBalancingConfig = defaultTargetConfig.loadBalancingConfig.copy(
        primaryGaugeMetricOpt = Some(SizeLimitMetricConfig(sizeLimitHint = 100))
      )
    )
    val config: Algorithm.Config =
      createAlgorithmConfig(targetConfig, resources, LoadMap.UNIFORM_LOAD_MAP)

    // Returns the maximum desired size that an assignment with `totalTargetSize` records.
    def maxDesiredSizeOpt(totalTargetSize: Double): Option[Double] = {
      val sizeMap: SizeMap =
        SizeMap.newBuilder().putSize(SizeMap.Entry(Slice.FULL, totalTargetSize)).build()
      val assignment: MutableAssignment =
        createMutableAssignment(predecessor, resources, LoadMap.UNIFORM_LOAD_MAP, Some(sizeMap))
      assignment.lockReplicaCounts()
      Algorithm.applyDesiredSizeLimit(config, assignment)
      assignment.getMaxDesiredSizeOpt
    }

    assertResult(Some(100))(maxDesiredSizeOpt(totalTargetSize = 0)) // average size 0
    assertResult(Some(100))(maxDesiredSizeOpt(totalTargetSize = 800)) // average size 80
    assertResult(Some(120))(maxDesiredSizeOpt(totalTargetSize = 1000)) // average size 100
  }

  test("applyDesiredSizeLimit leaves size limits off without a size limit config") {
    // Test plan: Verify that a target without a size limit config gets no maximum desired size,
    // so heat stays equal to load. Do this by applying the size limit with the default target
    // config, which has no size limit config, to an assignment that has sizes, and checking that
    // the assignment records no maximum desired size.
    val resources: Resources = createResources("resource0", "resource1")
    val generation: Generation = createLooseGeneration(42)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      Seq(("" -- ∞) @@ generation -> Seq("resource0"))
    )
    assert(defaultTargetConfig.loadBalancingConfig.primaryGaugeMetricOpt.isEmpty)
    val config: Algorithm.Config =
      createAlgorithmConfig(defaultTargetConfig, resources, LoadMap.UNIFORM_LOAD_MAP)
    val sizeMap: SizeMap = SizeMap.newBuilder().putSize(SizeMap.Entry(Slice.FULL, 1000)).build()
    val assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, LoadMap.UNIFORM_LOAD_MAP, Some(sizeMap))
    assignment.lockReplicaCounts()

    Algorithm.applyDesiredSizeLimit(config, assignment)

    assert(assignment.getMaxDesiredSizeOpt.isEmpty)
  }

  test("generateAssignment reports the size limit it targeted") {
    // Test plan: Verify that the generation result reports the size limit hint, the maximum desired
    // size the algorithm committed to, and the matching relaxation ratio, and reports no size limit
    // without a size limit config. Do this by generating assignments from a single Slice of size
    // 1000 with one replica on two resources (500 per resource on average, so the maximum desired
    // size is at least 1.2 * 500 = 600): with a hint of 1000, which is honored; with a hint of 100,
    // which is relaxed to 600; and without a size limit config.
    val resources: Resources = createResources("resource0", "resource1")
    val generation: Generation = createLooseGeneration(42)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      Seq(("" -- ∞) @@ generation -> Seq("resource0"))
    )
    val sizeMap: SizeMap = SizeMap.newBuilder().putSize(SizeMap.Entry(Slice.FULL, 1000)).build()
    def generateDesiredSizeLimitOpt(
        targetConfig: InternalTargetConfig): Option[Algorithm.DesiredSizeLimit] = {
      Algorithm
        .generateAssignment(
          fakeClock.instant(),
          target,
          targetConfig,
          resources,
          predecessor.sliceMap,
          LoadMap.UNIFORM_LOAD_MAP,
          Some(sizeMap)
        )
        .desiredSizeLimitOpt
    }

    val honored: Algorithm.DesiredSizeLimit =
      generateDesiredSizeLimitOpt(withSizeLimit(defaultTargetConfig, sizeLimitHint = 1000)).get
    assert(honored.sizeLimitHint == 1000)
    assert(honored.maxDesiredSize == 1000)
    assert(honored.relaxationRatio == 0)

    val relaxed: Algorithm.DesiredSizeLimit =
      generateDesiredSizeLimitOpt(withSizeLimit(defaultTargetConfig, sizeLimitHint = 100)).get
    assert(relaxed.sizeLimitHint == 100)
    assert(Math.abs(relaxed.maxDesiredSize - 600) < 1e-6, s"$relaxed")
    assert(Math.abs(relaxed.relaxationRatio - 5) < 1e-6, s"$relaxed")

    assert(generateDesiredSizeLimitOpt(defaultTargetConfig).isEmpty)
  }

  test("generateAssignment shows the observer each step and leaves the result unchanged") {
    // Test plan: Verify that the phase observer sees the assignment before the first step and after
    // every later step, and that watching does not change the generated assignment. Do this by
    // generating an assignment for two resources, one of which is new, from a single Slice with
    // non-uniform load, with and without an observer that records each step, and checking that the
    // first step is the start, that steps are recorded more than once, that the last recorded
    // assignment is the result, and that both results match.
    val resources: Resources = createResources("resource0", "resource1")
    val generation: Generation = createLooseGeneration(42)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      Seq(("" -- ∞) @@ generation -> Seq("resource0"))
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- toSliceKey("Dori"), 100),
        LoadMap.Entry(toSliceKey("Dori") -- ∞, 10)
      )
      .build()
    val phaseNames = Vector.newBuilder[String]
    val phaseSliceMaps = Vector.newBuilder[SliceMap[SliceWithResources]]
    val observer = new Algorithm.PhaseObserver {
      override def onPhaseComplete(phaseName: String, assignment: MutableAssignment): Unit = {
        phaseNames += phaseName
        phaseSliceMaps += assignment.toSliceAssignments
      }
    }
    def generate(observer: Algorithm.PhaseObserver): Algorithm.AssignmentGenerationResult = {
      Algorithm.generateAssignment(
        fakeClock.instant(),
        target,
        defaultTargetConfig,
        resources,
        predecessor.sliceMap,
        loadMap,
        sizeMapOpt = None,
        observer
      )
    }

    val observed: Algorithm.AssignmentGenerationResult = generate(observer)
    val unobserved: Algorithm.AssignmentGenerationResult = generate(Algorithm.PhaseObserver.NOOP)

    val names: Vector[String] = phaseNames.result()
    assert(names.head == Algorithm.PhaseObserver.START_PHASE_NAME)
    assert(names.size > 1)
    assert(phaseSliceMaps.result().last.entries == observed.sliceAssignments.entries.map {
      sliceAssignment: ProposedSliceAssignment =>
        SliceWithResources(sliceAssignment.slice, sliceAssignment.resources)
    })
    assert(observed == unobserved)
  }

  test("Algorithm splits Slices by size, not by heat, when a size limit is set") {
    // Test plan: Verify that the full algorithm splits a Slice that is large relative to the size
    // limit into pieces at or below the size split threshold, and that it splits by size even where
    // load dominates heat. Do this from a steady-state predecessor (see `createSizeSplitScenario`)
    // whose only size is on one Slice, which holds one hot key with load below the load split
    // threshold (so no split is due to load) but above the normalized size of the smaller pieces
    // (so load dominates their heat). Check that the Slice ends up as equally sized pieces at or
    // below the threshold: splitting by load would isolate the hot key and leave uneven pieces.
    val scenario: SizeSplitScenario = createSizeSplitScenario()
    val sizeLimitHint: Double = 100
    val targetConfig: InternalTargetConfig = withSizeLimit(defaultTargetConfig, sizeLimitHint)
    val loadSplitThreshold: Double = createAlgorithmConfig(
      targetConfig,
      scenario.resources,
      LoadMap.UNIFORM_LOAD_MAP
    ).desiredLoadRange.splitThreshold
    val hotKey: SliceKey = scenario.sizeHeavySlice.lowInclusive
    val hotKeyLoad: Double = loadSplitThreshold / 2
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(LoadMap.Entry(hotKey -- hotKey.successor(), hotKeyLoad))
      .build()
    val config: Algorithm.Config = createAlgorithmConfig(targetConfig, scenario.resources, loadMap)
    assert(hotKeyLoad < config.desiredLoadRange.splitThreshold, s"$config")

    // Halving the Slice's size until it is at or below the threshold gives equal pieces.
    val maxDesiredSize: Double =
      getMaxDesiredSize(sizeLimitHint, scenario.resources, scenario.predecessor, scenario.sizeMap)
    val sizeSplitThreshold: Double = maxDesiredSize * Algorithm.SIZE_SPLIT_THRESHOLD_RATIO
    val heavySize: Double = scenario.sizeMap.getSize(scenario.sizeHeavySlice)
    var expectedPieceSize: Double = heavySize
    while (expectedPieceSize > sizeSplitThreshold) {
      expectedPieceSize /= 2
    }
    assert(heavySize > 10 * sizeSplitThreshold)
    // Load dominates the heat of a piece twice the final size, the last one split.
    val normalizedSizeOfLastSplit: Double =
      2 * expectedPieceSize / maxDesiredSize * config.desiredLoadRange.maxDesiredLoad
    assert(normalizedSizeOfLastSplit < hotKeyLoad, s"$config")

    val assignment: Assignment = generateAssignmentWithSizes(
      target,
      targetConfig,
      scenario.resources,
      scenario.predecessor,
      loadMap,
      Some(scenario.sizeMap)
    )

    val pieces: Vector[Slice] = assignment.sliceAssignments
      .map {
        (_: SliceAssignment).slice
      }
      .filter { slice: Slice =>
        scenario.sizeHeavySlice.contains(slice.lowInclusive)
      }
      .toVector
    assert(pieces.size == Math.round(heavySize / expectedPieceSize), s"$pieces")
    for (piece: Slice <- pieces) {
      assert(Math.abs(scenario.sizeMap.getSize(piece) - expectedPieceSize) < 1e-6, s"$piece")
    }
  }

  test("Algorithm does not split by size without a size limit") {
    // Test plan: Verify that sizes have no effect on Slices when no size limit is configured. Do
    // this by generating an assignment from the steady-state predecessor of
    // `createSizeSplitScenario`, whose one Slice is large in absolute terms, without a size limit,
    // and checking that the Slice is still whole.
    val scenario: SizeSplitScenario = createSizeSplitScenario()

    val assignment: Assignment = generateAssignmentWithSizes(
      target,
      defaultTargetConfig,
      scenario.resources,
      scenario.predecessor,
      LoadMap.UNIFORM_LOAD_MAP,
      Some(scenario.sizeMap)
    )

    assert(assignment.sliceAssignments.exists {
      (_: SliceAssignment).slice == scenario.sizeHeavySlice
    })
    assert(assignment.sliceAssignments.size == scenario.predecessor.sliceAssignments.size)
  }

  test(
    "calculateDesiredLoadRange provides the same replicateThreshold for MaxDesiredLoadBased and " +
    "Default replication threshold overrides"
  ) {
    // Test plan: Verify that the replicateThreshold and deReplicateThreshold are the same for
    // MaxDesiredLoadBased and Default replication threshold overrides.
    val numResources = 4

    // Create a config with no set replication threshold override, and another config with the
    // MaxDesiredLoadBased replication threshold override.
    val noOverrideConfig = LoadBalancingConfig(
      10.seconds,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
      LoadBalancingMetricConfig(maxLoadHint = 1000.0)
    )
    val maxDesiredLoadBasedConfig = noOverrideConfig.copy(
      replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
    )

    // Calculate the replicateThreshold for both configs and verify they are the same.
    val noOverrideDesiredLoadRange =
      Algorithm.calculateDesiredLoadRange(noOverrideConfig, numResources, 400.0)
    val maxDesiredLoadBasedDesiredLoadRange =
      Algorithm.calculateDesiredLoadRange(maxDesiredLoadBasedConfig, numResources, 400.0)
    assertResult(noOverrideDesiredLoadRange.replicateThreshold)(
      maxDesiredLoadBasedDesiredLoadRange.replicateThreshold
    )
    assertResult(noOverrideDesiredLoadRange.deReplicateThreshold)(
      maxDesiredLoadBasedDesiredLoadRange.deReplicateThreshold
    )
  }

  test("calculateDesiredLoadRange derives replicateThreshold from maxLoadHint when opted in") {
    // Test plan: Verify that `useMaxLoadHintReplicationThreshold` changes how the (de-)replication
    // threshold is computed. When average pod load is low, without the flag, the threshold equals
    // `maxDesiredLoad` (the average-load-based formula); with it on, the threshold equals
    // `0.6 * adjustedMaxLoadHint`. When average pod load is high, and the replication threshold
    // would otherwise be too close to the average pod load, the threshold equals `maxDesiredLoad`
    // regardless of the flag.
    val numResources = 4

    // Case 1: averagePerResourceLoad (400 / 4 = 100) is well below the maxLoadHint (1000), so
    // adjustedMaxLoadHint = max(1000, 100) = 1000.
    val belowMetricConfig = LoadBalancingMetricConfig(maxLoadHint = 1000.0)
    val belowDefaultConfig =
      LoadBalancingConfig(10.seconds, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, belowMetricConfig)
    val belowMaxLoadHintConfig =
      belowDefaultConfig.copy(
        replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased
      )
    // Default formula: maxDesiredLoad = averagePerResourceLoad (100) + imbalanceTolerance
    // (0.1 * 1000 = 100) = 200.
    val flagDisabledBelowDesiredLoadRange = Algorithm.calculateDesiredLoadRange(
      belowDefaultConfig,
      numResources,
      400.0
    )
    assertResult(200.0)(flagDisabledBelowDesiredLoadRange.replicateThreshold)
    assertResult(50.0)(flagDisabledBelowDesiredLoadRange.deReplicateThreshold)
    // maxLoadHint formula: 0.6 * adjustedMaxLoadHint (1000) = 600.
    val flagEnabledBelowDesiredLoadRange = Algorithm.calculateDesiredLoadRange(
      belowMaxLoadHintConfig,
      numResources,
      400.0
    )
    assertResult(600.0)(flagEnabledBelowDesiredLoadRange.replicateThreshold)
    assertResult(150.0)(flagEnabledBelowDesiredLoadRange.deReplicateThreshold)

    // Case 2: averagePerResourceLoad (4000 / 4 = 1000) is above the maxLoadHint (100), so
    // adjustedMaxLoadHint = max(100, 1000) = 1000.
    val aboveMetricConfig = LoadBalancingMetricConfig(maxLoadHint = 100.0)
    val aboveDefaultConfig =
      LoadBalancingConfig(10.seconds, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, aboveMetricConfig)
    val aboveMaxLoadHintConfig =
      aboveDefaultConfig.copy(
        replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased
      )
    // Default formula: maxDesiredLoad = averagePerResourceLoad (1000) + imbalanceTolerance
    // (0.1 * 1000 = 100) = 1100.
    val flagDisabledAboveDesiredLoadRange = Algorithm.calculateDesiredLoadRange(
      aboveDefaultConfig,
      numResources,
      4000.0
    )
    assertResult(1100.0)(flagDisabledAboveDesiredLoadRange.replicateThreshold)
    assertResult(275.0)(flagDisabledAboveDesiredLoadRange.deReplicateThreshold)
    // maxLoadHint formula: 0.6 * adjustedMaxLoadHint (1000) = 600, which is less than
    // maxDesiredLoad (1100).
    val flagEnabledAboveDesiredLoadRange = Algorithm.calculateDesiredLoadRange(
      aboveMaxLoadHintConfig,
      numResources,
      4000.0
    )
    assertResult(1100.0)(flagEnabledAboveDesiredLoadRange.replicateThreshold)
    assertResult(275.0)(flagEnabledAboveDesiredLoadRange.deReplicateThreshold)
  }

  test("DesiredLoadRange validation") {
    // Test plan: Verify that Algorithm.DesiredLoadRange rejects invalid parameters. Verify this by
    // creating a valid DesiredLoadRange and tweaking its fields and verifying proper exceptions
    // are thrown.

    val valid = Algorithm.DesiredLoadRange(
      splitThreshold = 100.0,
      replicateThreshold = 500.0,
      deReplicateThreshold = 125.0,
      minDesiredLoadExistingResource = 90.0,
      minDesiredLoadNewResource = 200.0,
      maxDesiredLoad = 500.0
    )
    assertThrow[IllegalArgumentException]("splitThreshold must be positive") {
      valid.copy(splitThreshold = -100.0)
    }
    assertThrow[IllegalArgumentException]("splitThreshold must be positive") {
      valid.copy(splitThreshold = 0.0)
    }
    assertThrow[IllegalArgumentException](
      "replicateThreshold must be greater than splitThreshold"
    ) {
      valid.copy(replicateThreshold = 500.0, splitThreshold = 600.0)
    }
    assertThrow[IllegalArgumentException](
      "replicateThreshold must be at least twice deReplicateThreshold"
    ) {
      valid.copy(replicateThreshold = 500.0, deReplicateThreshold = 600)
    }
    assertThrow[IllegalArgumentException]("minDesiredLoadNewResource must be positive") {
      valid.copy(minDesiredLoadNewResource = -100.0)
    }
    assertThrow[IllegalArgumentException]("minDesiredLoadNewResource must be positive") {
      valid.copy(minDesiredLoadNewResource = 0.0)
    }
    assertThrow[IllegalArgumentException]("minDesiredLoadExistingResource must be positive") {
      valid.copy(minDesiredLoadExistingResource = -100.0)
    }
    assertThrow[IllegalArgumentException]("minDesiredLoadExistingResource must be positive") {
      valid.copy(minDesiredLoadExistingResource = 0.0)
    }
    assertThrow[IllegalArgumentException](
      "maxDesiredLoad must be greater than or equal to minDesiredLoadExistingResource"
    ) {
      valid.copy(minDesiredLoadExistingResource = 100.0, maxDesiredLoad = 50.0)
    }
    assertThrow[IllegalArgumentException](
      "maxDesiredLoad must be greater than or equal to minDesiredLoadNewResource"
    ) {
      valid.copy(
        minDesiredLoadNewResource = 100.0,
        minDesiredLoadExistingResource = 50,
        maxDesiredLoad = 50.0
      )
    }
  }

  test("Key Replication Config changes") {
    // Test plan: Verify that when KeyReplicationConfig changes, Algorithm produces expected
    // assignments. Verify this by generating an initial assignment for a target with single-replica
    // config, then increasing max_replicas gradually, increasing min_replicas gradually, decreasing
    // min_replicas gradually, and finally decreasing max_replicas gradually. Verify that expected
    // assignment was generated during each step.

    val numResources: Int = 10
    val resources: Resources = createNResources(numResources)
    val maxLoadHint: Double = defaultTargetConfig.loadBalancingConfig.primaryRateMetric.maxLoadHint

    var assignment: Assignment =
      generateInitialAssignment(
        target,
        resources,
        defaultTargetConfig.keyReplicationConfig
      )

    // Create the LoadMap such that a hot key has extreme high load that it will be replicated as
    // possible, and other slices have no load.
    val hotKey: SliceKey = "hot-key"
    val hotKeySlice: Slice = hotKey -- hotKey.successor()
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- hotKey, 0.0),
        LoadMap.Entry(hotKey -- hotKey.successor(), numResources * maxLoadHint),
        LoadMap.Entry(hotKey.successor() -- ∞, 0.0)
      )
      .build()

    // The sequence of different KeyReplicationConfigs that will be supplied to Algorithm in
    // chronological order.
    val keyReplicationConfigs: Seq[KeyReplicationConfig] =
      // Gradually scale up max_replicas.
      (1 to numResources).map { maxReplicas: Int =>
        KeyReplicationConfig(minReplicas = 1, maxReplicas = maxReplicas)
      } ++
      // Gradually scale up min_replicas.
      (1 to numResources).map { minReplicas: Int =>
        KeyReplicationConfig(minReplicas = minReplicas, maxReplicas = numResources)
      } ++
      // Gradually scale down min_replicas.
      (numResources to 1 by -1).map { minReplicas: Int =>
        KeyReplicationConfig(minReplicas = minReplicas, maxReplicas = numResources)
      } ++
      // Gradually scale down max_replicas.
      (numResources to 1 by -1).map { maxReplicas: Int =>
        KeyReplicationConfig(minReplicas = 1, maxReplicas = maxReplicas)
      }

    // Run Algorithm with each of the KeyReplicationConfig using the assignment produced in the last
    // iteration.
    for (keyReplicationConfig: KeyReplicationConfig <- keyReplicationConfigs) {
      val targetConfig: InternalTargetConfig = defaultTargetConfig.copy(
        keyReplicationConfig = keyReplicationConfig
      )
      assignment = generateAssignment(target, targetConfig, resources, assignment, loadMap)
      assertDesirableAssignmentProperties(
        targetConfig,
        assignment,
        resources,
        // Only one extreme hot key; allow sufficient imbalance tolerance.
        imbalanceToleranceOverrideOpt = Some(loadMap.getLoad(Slice.FULL))
      )
      for (sliceAssignment: SliceAssignment <- assignment.sliceAssignments) {
        if (sliceAssignment.slice == hotKeySlice) {
          // The hot key should be replicated as possible based on the changing of max_replicas.
          assert(sliceAssignment.resourcesSet.size == keyReplicationConfig.maxReplicas)
        } else {
          // Other keys should be not replicated as possible, but obey the changing of min_replicas.
          assert(sliceAssignment.resourcesSet.size == keyReplicationConfig.minReplicas)
        }
      }
    }
  }

}
