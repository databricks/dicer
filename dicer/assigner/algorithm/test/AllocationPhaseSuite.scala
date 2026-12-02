package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable

import com.databricks.dicer.assigner.config.{ChurnConfig, InternalTargetConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.KeyReplicationConfig
import com.databricks.dicer.common.{
  Assignment,
  Generation,
  SliceAssignment,
  SliceMapHelper,
  SliceWithResources
}
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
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
  toSquidWithValue,
  `∞`
}
import com.databricks.dicer.external.{Slice, SliceKey}
import com.databricks.dicer.friend.Squid

/** Tests for the allocation phase of the algorithm (see [[AllocationPhase]]). */
class AllocationPhaseSuite extends AlgorithmPhaseSuiteBase {

  test("Allocates hottest unassigned slice to coldest available resource") {
    // Test plan: Verify that the algorithm assigns unassigned Slices in a greedy fashion by
    // repeatedly assigning the hottest remaining unassigned Slice to the current coldest available
    // resource. Verify this by constructing a predecessor assignment such that the three available
    // resources have total load 40, 20, and 60, and where a fourth unavailable resource has 3
    // slices with load 40, 20, and 60 assigned to it. In the optimal assignment, each available
    // resource will end up with 80 load, and the greedy algorithm should arrive at this assignment.
    //
    // In the initial assignment, we need to ensure there are at least 96 Slices (32 per resource)
    // in the predecessor assignment so that the Algorithm will not perform splits. We attribute 1
    // unit of load to each of the "filler" Slices.

    val predecessorSlices = Vector.newBuilder[SliceAssignment]
    var sliceIndex: Int = 0
    val loadMapBuilder = LoadMap.newBuilder()

    // Populate "filler" Slices, each with load 1.
    val initialGen: Generation = createGeneration()
    for ((resource, load) <- Seq(("resource0", 40), ("resource1", 20), ("resource2", 60))) {
      for (_ <- 0 until load) {
        val lowInclusive: SliceKey = if (sliceIndex == 0) "" else sliceIndex
        val slice: Slice = lowInclusive -- (sliceIndex + 1)
        sliceIndex += 1
        predecessorSlices += slice @@ initialGen -> Seq(resource)
        loadMapBuilder.putLoad(LoadMap.Entry(slice, 1))
      }
    }
    // Assign Slices to unhealthy resource.
    for (load <- Seq(40, 20, 60)) {
      val slice: Slice = sliceIndex -- (sliceIndex + 1)
      sliceIndex += 1
      predecessorSlices += slice @@ initialGen -> Seq("resourceUnhealthy")
      loadMapBuilder.putLoad(LoadMap.Entry(slice, load))
    }
    // Fill out the remainder of the key space with a 0 load Slice.
    val lastSlice: Slice = sliceIndex -- ∞
    predecessorSlices += lastSlice @@ initialGen -> Seq("resource0")
    loadMapBuilder.putLoad(LoadMap.Entry(lastSlice, 0))

    // Create the predecessor assignment.
    val predecessor = Assignment(
      isFrozen = false,
      initialGen,
      SliceMapHelper.ofSliceAssignments(predecessorSlices.result()),
      assignerServiceInfoOpt = None
    )

    // Run the algorithm! Use a low maxLoadHint, relative to the actual reported load, to ensure
    // that the uniform-load reservation hint, which is proportional to maxLoadHint, does not
    // influence the outcome.
    val resources: Resources = createResources("resource0", "resource1", "resource2")
    val targetConfig: InternalTargetConfig =
      createConfigForLoadBalancing(ChurnConfig.DEFAULT, maxLoadHint = 1)
    val assignment: Assignment =
      generateAssignment(target, targetConfig, resources, predecessor, loadMapBuilder.build())
    assertDesirableAssignmentProperties(targetConfig, assignment, resources)

    // Verify that each resource has load 80.
    val loadPerResource = mutable.Map.empty[Squid, Double]
    for (sliceAssignment: SliceAssignment <- assignment.sliceMap.entries) {
      val loadPerSliceReplica: Double =
        sliceAssignment.primaryRateLoadOpt.getOrElse(0.0) / sliceAssignment.resourcesSet.size
      for (squid: Squid <- sliceAssignment.resourcesSet) {
        loadPerResource(squid) = loadPerResource.getOrElse(squid, 0.0) + loadPerSliceReplica
      }
    }
    for (entry <- loadPerResource) {
      val (resource, load): (Squid, Double) = entry
      assert(load == 80.0, s", resource=$resource, loadPerResource=$loadPerResource")
    }
  }

