package com.databricks.dicer.assigner.algorithm

import com.databricks.api.proto.dicer.external.LoadBalancingMetricConfigP.ImbalanceToleranceHintP
import com.databricks.dicer.assigner.{ProposedAssignment, ProposedSliceAssignment}
import com.databricks.dicer.assigner.config.{ChurnConfig, InternalTargetConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.KeyReplicationConfig
import com.databricks.dicer.common.{Assignment, Generation, SliceAssignment}
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveStringFluent,
  ProposedSliceAssignmentFluent,
  SliceAssignmentSliceFluent,
  createAssignment,
  createLooseGeneration,
  createProposal,
  createResources,
  toProposedAssignmentEntry,
  toSliceKey,
  toSquid,
  toSquidWithValue,
  `∞`
}
import com.databricks.dicer.external.{InfinitySliceKey, Slice, SliceKey, Target}
import com.databricks.dicer.friend.{SliceMap, Squid}

/** Tests for the merge phase of the algorithm (see [[MergePhase]]). */
class MergePhaseSuite extends AlgorithmPhaseSuiteBase {

  test("Merges coldest slices to within MIN and MAX avg slice replicas per resource") {
    // Test plan: Verify that coldest slices are merged until the total slice replicas are within
    // `MIN_AVG_SLICE_REPLICAS` and `MAX_AVG_SLICE_REPLICAS` average slice replicas per resource,
    // and that the resource chosen for the merged slice is chosen to maximize availability while
    // also minimizing churn. Verify this by creating assignments with more than 64*|resources|
    // Slices, and verify that the expected Slices are merged. Examples are structured to test
    // various internal edge cases, which are discussed in the test case descriptions/comments.

    case class TestCase(
        description: String,
        predecessor: SliceMap[ProposedSliceAssignment],
        expected: SliceMap[ProposedSliceAssignment],
        resourcesOpt: Option[Seq[Squid]] = None)

    // Placeholder to use as a wildcard in expected assignments, indicating that the assigned
    // resource is not relevant to the test outcome. Used in test cases where available resources
    // are changing and its difficult to predict which resource will be assigned by the allocation
    // phase (which is not the focus of the current test).
    val wildcardResources: Seq[Squid] = Seq("wildcard-pod")

    val testCases: Seq[TestCase] = Seq(
      // Initial assignment has 65 Slices and one resource. Expected the first two Slices (which
      // have less load than other Slices) to be merged to get down to 64 Slices.
      TestCase(
        description = "First two Slices merged",
        predecessor = createProposal(
          (("" -- 10) -> Seq("pod-0")).withPrimaryRateLoad(5),
          ((10 -- 20) -> Seq("pod-0")).withPrimaryRateLoad(5),
          ((20 -- ∞) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 10)
        ),
        expected = createProposal(
          (("" -- 20) -> Seq("pod-0")).withPrimaryRateLoad(10),
          ((20 -- ∞) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 10)
        )
      ),
      // Like the previous case, but the last two Slices are merged instead of the first two.
      TestCase(
        description = "Last two Slices merged",
        predecessor = createProposal(
          (("" -- 6300) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 10),
          ((6300 -- 7000) -> Seq("pod-0")).withPrimaryRateLoad(5),
          ((7000 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(5)
        ),
        expected = createProposal(
          (("" -- 6300) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 10),
          ((6300 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(10)
        )
      ),
      // Like the previous case, but two Slices in the middle are merged.
      TestCase(
        description = "Middle Slices merged",
        predecessor = createProposal(
          (("" -- 10000) -> Seq("pod-0")).subdivide(32, primaryRateLoadPerSlice = 10),
          ((10000 -- 11000) -> Seq("pod-0")).withPrimaryRateLoad(5),
          ((11000 -- 12000) -> Seq("pod-0")).withPrimaryRateLoad(5),
          ((12000 -- ∞) -> Seq("pod-0")).subdivide(31, primaryRateLoadPerSlice = 10)
        ),
        expected = createProposal(
          (("" -- 10000) -> Seq("pod-0")).subdivide(32, primaryRateLoadPerSlice = 10),
          ((10000 -- 12000) -> Seq("pod-0")).withPrimaryRateLoad(10),
          ((12000 -- ∞) -> Seq("pod-0")).subdivide(31, primaryRateLoadPerSlice = 10)
        )
      ),
      // When merging two Slices that belong to different resources, the merged Slice should be
      // assigned to the resource that has the larger share of the load (this heuristic minimizes
      // churn).
      TestCase(
        description = "Middle Slices merged, first resource has more load",
        predecessor = createProposal(
          (("" -- 0x10000) -> Seq("pod-0")).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x11000) -> Seq("pod-1")).withPrimaryRateLoad(8),
          ((0x11000 -- 0x12000) -> Seq("pod-0")).withPrimaryRateLoad(4),
          ((0x12000 -- ∞) -> Seq("pod-1")).subdivide(63, primaryRateLoadPerSlice = 10)
        ),
        expected = createProposal(
          (("" -- 0x10000) -> Seq("pod-0")).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x12000) -> Seq("pod-1")).withPrimaryRateLoad(12),
          ((0x12000 -- ∞) -> Seq("pod-1")).subdivide(63, primaryRateLoadPerSlice = 10)
        )
      ),
      TestCase(
        description = "Middle Slices merged, second resource has more load",
        predecessor = createProposal(
          (("" -- 0x10000) -> Seq("pod-0")).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x11000) -> Seq("pod-1")).withPrimaryRateLoad(4),
          ((0x11000 -- 0x12000) -> Seq("pod-0")).withPrimaryRateLoad(8),
          ((0x12000 -- ∞) -> Seq("pod-1")).subdivide(63, primaryRateLoadPerSlice = 10)
        ),
        expected = createProposal(
          (("" -- 0x10000) -> Seq("pod-0")).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x12000) -> Seq("pod-0")).withPrimaryRateLoad(12),
          ((0x12000 -- ∞) -> Seq("pod-1")).subdivide(63, primaryRateLoadPerSlice = 10)
        )
      ),
      // When merging two Slices that belong to different resources and where only one resource is
      // available, the merged Slice should be assigned to the available resource, whatever share of
      // the load it has.
      TestCase(
        description = "Middle Slices merged, only one resource available",
        predecessor = createProposal(
          (("" -- 0x10000) -> Seq("pod-0")).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x11000) -> Seq("pod-1")).withPrimaryRateLoad(8),
          ((0x11000 -- 0x12000) -> Seq("pod-0")).withPrimaryRateLoad(4), // less load than pod-1
          ((0x12000 -- ∞) -> Seq("pod-1")).subdivide(63, primaryRateLoadPerSlice = 10)
        ),
        expected = createProposal(
          (("" -- 0x10000) -> wildcardResources).subdivide(64, primaryRateLoadPerSlice = 10),
          ((0x10000 -- 0x12000) -> Seq("pod-0")).withPrimaryRateLoad(12),
          ((0x12000 -- ∞) -> wildcardResources).subdivide(63, primaryRateLoadPerSlice = 10)
        ),
        resourcesOpt = Some(Seq[Squid]("pod-0", "pod-2")) // drop pod-1, add pod-2
      ),
      // Repeatedly merging Slices should not cause any problems.
      TestCase(
        description = "Repeatedly merging Slices",
        predecessor = createProposal(
          (("" -- 0x40000) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 100),
          ((0x40000 -- 0x50000) -> Seq("pod-0")).withPrimaryRateLoad(20),
          ((0x50000 -- 0x60000) -> Seq("pod-0")).withPrimaryRateLoad(10),
          ((0x60000 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(30)
        ),
        expected = createProposal(
          (("" -- 0x40000) -> Seq("pod-0")).subdivide(63, primaryRateLoadPerSlice = 100),
          ((0x40000 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(60) // 0x50000 then 0x60000 removed
        )
      )
    )
    for (testCase <- testCases) {
      val predecessor: Assignment =
        commitProposal(
          ProposedAssignment(
            predecessorOpt = None,
            sliceMap = testCase.predecessor,
            assignerServiceInfoOpt = None
          )
        )
      // Disable churn penalties, since they make reasoning about the load more challenging.
      val config: InternalTargetConfig =
        createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1)

      // Assume that all resources in the predecessor are available if the test case does not
      // provide them.
      val resources =
        Resources.create(testCase.resourcesOpt.getOrElse(predecessor.assignedResources))

      // Create a load map from the predecessor, since it is convenient to indicate load inline
      // in our test cases.
      val loadMap = LoadMap
        .newBuilder()
        .putLoad(
          predecessor.sliceMap.entries.map { sliceAssignment: SliceAssignment =>
            LoadMap.Entry(sliceAssignment.slice, sliceAssignment.primaryRateLoadOpt.getOrElse(0))
          }: _*
        )
        .build()

      // Run the algorithm!
      val actual: Assignment =
        generateAssignment(Target(getSafeName), config, resources, predecessor, loadMap)
      for (pair <- actual.sliceMap.entries.zip(testCase.expected.entries)) {
        val (actualSlice, expectedSlice): (SliceAssignment, ProposedSliceAssignment) =
          pair
        if (expectedSlice.resources != wildcardResources.toSet) {
          assert(actualSlice.resourcesSet == expectedSlice.resources, testCase.description)
        }
        assert(actualSlice.slice == expectedSlice.slice, testCase.description)
      }
    }
  }

  test("Asymmetric key replication: merge phase") {
    // Test plan: Verify that the merge phase merges Slices with multiple replicas as expected:
    // coldest pairs first, back under MAX_AVG_SLICE_REPLICAS after splitting, choosing resources
    // that minimize churn, and never choosing unhealthy resources. Verify this by running the
    // algorithm against crafted input assignments and replication configurations, and checking
    // the resulting assignment (see comments above each test case for details of the
    // expectations).
    val testCases: Seq[ReplicationTest] = Seq(
      ReplicationTest(
        description = "Merge to satisfy MAX_AVG_SLICE_REPLICAS based on total slice load",
        // Number of slice replicas = 130 > 128 = MAX_AVG_SLICES * numResources. So two slices need
        // to be merged.
        predecessor = createProposal(
          (("" -- 10) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(5.0),
          ((10 -- 20) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(4.0),
          ((20 -- 30) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(3.0),
          ((30 -- 40) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(2.0),
          ((40 -- 50) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(1.0),
          ((50 -- ∞) -> Seq("pod-0", "pod-1")).subdivide(60, primaryRateLoadPerSlice = 4.0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 2),
        // [30, 40) and [40, 50) are the pair with the lowest total slice load, so they are merged
        // into [40, 50).
        expectedReplicas = Map(
          ("" -- 10, ReplicaCount(2)),
          (10 -- 20, ReplicaCount(2)),
          (20 -- 30, ReplicaCount(2)),
          (30 -- 50, ReplicaCount(2))
        )
      ),
      ReplicationTest(
        description = "Split above MAX_AVG_SLICE_REPLICAS out of load, and merge it down",
        // Verify the case where the slices are split based on load to have more than max
        // constraint slice replicas, and then merge phase will fix it down to satisfy
        // MAX_AVG_SLICE_REPLICAS again.
        //
        // totalRealLoad = 49999 * 2 + 100000 * 32 = 3299998.0
        // totalReservationAdjustedLoad = totalRealLoad + 1000 (maxLoadHint) * 1% * 1  = 3300008.0
        // averageReservationAdjustedLoadPerResource = 3300008.0.
        // adjustedMaxLoadHint = 3300008.0
        // splitThreshold = 3300008.0 * 0.025 = 82500.2
        // So all the 32 subslices in [10, ∞) will be split. After the split, there will be
        // 32 * 2 + 2 = 66 slice replicas, above MAX_AVG_SLICE_REPLICAS.
        predecessor = createProposal(
          (("" -- 5) -> Seq("pod-0")).withPrimaryRateLoad(49999.0),
          ((5 -- 10) -> Seq("pod-0")).withPrimaryRateLoad(49999.0),
          ((10 -- ∞) -> Seq("pod-0")).subdivide(32, primaryRateLoadPerSlice = 100000.0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 1),
        // Only "TIGHT" imbalance tolerance (2.5%) can trigger this corner case.
        imbalanceToleranceHint = ImbalanceToleranceHintP.TIGHT,
        // Verify that ["", 5) and [5, 10) are merged. In addition,
        // assertDesirableAssignmentProperties() internally verifies MAX_AVG_SLICE_REPLICAS
        // requirement.
        expectedReplicas = Map(("" -- 10, ReplicaCount(1)))
      ),
      ReplicationTest(
        description = "Merging toward minimized churn",
        predecessor = createProposal(
          // Resource loads setup:
          //          ["", 10)    [10, 20)   [20, 1000)      [1000, ∞)       total
          //   pod-0:    1.0   +             2.4 * 47  +                 =   113.8
          //   pod-1:    1.0   +    1.1   +  2.4 * 47  +     2.4 * 48    =   230.1
          //   pod-2:               1.1   +                  2.4 * 48    =   116.3
          //
          // Note that we are using small load values well below imbalance tolerance to exclude the
          // affection from migration phase.
          //
          // Number of base slices = 194 > 192 = MAX_AVG_SLICE_REPLICAS * numResources. So two
          // slices need to be merged.
          (("" -- 10) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(1.0 * 2),
          ((10 -- 20) -> Seq("pod-1", "pod-2")).withPrimaryRateLoad(1.1 * 2),
          // Slices below are used for satisfying the test setup for per-resource load and slice
          // count. Not interesting regarding the verification.
          ((20 -- 1000) -> Seq("pod-0", "pod-1")).subdivide(47, primaryRateLoadPerSlice = 2.4 * 2),
          ((1000 -- ∞) -> Seq("pod-1", "pod-2")).subdivide(48, primaryRateLoadPerSlice = 2.4 * 2)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 2),
        // Use the default churn config to match production. Imbalance tolerance is loose to make
        // sure it doesn't affect test result.
        churnConfig = ChurnConfig.DEFAULT,
        imbalanceToleranceHint = ImbalanceToleranceHintP.LOOSE,
        // Verify results:
        //
        // ["", 10), [10, 20) is the coldest pair that should be merged. But which resources should
        // be chosen for the merged ["", 20) slice?
        //
        // pod-1 has max total resource load. From the load balance's perspective, it seems to be
        // one of the resources that should be abandoned after merging ["", 10) and [10, 20), so we
        // can avoid adding even more load on it. However, the merging phase will keep resources
        // in a way that helps to minimize churn, rather than helping load balancing. pod-1 was
        // commonly assigned in both ["", 10) and [10, 20), so it shares the most common load among
        // the two slices and causes min churn after merging. So pod-1 will be chosen for ["", 20).
        //
        // Both minReplicas and maxReplicas are 2, so ["", 20) still need one more resource after
        // choosing pod-1. Similarly, pod-0 has lower total load but can cause more churn if chosen,
        // so pod-2 is selected as another resource after mering.
        expectedReplicas = Map(("" -- 20, ExactReplicas(Set("pod-1", "pod-2")))),
        // Verify & sanity check: Loads per resources after mering are as expected and is not
        // affected by load balancing (migration phase).
        expectedResourceLoads = Map(
          // Resource loads after merging:
          //          ["", 20)     [20, 1000)      [1000, ∞)       total
          //   pod-0:              2.4 * 47                    =   112.8
          //   pod-1:    2.1   +   2.4 * 47  +     2.4 * 48    =   230.1
          //   pod-2:    2.1   +                   2.4 * 48    =   117.3
          //   note:  merged       unchanged       unchanged
          "pod-0" -> 112.8,
          "pod-1" -> 230.1,
          "pod-2" -> 117.3
        )
      ),
      ReplicationTest(
        description = "Merging will exclude unhealthy resources",
        // Verify that when choosing the assigned resources for a slice after merging, the unhealthy
        // resources will not be considered.
        //
        // Resource loads setup:
        //                ["", 10)    [10, 20)    [20, 1000)     [1000, ∞)       total
        //   pod-0:          1.0   +              2.0 * 47  +    2.0 * 48    =   191.0
        //   pod-1:                     1.0   +                  2.0 * 48    =   97.0
        //   pod-2:                               2.0 * 47                   =   94.0
        // pod-unhealthy:    1.0   +    1.0
        //
        // numSlices = 193 > 192 = MAX_AVG_SLICE_REPLICAS * numResources. So 2 slices need to be
        // merged.
        predecessor = createProposal(
          (("" -- 10) -> Seq("pod-0", "pod-unhealthy")).withPrimaryRateLoad(2.0),
          ((10 -- 20) -> Seq("pod-unhealthy", "pod-1")).withPrimaryRateLoad(2.0),
          ((20 -- 1000) -> Seq("pod-0", "pod-2")).subdivide(47, primaryRateLoadPerSlice = 4.0),
          ((1000 -- ∞) -> Seq("pod-0", "pod-1")).subdivide(48, primaryRateLoadPerSlice = 4.0)
        ),
        availableResourcesOverrideOpt = Some(Resources.create(Set("pod-0", "pod-1", "pod-2"))),
        // Fix the number of replicas to 2 to exclude the effect from replication or de-replication.
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 2),
        // Use loose imbalance tolerance to exclude the effect from migration phase.
        imbalanceToleranceHint = ImbalanceToleranceHintP.LOOSE,
        // ["", 10) and [10, 20) are the adjacent pair of slices with the lowest load, so they will
        // be merged.
        //
        // Verify: Even though pod-unhealthy is commonly assigned on ["", 10) and [10, 20) and thus
        // can minimize churn, it is still not chosen after merging, because it is an unhealthy
        // resource. In addition, we also want to verify that pod-unhealthy is indeed not chosen in
        // the merging phase, rather than being chosen in the merging and then being de-allocated in
        // the allocation phase.
        //
        // Note that if pod-unhealthy is chosen in the migration phase and de-allocated in the
        // allocation phase, ["", 20) will then be assigned to (pod-1, pod-2) rather than
        // (pod-0, pod-1) after the allocation phase, because pod-2 has lower total load and will be
        // assigned to ["", 20) in the allocation phase to replace. So the fact that ["", 20) is
        // assigned to (pod-0, pod-1) proves that pod-unhealthy was not considered during merging.
        expectedReplicas = Map(("" -- 20, ExactReplicas(Set("pod-0", "pod-1")))),
        // Sanity check the per-resource load to make sure the above process happened:
        //                ["", 20)    [20, 1000)     [1000, ∞)       total
        //   pod-0:          2.0   +  2.0 * 47  +    2.0 * 48    =   192.0
        //   pod-1:          2.0   +                 2.0 * 48    =   98.0
        //   pod-2:                   2.0 * 47                   =   94.0
        expectedResourceLoads = Map(
          "pod-0" -> 192.0,
          "pod-1" -> 98.0,
          "pod-2" -> 94.0
        )
      )
    )

    for (testCase: ReplicationTest <- testCases) {
      testCase.run()
    }
  }

  test("Merge only combines Slices with the minimum number of replicas") {
    // Test plan: Verify that the merge phase never merges a Slice with more than the minimum
    // number of replicas, even when it is the coldest, and that merging preserves the total
    // target size. Do this by running the merge phase on an assignment with too many slice
    // replicas whose two coldest Slices are replicated, and checking that those Slices survive
    // with their replica counts while other Slices are merged.
    //
    // This test calls `MergePhase.merge` directly rather than `Algorithm.generateAssignment`: the
    // de-replication phase that runs before merge would de-replicate Slices this cold, so they
    // would never reach the merge phase replicated.
    val resources: Resources = createResources("pod-0", "pod-1")
    val numSingleReplicaSlices: Int = 127
    val replicatedSlices: Vector[Slice] = Vector("" -- 10L, 10L -- 20L)
    val singleReplicaSlices: Vector[Slice] = (2 until numSingleReplicaSlices + 2).map { i: Int =>
      if (i < numSingleReplicaSlices + 1) (i * 10L) -- ((i + 1) * 10L) else (i * 10L) -- ∞
    }.toVector
    val generation: Generation = createLooseGeneration(42)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      replicatedSlices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-0", "pod-1")
      } ++ singleReplicaSlices.zipWithIndex.map {
        case (slice: Slice, i: Int) => slice @@ generation -> Seq(s"pod-${i % 2}")
      }
    )
    // The replicated Slices are the coldest.
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(replicatedSlices.map { slice: Slice =>
        LoadMap.Entry(slice, 1.0)
      } ++ singleReplicaSlices.map { slice: Slice =>
        LoadMap.Entry(slice, 10.0)
      }: _*)
      .build()
    val sizeMap: SizeMap = SizeMap.newBuilder().putSize(SizeMap.Entry(Slice.FULL, 100.0)).build()
    val assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
    val config: Algorithm.Config = createAlgorithmConfig(
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1000)
        .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)),
      resources,
      loadMap
    )
    // 2 * 2 + 127 = 131 slice replicas, above the maximum of 64 * 2 = 128.
    assert(assignment.currentNumTotalSliceReplicas == 131)
    assignment.lockReplicaCounts()
    val totalTargetSizeBefore: Double = assignment.currentTotalTargetSize

    MergePhase.merge(config, resources, assignment)

    assert(assignment.currentNumTotalSliceReplicas == 128)
    assert(
      Math.abs(assignment.currentTotalTargetSize - totalTargetSizeBefore) < 1e-6,
      "merging must not change the total target size"
    )
    val replicaCountBySlice: Map[Slice, Int] = assignment.sliceAssignmentsIterator.map {
      sliceAssignment: assignment.MutableSliceAssignment =>
        (sliceAssignment.slice, sliceAssignment.currentNumReplicas)
    }.toMap
    for (slice: Slice <- replicatedSlices) {
      assert(replicaCountBySlice.get(slice).contains(2), s"$slice should not have been merged")
    }
  }

  test("Merge does not link candidates across a replicated Slice") {
    // Test plan: Verify that a replicated Slice in the middle of the key space breaks the chain of
    // merge candidates, so no merge spans it. Do this by calling `MergePhase.merge` directly (see
    // the previous test) on an assignment with a replicated Slice whose neighbors on each side are
    // the coldest pair, and checking that each pair merges on its own side while the replicated
    // Slice keeps its bounds and replicas.
    val resources: Resources = createResources("pod-0", "pod-1")
    val numSlices: Int = 129
    val replicatedIndex: Int = 61
    val slices: Vector[Slice] = (0 until numSlices).map { i: Int =>
      if (i == 0) "" -- 10L
      else if (i == numSlices - 1) (i * 10L) -- ∞
      else (i * 10L) -- ((i + 1) * 10L)
    }.toVector
    val generation: Generation = createLooseGeneration(42)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      slices.zipWithIndex.map {
        case (slice: Slice, i: Int) =>
          val pods: Seq[Squid] =
            if (i == replicatedIndex) Seq("pod-0", "pod-1") else Seq(s"pod-${i % 2}")
          slice @@ generation -> pods
      }
    )
    // The two Slices on each side of the replicated Slice, and the replicated Slice itself, are the
    // coldest.
    val coldIndices: Set[Int] = (replicatedIndex - 2 to replicatedIndex + 2).toSet
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(slices.zipWithIndex.map {
        case (slice: Slice, i: Int) => LoadMap.Entry(slice, if (coldIndices(i)) 1.0 else 10.0)
      }: _*)
      .build()
    val assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, loadMap, sizeMapOpt = None)
    val config: Algorithm.Config = createAlgorithmConfig(
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1000)
        .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)),
      resources,
      loadMap
    )
    // 128 + 2 = 130 slice replicas, so two merges bring the total to the maximum of 64 * 2 = 128.
    assert(assignment.currentNumTotalSliceReplicas == 130)

    assignment.lockReplicaCounts()
    MergePhase.merge(config, resources, assignment)

    assert(assignment.currentNumTotalSliceReplicas == 128)
    val replicaCountBySlice: Vector[(Slice, Int)] = assignment.sliceAssignmentsIterator.map {
      sliceAssignment: assignment.MutableSliceAssignment =>
        (sliceAssignment.slice, sliceAssignment.currentNumReplicas)
    }.toVector
    val replicatedSlice: Slice = slices(replicatedIndex)
    val leftPair =
      Slice(slices(replicatedIndex - 2).lowInclusive, slices(replicatedIndex - 1).highExclusive)
    val rightPair =
      Slice(slices(replicatedIndex + 1).lowInclusive, slices(replicatedIndex + 2).highExclusive)
    assert(replicaCountBySlice.contains((replicatedSlice, 2)))
    assert(replicaCountBySlice.contains((leftPair, 1)))
    assert(replicaCountBySlice.contains((rightPair, 1)))
    val resultSlices: Vector[Slice] = replicaCountBySlice.map {
      case (slice: Slice, _: Int) => slice
    }
    assert(resultSlices.head.lowInclusive == SliceKey.MIN)
    assert(resultSlices.last.highExclusive == InfinitySliceKey)
    for (i: Int <- 1 until resultSlices.size) {
      assert(resultSlices(i - 1).highExclusive == resultSlices(i).lowInclusive)
    }
  }

  test("Merge prefers the pair with the lowest raw heat per replica once size limits are enabled") {
    // Test plan: Verify that the merge phase orders candidate pairs by the raw heat per replica of
    // the merged Slice, which includes normalized size once size limits are enabled. Do this by
    // creating an assignment with one Slice too many, where the coldest pair by load is the
    // largest by size, and checking which pair is merged with and without size limits.
    val resources: Resources = createResources("pod-0")
    val generation: Generation = createLooseGeneration(42)
    // 65 Slices on one resource, one more than the maximum of 64.
    val slices: Vector[Slice] = (0 until 65).map { i: Int =>
      if (i == 0) "" -- 10L else if (i < 64) (i * 10L) -- ((i + 1) * 10L) else (i * 10L) -- ∞
    }.toVector
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      slices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-0")
      }
    )
    // Slices 0 and 1 are the coldest by load but large; Slices 2 and 3 are next coldest and small.
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(slices.zipWithIndex.map {
        case (slice: Slice, i: Int) =>
          LoadMap.Entry(slice, if (i < 2) 1.0 else if (i < 4) 2.0 else 10.0)
      }: _*)
      .build()
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(SizeMap.Entry(slices(0), 50.0), SizeMap.Entry(slices(1), 50.0))
      .build()
    val config: Algorithm.Config = createAlgorithmConfig(
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1000),
      resources,
      loadMap
    )

    // Returns the Slices of `assignment` after merging, optionally with size limits enabled.
    def mergedSlices(enableSizeLimit: Boolean): Vector[Slice] = {
      val assignment: MutableAssignment =
        createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
      assignment.lockReplicaCounts()
      if (enableSizeLimit) {
        // The pair of Slices 0 and 1 has heat max(2, 100 * 1) = 100 > 4.
        assignment.enableSizeLimit(maxDesiredLoad = 100, maxDesiredSize = 100)
      }
      MergePhase.merge(config, resources, assignment)
      assignment.sliceAssignmentsIterator.map {
        (_: assignment.MutableSliceAssignment).slice
      }.toVector
    }

    assert(mergedSlices(enableSizeLimit = false).head == "" -- 20L)
    val withSizeLimit: Vector[Slice] = mergedSlices(enableSizeLimit = true)
    assert(withSizeLimit.take(3) == Vector("" -- 10L, 10L -- 20L, 20L -- 40L))
  }
}