  test("Asymmetric key replication: allocation phase") {
    val testCases: Seq[ReplicationTest] = Seq(
      ReplicationTest(
        description = "Both new replicas and replicas on unhealthy resources will get new resource",
        predecessor = createProposal(
          // Slice with replicas on unhealthy resources.
          (("" -- 10) -> Seq("pod-0", "pod-unhealthy-0", "pod-unhealthy-1"))
            .withPrimaryRateLoad(42),
          // Slice that will have 2 new replicas.
          ((10 -- 20) -> Seq("pod-0")).withPrimaryRateLoad(42),
          ((20 -- ∞) -> Seq("pod-0", "pod-1", "pod-2")).subdivide(32, primaryRateLoadPerSlice = 126)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 3, maxReplicas = 3),
        availableResourcesOverrideOpt = Some(Resources.create(Set("pod-0", "pod-1", "pod-2"))),
        expectedReplicas = Map(
          // Both the first and the second slices have get enough healthy resources.
          ("" -- 10, ExactReplicas(Set("pod-0", "pod-1", "pod-2"))),
          (10 -- 20, ExactReplicas(Set("pod-0", "pod-1", "pod-2")))
        )
      ),
      ReplicationTest(
        description = "Resources will be greedily allocated based on slice replica's hotness",
        // Verify that the allocation phase will greedily assign coldest resources to the hottest
        // slice replicas (rather than hottest slices). Verify this by running algorithm based on an
        // predecessor assignment where the first slice has lower per-replica load but higher total
        // slice load, and the second slice has higher per-replica load but lower total slice load,
        // and both the slices' replicas are on unhealthy resources. Verify that the algorithm will
        // assign colder resources to the first slice, and hotter resources to the second slice.
        //
        // Resource loads setup (real load):
        //   pod-0: 165.0. Colder.
        //   pod-1: 165.0. Colder.
        //   pod-2: 190.0. Hotter.
        //   pod-3: 190.0. Hotter.
        //   pod-4: 190.0. Hotter.
        //   unhealthy resources: 294.0 + 198.0 = 492.0.
        //
        // Slices setup: totally 162 slices > MIN_AVG_SLICE_REPLICAS * nunResources = 32 * 5 = 160.
        // So there will be no splitting or merging.
        //
        // Load thresholds:
        // totalRealLoad = 294 + 198 + 165 * 2 + 190 * 3 = 1392.0.
        // totalReservationAdjustedLoad = 1392 (totalLoad) + 1000 (maxLoadHint) * 1% * 5  = 1442.0.
        // averageReservationAdjustedLoadPerResource = 1442.0 / 5 = 288.4.
        // replicationThreshold = 464.0 + 1000 * 10% = 388.4.
        // deReplicationThreshold = 388.4 / 4 = 97.1.
        predecessor = createProposal(
          // ["", 500) is assigned to unhealthy resources.
          // Note perReplicaLoad = 294.0 / 3 = 98.0 > 97.1 = deReplicationThreshold, so this slice
          // won't be de-replicated.
          // Note perReplicaLoad = 98.0 < 100.0 = splitThreshold, so this slice won't be split.
          (("" -- 500) -> Seq("pod-unhealthy-0", "pod-unhealthy-1", "pod-unhealthy-2"))
            .withPrimaryRateLoad(294),
          // [500, 1000) is assigned to unhealthy resources.
          // Note perReplicaLoad = 198.0 / 2 = 99.0 < 100.0 = splitThreshold, so this slice won't be
          // split.
          ((500 -- 1000) -> Seq("pod-unhealthy-3", "pod-unhealthy-4")).withPrimaryRateLoad(198),
          // The following slices are just for load setting up. Not interesting regarding results.
          ((1000 -- 2000) -> Seq("pod-0", "pod-1"))
            .subdivide(40, primaryRateLoadPerSlice = 165.0 / 40),
          ((2000 -- 3000) -> Seq("pod-0", "pod-1"))
            .subdivide(40, primaryRateLoadPerSlice = 165.0 / 40),
          ((3000 -- 4000) -> Seq("pod-2", "pod-3"))
            .subdivide(40, primaryRateLoadPerSlice = 190.0 / 40),
          ((4000 -- 5000) -> Seq("pod-3", "pod-4"))
            .subdivide(40, primaryRateLoadPerSlice = 190.0 / 40),
          ((5000 -- ∞) -> Seq("pod-2", "pod-4"))
            .subdivide(40, primaryRateLoadPerSlice = 190.0 / 40)
        ),
        // Set minReplicas = 2, to exclude the affect from de-replication.
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 3),
        // Use zero churn penalty to make sure no load balancing happening (but not changing default
        // imbalance tolerance hint, because the load setup relies upon the 10% imbalance tolerance
        // ratio).
        churnConfig = ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        availableResourcesOverrideOpt =
          Some(Resources.create(Set("pod-0", "pod-1", "pod-2", "pod-3", "pod-4"))),
        expectedReplicas = Map(
          // Verity results:
          // [500, 1000) has heavier per-replica load (99.0) than that of ["", 500) (98.0), so
          // despite that [500, 1000) has less total slice load than ["", 500) (198.0 < 294.0),
          // the coolest resources (pod-0 and pod-1, 165.0 load each) are assigned to [500, 1000),
          // and the hottest resources (pod-2, pod-3, pod-4, 190.0 load each) are assigned to
          // ["", 500).
          ("" -- 500, ExactReplicas(Set("pod-2", "pod-3", "pod-4"))),
          (500 -- 1000, ExactReplicas(Set("pod-0", "pod-1")))
        ),
        // Verify & sanity check: Loads per resources after merging are as expected and not
        // affected by load balancing (migration phase).
        expectedResourceLoads = Map(
          // Resource loads after allocation:
          //             ["", 500)        [500, 1000)          [1000, ∞)           total
          // pod0:                        198.0 / 2      +       165.0       =     264.0
          // pod1:                        198.0 / 2      +       165.0       =     264.0
          // pod2:       294.0 / 3                       +       190.0       =     288.0
          // pod3:       294.0 / 3                       +       190.0       =     288.0
          // pod4:       294.0 / 3                       +       190.0       =     288.0
          // note:    new allocation    new allocation         unchanged
          "pod-0" -> 264.0,
          "pod-1" -> 264.0,
          "pod-2" -> 288.0,
          "pod-3" -> 288.0,
          "pod-4" -> 288.0
        )
      )
    )

    for (testCase: ReplicationTest <- testCases) {
      testCase.run()
    }
  }

  test("Allocation assigns the hottest replicas by raw heat per replica first") {
    // Test plan: Verify that the allocation phase allocates unassigned replicas in decreasing order
    // of raw heat per replica, and to the resource with the lowest effective heat. Do this by
    // deallocating two Slices from an unhealthy resource, one hot by load and one large, and
    // checking where each is allocated with and without size limits.
    val resources: Resources = createResources("pod-0", "pod-1")
    val generation: Generation = createLooseGeneration(42)
    val loadHeavySlice: Slice = "" -- 10L
    val sizeHeavySlice: Slice = 10L -- 20L
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      loadHeavySlice @@ generation -> Seq("unhealthy-pod"),
      sizeHeavySlice @@ generation -> Seq("unhealthy-pod"),
      (20L -- 30L) @@ generation -> Seq("pod-0"),
      (30L -- ∞) @@ generation -> Seq("pod-1")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry(loadHeavySlice, 10.0),
        LoadMap.Entry(sizeHeavySlice, 1.0),
        LoadMap.Entry(20L -- 30L, 5.0),
        LoadMap.Entry(30L -- ∞, 6.0)
      )
      .build()
    val sizeMap: SizeMap =
      SizeMap.newBuilder().putSize(SizeMap.Entry(sizeHeavySlice, 100.0)).build()

    // Returns the resource to which `slice` is allocated, optionally with size limits enabled.
    def allocatedResources(enableSizeLimit: Boolean): Map[Slice, Set[Squid]] = {
      val assignment: MutableAssignment =
        createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
      DeallocationPhase.deallocateUnhealthyResources(assignment)
      assignment.lockReplicaCounts()
      if (enableSizeLimit) {
        // The size-heavy Slice has heat max(1, 100 * 0.5) = 50 > 10.
        assignment.enableSizeLimit(maxDesiredLoad = 50, maxDesiredSize = 100)
      }
      AllocationPhase.allocateUnassignedReplicas(assignment)
      assignment.toSliceAssignments.entries.map { sliceWithResources: SliceWithResources =>
        (sliceWithResources.slice, sliceWithResources.resources)
      }.toMap
    }

    // Without size limits, the load-heavy Slice is allocated first, to the coldest resource.
    val withoutSizeLimit: Map[Slice, Set[Squid]] = allocatedResources(enableSizeLimit = false)
    assert(withoutSizeLimit(loadHeavySlice) == Set(toSquid("pod-0")))
    assert(withoutSizeLimit(sizeHeavySlice) == Set(toSquid("pod-1")))
    // With size limits, the size-heavy Slice is the hottest and is allocated first.
    val withSizeLimit: Map[Slice, Set[Squid]] = allocatedResources(enableSizeLimit = true)
    assert(withSizeLimit(sizeHeavySlice) == Set(toSquid("pod-0")))
    assert(withSizeLimit(loadHeavySlice) == Set(toSquid("pod-1")))
  }
}
