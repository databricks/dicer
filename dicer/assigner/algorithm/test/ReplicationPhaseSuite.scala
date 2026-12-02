package com.databricks.dicer.assigner.algorithm

import scala.concurrent.duration._

import com.databricks.dicer.assigner.config.{ChurnConfig, InternalTargetConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.{
  KeyReplicationConfig,
  ReplicationThresholdOverride
}
import com.databricks.dicer.common.{Assignment, Generation, SliceAssignment}
import com.databricks.dicer.common.SliceKeyHelper.RichSliceKey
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
  createTestSquid,
  toProposedAssignmentEntry,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.{Slice, SliceKey}

/** Tests for the replication and de-replication phases of the algorithm (see
 * [[ReplicatePhase]] and [[DereplicatePhase]]). */
class ReplicationPhaseSuite extends AlgorithmPhaseSuiteBase {

  /*
   * Test plan note: Below are the specific tests for asymmetric key replication, with manually
   * crafted test data and expected results. The verification for asymmetric key replication is also
   * covered in `ParameterizedAlgorithmSuite`, where different configurations for minReplicas and
   * maxReplicas are supplied to the parameterized test cases and the common properties of the
   * algorithm with various number of replicas are verified. The tests below focus on specific
   * properties of asymmetric key replication that cannot be easily covered in the common
   * parameterized tests.
   */

  test("Asymmetric key replication: policy phase") {
    // Test plan: Verify that the replication/de-replication of the algorithm's policy phase behaves
    // as expected. Verify this by running the algorithm against various input assignments and
    // replication configurations, and checking that the resulting assignment meets the expected
    // properties (see comments above each test case for details of the expectations).

    // Note that the reservation load adjustment to the single-key Slices or small Slices are
    // neglectable.
    val testCases: Seq[ReplicationTest] = Seq(
      // *****************************************************************
      // Below cases verify a single key/slice can be replicated to expected number of replicas.
      // *****************************************************************
      ReplicationTest(
        description = "All load on 1 hot key",
        // Verify: When all the very heavy load is on one single hot key and there are multiple
        // resource (2 in this test case), the hot key will be replicated to each of the resource.
        //
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(1000),
          ((43 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key should be replicated into ⌈1000 / 610⌉ = 2.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1"))))
      ),
      ReplicationTest(
        description = "Most of load on 1 hot key (above replication threshold)",
        // Verify: When some heavy load is on one single hot key and its load is above the
        // replication threshold, the hot key will be replicated to expected number of replicas.
        //
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(194),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(611), // The hot key.
          ((43 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(195)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key should be replicated into ⌈611 / 610⌉ = 2.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1"))))
      ),
      ReplicationTest(
        description = "Most of load on 1 hot key (below replication threshold)",
        // Verify: When some heavy load is on one single hot key, but this load doesn't exceed the
        // replication threshold, then the hot key won't be replicated.
        //
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(196),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(609), // The hot key.
          ((43 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(195)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key should not be replicated since ⌈609 / 610⌉ = 1.
        expectedReplicas = Map.empty
      ),
      ReplicationTest(
        // Verify: When the average load per resource exceeds the maxLoadHint, the replication
        // threshold is calculated by the average load and the imbalance ratio, rather than the
        // maxLoadHint.
        description = "Average-load-driven replication threshold (above threshold)",
        // totalRealLoad = 4000.0
        // totalReservationAdjustedLoad = 4000 + 1000 (maxLoadHint) * 1% * 2 = 4020.0.
        // averageReservationAdjustedLoadPerResource = 4020.0 / 2 = 2010.0 > 1000 = maxLoadHint.
        // replicationThreshold = 2010 + 2010 * 10% = 2211.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(2212), // The hot key.
          ((43 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(1788)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key should be replicated into ⌈2212 / 2211⌉ = 2.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1"))))
      ),
      ReplicationTest(
        // Same scenario as the case above, but the hot key is slightly below the replication
        // threshold and thus won't be replicated.
        description = "Average-load-driven replication threshold (below threshold)",
        // totalRealLoad = 4000.0
        // totalReservationAdjustedLoad = 4000 + 1000 (maxLoadHint) * 1% * 2 = 4020.0.
        // averageReservationAdjustedLoadPerResource = 4020.0 / 2 = 2010.0 > 1000 = maxLoadHint.
        // replicationThreshold = 2010 + 2010 * 10% = 2211.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(2210), // The hot key.
          ((43 -- ∞) -> Seq("pod-0")).withPrimaryRateLoad(1790)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key should not be replicated since ⌈2210 / 2211⌉ = 1.
        expectedReplicas = Map.empty
      ),
      ReplicationTest(
        description = "2 hot keys with 3 resources (both above replication threshold)",
        // totalRealLoad = 1500.0
        // totalReservationAdjustedLoad = 1500 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 1530.0.
        // averageReservationAdjustedLoadPerResource = 1530.0 / 3 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(139),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(611), // The hot key.
          ((43 -- 44) -> Seq("pod-1")).withPrimaryRateLoad(613), // The other hot key.
          ((44 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(137)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // Both hot keys are replicated into ⌈61x / 610⌉ = 2.
        expectedReplicas = Map((42 -- 43, ReplicaCount(2)), (43 -- 44, ReplicaCount(2))),
        // We have 2 hot keys and each has 2 replicas, but there are only 3 resources, so the load
        // balancing will be harder to perform in nature. We allow a 2% slighter imbalance
        // tolerance.
        imbalanceToleranceOverrideOpt = Some(102.0)
      ),
      ReplicationTest(
        description = "2 hot keys with 3 resources, one above threshold and one below it",
        // totalRealLoad = 1500.0
        // totalReservationAdjustedLoad = 1500 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 1530.0.
        // averageReservationAdjustedLoadPerResource = 1530.0 / 3 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(139), // Assign heavier load to pod-0.
          ((42 -- 43) -> Seq("pod-0")).withPrimaryRateLoad(611), // Above replication threshold.
          ((43 -- 44) -> Seq("pod-1")).withPrimaryRateLoad(609), // below replication threshold.
          ((44 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(141) // Assign slighter load to pod-2.
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        // The hot key [42, 43) should be replicated into ⌈611 / 610⌉ = 2 while [43, 44) should not.
        // Intuitively, pod-1 is already occupied by the non-splittable hot key [43, 44), so the
        // replicas of [42, 43) can only go to pod-0 and pod-2.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-2"))))
      ),
      ReplicationTest(
        // Verify: When the number of available resources is no more than the number of hot keys who
        // have similar loads, none of the hot keys will be replicated. Intuitively, it won't
        // improve load balance to replicate the keys when resources are insufficient. Technically,
        // the hot keys' loads will never exceed the replication threshold in this scenario
        // (keyLoad <= averageResourceLoad < replicationThreshold).
        description = "2 hot keys with 2 resources won't be replicated",
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-0")).withPrimaryRateLoad(1000),
          ((43 -- 44) -> Seq("pod-1")).withPrimaryRateLoad(1000),
          ((44 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        expectedReplicas = Map.empty
      ),
      ReplicationTest(
        description = "1 hot key replicated to 3 resources",
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(3000),
          ((43 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be replicated into ⌈3000 / 1111⌉ = 3.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1", "pod-2"))))
      ),
      // ******************************************************************************************
      // Below are cases that continue to replicate key/slice that already have multiple replicas.
      // ******************************************************************************************
      ReplicationTest(
        description = "2 replicas further replicated into 3 (slightly above replicationThreshold)",
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // 2223.0 / 2 > 1111.0 = replicationThreshold.
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(2223),
          ((43 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(777)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be replicated into ⌈2223 / 1111⌉ = 3.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1", "pod-2"))))
      ),
      ReplicationTest(
        description = "2 replicas are not replicated into 3 (slightly below replicationThreshold)",
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // 2221.0 / 2 < 1111.0 = replicationThreshold.
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(2221),
          ((43 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(779)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should keep original assignment.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1")))),
        // Because each hot key has 2221.0/2 = 1110.5 load, the most balanced load we can achieve
        // is [1110.5, 1110.5, 779]. we allow a extra imbalance tolerance of 230 rather than the
        // default one.
        imbalanceToleranceOverrideOpt = Some(240)
      ),
      // *****************************************************************
      // Below are cases that first split and then replicate a hot slice.
      // *****************************************************************
      ReplicationTest(
        description = "Split a Slice containing hot key, and replicate the hot key",
        predecessor = createProposal(
          ("" -- 0) -> Seq("pod-0"),
          (0 -- 100) -> Seq("pod-1"), // The hot slice. See the loadMapOverride below.
          (100 -- ∞) -> Seq("pod-2")
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        loadMapOverrideOpt = Some(
          LoadMap
            .newBuilder()
            .putLoad(
              LoadMap.Entry(42 -- 43, 2223), // The hot key inside slice [0, 100).
              LoadMap.Entry(43 -- ∞, 777)
            )
            .build()
        ),
        // [42, 43) should be replicated into ⌈2223 / 1111⌉ = 3.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1", "pod-2"))))
      ),
      ReplicationTest(
        description = "Load evenly distributed in a hot Slice",
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0.0),
          ((42 -- 44) -> Seq("pod-1")).withPrimaryRateLoad(2223), // The hot slice.
          ((44 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(777)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // Each hot key should be replicated into ⌈2223.0 / 2 / 1111⌉ = 2.
        expectedReplicas = Map((42 -- 43, ReplicaCount(2)), (43 -- 44, ReplicaCount(2))),
        // Because there are 4 hot keys and each has 2223.0 / 4 = 555.75 load, and there are only
        // 3 resources, the load balancing ability is limited. We allow an extra imbalance
        // tolerance (default is ~100.0).
        imbalanceToleranceOverrideOpt = Some(230.0)
      ),
      // ******************************************************************************************
      // Below are cases that de-replicate key/slice that already have multiple replicas.
      // ******************************************************************************************
      ReplicationTest(
        description = "De-replicate when per-replica load cools down enough",
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // The key with 2 replicas cools down below deReplicationThreshold.
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(304), // replicaLoad=152.0.
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(696)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be de-replicated into ⌊304 / 152.5⌋ = 1.
        expectedReplicas = Map((42 -- 43, ReplicaCount(1)))
      ),
      ReplicationTest(
        description = "Not de-replicate when per-replica load still above de-replicate threshold",
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // The key with 2 replicas cools down below deReplicationThreshold.
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(305), // replicaLoad=152.5.
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(695)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be kept original replica number as 152.5 >= 152.5.
        expectedReplicas = Map((42 -- 43, ReplicaCount(2)))
      ),
      ReplicationTest(
        description = "3 replicas are de-replicated into 2 when below de-replicate threshold",
        // totalRealLoad = 1500.0
        // totalReservationAdjustedLoad = 1500 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 1030.0.
        // averageReservationAdjustedLoadPerResource = 1030.0 / 3 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // replicaLoad=152.0.
          ((42 -- 43) -> Seq("pod-0", "pod-1", "pod-2")).withPrimaryRateLoad(457.0),
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(1043.0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be de-replicated into ⌊457 / 152.5⌋ = 2.
        expectedReplicas = Map((42 -- 43, ReplicaCount(2)))
      ),
      ReplicationTest(
        description = "3 replicas are not de-replicated when above de-replicate threshold",
        // totalRealLoad = 1500.0
        // totalReservationAdjustedLoad = 1500 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 1030.0.
        // averageReservationAdjustedLoadPerResource = 1030.0 / 3 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // replicaLoad=152.0.
          ((42 -- 43) -> Seq("pod-0", "pod-1", "pod-2")).withPrimaryRateLoad(458.0),
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(1042.0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        // [42, 43) should be not be de-replicated since ⌊458 / 152.5⌋ = 3.
        expectedReplicas = Map((42 -- 43, ReplicaCount(3)))
      ),
      ReplicationTest(
        description = "When de-replication, resources with min churn will remain.",
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(347),
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(304), // replicaLoad=152.0.
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(349)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        sliceReplicaAgeOverride = Map(
          (42 -- 43, createTestSquid("pod-0")) -> 1.minute, // Half max churn penalty.
          (42 -- 43, createTestSquid("pod-1")) -> 2.minutes // No churn penalty.
        ),
        // [42, 43) should be de-replicated into ⌊304 / 152.5⌋ = 1, and prefer the resource with
        // less churn penalty (pod-1), even if the total load on pod-1 is slightly greater than
        // pod-0.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-1"))))
      ),
      ReplicationTest(
        description =
          "When de-replication the resources with same churn penalty, " +
          "the ones with less total load will remain.",
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(347),
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(304), // replicaLoad=152.0.
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(349)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 4),
        sliceReplicaAgeOverride = Map(
          // Same churn penalties for pod-0 and pod-1 on [42, 43).
          (42 -- 43, createTestSquid("pod-0")) -> 1.minute,
          (42 -- 43, createTestSquid("pod-1")) -> 1.minutes
        ),
        // [42, 43) should be de-replicated into ⌊304 / 152.5⌋ = 1, and given that both resources
        // have same churn penalty on [42, 43), the resource with less total load (pod-0) will be
        // chosen.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0"))))
      ),
      // *****************************************************************************************
      // Below are cases that verify minReplicas/maxReplicas configurations.
      // The properties of minReplicas/maxReplicas is also covered in ParameterizedAlgorithmSuite,
      // and here we just have specific and focused test cases for it.
      // *****************************************************************************************
      ReplicationTest(
        description = "minReplicas is respected even the load is low below replicationThreshold",
        // totalRealLoad = 0.0.
        // totalReservationAdjustedLoad = 0.0 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 20.0.
        // averageReservationAdjustedLoadPerResource = 20.0 / 2 = 10.0.
        // replicationThreshold = 10.0 + 1000 * 10% = 110.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 3),
        // The test code will by default check each Slice has `minReplicas` = 2 replicas.
        expectedReplicas = Map.empty
      ),
      ReplicationTest(
        description = "minReplicas is respected in de-replication",
        // totalRealLoad = 1000.0
        // totalReservationAdjustedLoad = 1000 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 1020.0.
        // averageReservationAdjustedLoadPerResource = 1020.0 / 2 = 510.0.
        // replicationThreshold = 510.0 + 1000 * 10% = 610.0.
        // deReplicationThreshold = 610.0 / 4 = 152.5.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          // The key with 2 replicas cools down below deReplicationThreshold.
          ((42 -- 43) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(304), // replicaLoad=152.0.
          ((43 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(696)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 4),
        // [42, 43) should be de-replicated into ⌊304 / 152.5⌋ = 1, but the configured minReplicas
        // is 2, so it will still have 2 replicas anyways.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1"))))
      ),
      ReplicationTest(
        description = "minReplicas is restricted by the number of available resources",
        // totalRealLoad = 0.0.
        // totalReservationAdjustedLoad = 0.0 (totalLoad) + 1000 (maxLoadHint) * 1% * 2  = 20.0.
        // averageReservationAdjustedLoadPerResource = 20.0 / 2 = 10.0.
        // replicationThreshold = 10.0 + 1000 * 10% = 110.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- ∞) -> Seq("pod-1")).withPrimaryRateLoad(0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 3, maxReplicas = 3),
        // The test code will by default check each Slice has no more than 2 replicas.
        expectedReplicas = Map.empty
      ),
      ReplicationTest(
        description = "maxReplicas restricts replication",
        // totalRealLoad = 3000.0
        // totalReservationAdjustedLoad = 3000 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 3030.0.
        // averageReservationAdjustedLoadPerResource = 3030.0 / 3 = 1010.0.
        // replicationThreshold = 1010.0 + 1010* 10% = 1111.0.
        predecessor = createProposal(
          (("" -- 42) -> Seq("pod-0")).withPrimaryRateLoad(0),
          ((42 -- 43) -> Seq("pod-1")).withPrimaryRateLoad(2800),
          ((43 -- ∞) -> Seq("pod-2")).withPrimaryRateLoad(200)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2),
        // [42, 43) should be replicated into ⌈2800 / 1111⌉ = 3. However the maximum replicas is
        // 2, so it can have only 2 replicas. Given pod-2 already have more load, the two replicas
        // should be assigned to pod-0 and pod-1.
        expectedReplicas = Map((42 -- 43, ExactReplicas(Set("pod-0", "pod-1")))),
        // We have 2 hot key replicas with 1400.0 load on each, and total (reservation adjusted)
        // load is 3030, so the best load balance we can get is [1400, 1400, 230]. So we allow a
        // high imbalance tolerance.
        imbalanceToleranceOverrideOpt = Some(800.0)
      ),
      // ************************************************************
      // Below are cases for splitting Slices with multiple replicas.
      // ************************************************************
      ReplicationTest(
        description = "Choose slice to split by perReplica load than total slice load (# driven)",
        // maxLoadHint = 1000.
        // totalRealLoad = 600.0.
        // totalReservationAdjustedLoad = 600 (totalLoad) + 1000 (maxLoadHint) * 1% * 3  = 630.0.
        // averageReservationAdjustedLoadPerResource = 630.0 / 3 = 210.0.
        // replicationThreshold = 210.0 + 1000 * 10% = 310.0.
        // deReplicationThreshold = 310.0 / 4 = 77.5
        // splitThreshold = 1000 * 10% = 100.
        //
        // Number of slice replicas = (3 + 2 + 2 * 45) = 95 < 96
        //                          = MIN_AVG_SLICE_REPLICAS * numResources.
        // So one slice needs to be split.
        predecessor = createProposal(
          // perReplicaLoad = 240.0 / 3 = 80.0.
          (("" -- 10) -> Seq("pod-0", "pod-1", "pod-2")).withPrimaryRateLoad(240),
          // perReplicaLoad = 180.0 / 2 = 90.0.
          ((10 -- 20) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(180),
          // perReplicaLoad = 180.0 / 45 / 2 = 2.0.
          ((20 -- ∞) -> Seq("pod-0", "pod-1")).subdivide(45, primaryRateLoadPerSlice = 180.0 / 45)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 3),
        // [10, 20) has higher perReplica load than ["", 10), so even if it has less total slice
        // load, [10, 20) will be split and ["", 10) will not be split.
        // Also, the load on ["", 10) is low, so it will be de-replicated into minReplicas = 2.
        expectedReplicas = Map(
          ("" -- 10, ReplicaCount(3)),
          (10 -- 15, ReplicaCount(2)),
          (15 -- 20, ReplicaCount(2))
        )
      ),
      ReplicationTest(
        description = "Split a slice if its per-replica load exceeds splitThreshold (load driven)",
        // splitThreshold = 1000.0 (maxLoadHint) * 10% = 100.0.
        predecessor = createProposal(
          // perReplicaLoad = 270.0 / 3 = 90.0 < splitThreshold.
          (("" -- 10) -> Seq("pod-0", "pod-1", "pod-2")).withPrimaryRateLoad(270),
          // perReplicaLoad = 220.0 / 2 = 110.0 > splitThreshold.
          ((10 -- 20) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(220),
          // Supply enough number of Slices so that the splitting is not driven by # of slices.
          // Those slices have relatively low
          ((20 -- ∞) -> Seq("pod-0", "pod-1")).subdivide(96, primaryRateLoadPerSlice = 10)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 3),
        // [10, 20) is split, ["", 10) is not.
        expectedReplicas = Map(
          ("" -- 10, ReplicaCount(2)),
          (10 -- 15, ReplicaCount(2)),
          (15 -- 20, ReplicaCount(2))
        )
      ),
      ReplicationTest(
        description = "Split a slice if its per-replica load exceeds splitThreshold " +
          " but is unaffected by churn penalties (load driven)",
        // splitThreshold = 1000.0 (maxLoadHint) * 10% = 100.0.
        predecessor = createProposal(
          // perReplicaLoad = 198.0 / 2 = 99.0 < splitThreshold.
          (("" -- 10) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(198),
          // perReplicaLoad = 202.0 / 2 = 101.0 > splitThreshold.
          ((10 -- 20) -> Seq("pod-0", "pod-1")).withPrimaryRateLoad(202),
          // Supply enough number of Slices so that the splitting is not driven by # of slices.
          // Those slices have relatively low
          ((20 -- ∞) -> Seq("pod-0", "pod-1")).subdivide(64, primaryRateLoadPerSlice = 10)
        ),
        sliceReplicaAgeOverride = Map(
          ("" -- 10, createTestSquid("pod-0")) -> 0.minute, // Max churn penalty.
          ("" -- 10, createTestSquid("pod-1")) -> 0.minute, // Max churn penalty.
          (10 -- 20, createTestSquid("pod-0")) -> 2.minutes, // No churn penalty.
          (10 -- 20, createTestSquid("pod-1")) -> 2.minutes // No churn penalty.
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 2),
        // [10, 20) is split, ["", 10) is not.
        expectedReplicas = Map(
          ("" -- 10, ReplicaCount(2)),
          (10 -- 15, ReplicaCount(2)),
          (15 -- 20, ReplicaCount(2))
        )
      ),
      ReplicationTest(
        description =
          "After de-replication, slice can be further split toward MIN_AVG_SLICE_REPLICAS",
        // Verify that, if the de-replication makes the total number of slice replicas to be below
        // MIN_AVG_SLICE_REPLICAS * numResources, the number of slice replicas will be further fixed
        // up to be at least MIN_AVG_SLICE_REPLICAS * numResources.
        //
        // Total number of replicas is 3 + 94 == 97 >= 96 == MIN_AVG_SLICE_REPLICAS * numResources.
        // But ["", 10) will be de-replicated because it's load is low. So the total number of
        // replicas will be 1 + 94 == 95 < MIN_AVG_SLICE_REPLICAS * numResources. So the hottest
        // slice replica will be split further to satisfy the min replica count.
        predecessor = createProposal(
          (("" -- 10) -> Seq("pod-0", "pod-1", "pod2")).withPrimaryRateLoad(1.0),
          ((10 -- ∞) -> Seq("pod-0")).subdivide(94, primaryRateLoadPerSlice = 0.0)
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3),
        expectedReplicas = Map(("" -- 5, ReplicaCount(1)), (5 -- 10, ReplicaCount(1)))
      )
    )

    for (testCase: ReplicationTest <- testCases) {
      testCase.run()
    }
  }

  test(
    "generateAssignment with replication_threshold_override MAX_LOAD_HINT_BASED behaves " +
    "correctly when the average pod load is low"
  ) {
    // Test plan: Verify end-to-end that when max-load-hint-based replication thresholds are
    // enabled, a key whose load is below 0.6 * max_load_hint is not replicated, even in a scenario
    // where the default (average-based) threshold would replicate it. Do so by creating a single
    // hot key with load 500, which is below 0.6 * max_load_hint (0.6 * 1000 = 600) but above the
    // default average-based maxDesiredLoad (the rest of the keyspace is cold, so the average per-
    // resource load is low). Then, when the hot key's load increases past the threshold, it is
    // replicated as needed.
    val numResources = 12
    val resourceNames: Seq[String] =
      (0 until numResources).map((index: Int) => s"resource$index")
    val resources: Resources = createResources(resourceNames: _*)

    val baseConfig: InternalTargetConfig =
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1000.0)
        .copy(
          keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = numResources)
        )
    val targetConfig: InternalTargetConfig = baseConfig.copy(
      loadBalancingConfig = baseConfig.loadBalancingConfig.copy(
        replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased
      )
    )
    val predecessor: Assignment = createAssignment(
      generation = 42,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ 42 -> Seq("resource0"),
      (10 -- 11) @@ 42 -> Seq("resource0"), // hot key
      (11 -- ∞) @@ 42 -> Seq("resource1")
    )

    // The single hot key carries load 500 < 0.6 * 1000 = 600, so it is below the replication
    // threshold and is not replicated; every slice keeps a single replica. The rest of the keyspace
    // is cold, so the average per-resource load is low and the default threshold would have
    // replicated the key.
    val loadMapNotReplicated: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 1.0),
        LoadMap.Entry(10 -- 11, 500.0),
        LoadMap.Entry(11 -- ∞, 1.0)
      )
      .build()
    val notReplicatedAssignment: Assignment =
      generateAssignment(target, targetConfig, resources, predecessor, loadMapNotReplicated)
    for (sliceAssignment: SliceAssignment <- notReplicatedAssignment.sliceAssignments) {
      assert(
        sliceAssignment.resourcesSet.size == 1,
        s"Slice ${sliceAssignment.slice} was unexpectedly replicated to " +
        s"${sliceAssignment.resourcesSet.size} replicas: ${sliceAssignment.resourcesSet.mkString}"
      )
    }

    // As the hot key's load increases, the assigner should keep adding replicas. Because the
    // average per-resource load stays low, the replication threshold remains the max-load-hint
    // value (0.6 * 1000 = 600), so a key of load L is replicated to ceil(L / 600) replicas.
    var predecessorAssignment: Assignment = notReplicatedAssignment
    val hotKeySlice: Slice = 10 -- 11
    for (expectedReplicas: Int <- 2 to 10) {
      // Keep the load in the band that yields that target replica count.
      val hotKeyLoad: Double = (expectedReplicas * 600.0) - 300.0
      val loadMapReplicated: LoadMap = LoadMap
        .newBuilder()
        .putLoad(
          LoadMap.Entry("" -- 10, 1.0),
          LoadMap.Entry(10 -- 11, hotKeyLoad),
          LoadMap.Entry(11 -- ∞, 1.0)
        )
        .build()
      val replicatedAssignment: Assignment =
        generateAssignment(
          target,
          targetConfig,
          resources,
          predecessorAssignment,
          loadMapReplicated
        )
      val hotKeyAssignment: SliceAssignment =
        replicatedAssignment.sliceMap.lookUp(hotKeySlice.lowInclusive)
      assert(
        hotKeyAssignment.slice == hotKeySlice &&
        hotKeyAssignment.resourcesSet.size == expectedReplicas,
        s"Expected the hot key slice $hotKeySlice to be replicated to $expectedReplicas replicas " +
        s"at load $hotKeyLoad, but got slice ${hotKeyAssignment.slice} with " +
        s"${hotKeyAssignment.resourcesSet.size} replica(s)"
      )
      for (sliceAssignment: SliceAssignment <- replicatedAssignment.sliceAssignments) {
        if (sliceAssignment.slice != hotKeySlice) {
          assert(
            sliceAssignment.resourcesSet.size == 1,
            s"Expected non-hot-key slice ${sliceAssignment.slice} to keep a single replica at " +
            s"load $hotKeyLoad, but it had ${sliceAssignment.resourcesSet.size} replicas: " +
            s"${sliceAssignment.resourcesSet.mkString}"
          )
        }
      }

      predecessorAssignment = replicatedAssignment
    }
  }

  test(
    "generateAssignment with replication_threshold_override MAX_LOAD_HINT_BASED behaves " +
    "correctly when the average pod load is high"
  ) {
    // Test plan: Verify end-to-end that when max-load-hint-based replication thresholds are enabled
    // but the average pod load is high, generateAssignment does not replicate keys if the hot key's
    // load is below maxDesiredLoad, even if it's above 0.6 * max_load_hint. Two cases are covered:
    // (1) three isolated hot keys of load 900 with max_load_hint = 100, and
    // (2) one isolated hot key of load 900 with max_load_hint = 1000 alongside enough additional
    // load that the average per-resource load is ~900.
    // Also verify that when the hot key's load is above maxDesiredLoad, it is replicated.

    // Case 1: three balanced hot keys of load 900 with max_load_hint = 100. The average
    // per-resource load is ~900, so adjustedMaxLoadHint = 900 and 0.6 * adjustedMaxLoadHint = 540
    // (which on its own would replicate a 900-load key), but maxDesiredLoad ~= 990 wins the
    // max(...) and no key is replicated.
    {
      val baseConfig: InternalTargetConfig =
        createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 100.0)
      val targetConfig: InternalTargetConfig = baseConfig.copy(
        loadBalancingConfig = baseConfig.loadBalancingConfig
          .copy(replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3)
      )
      val predecessor: Assignment = createAssignment(
        generation = 42,
        assignerServiceInfoOpt = None,
        ("" -- 10) @@ 42 -> Seq("resource0"),
        (10 -- 11) @@ 42 -> Seq("resource0"), // hot key
        (11 -- 20) @@ 42 -> Seq("resource1"),
        (20 -- 21) @@ 42 -> Seq("resource1"), // hot key
        (21 -- 30) @@ 42 -> Seq("resource2"),
        (30 -- 31) @@ 42 -> Seq("resource2"), // hot key
        (31 -- ∞) @@ 42 -> Seq("resource0")
      )
      // Three balanced single-key hot slices of load 900 make the average per-resource load ~900;
      // the rest of the keyspace is cold.
      val loadMap: LoadMap = LoadMap
        .newBuilder()
        .putLoad(
          LoadMap.Entry("" -- 10, 1.0),
          LoadMap.Entry(10 -- 11, 900.0),
          LoadMap.Entry(11 -- 20, 1.0),
          LoadMap.Entry(20 -- 21, 900.0),
          LoadMap.Entry(21 -- 30, 1.0),
          LoadMap.Entry(30 -- 31, 900.0),
          LoadMap.Entry(31 -- ∞, 1.0)
        )
        .build()
      val resources: Resources = createResources("resource0", "resource1", "resource2")
      val assignment: Assignment =
        generateAssignment(target, targetConfig, resources, predecessor, loadMap)

      assertDesirableAssignmentProperties(targetConfig, assignment, resources)
      for (sliceAssignment: SliceAssignment <- assignment.sliceAssignments) {
        assert(
          sliceAssignment.resourcesSet.size == 1,
          s"Case 1: slice ${sliceAssignment.slice} was unexpectedly replicated to " +
          s"${sliceAssignment.resourcesSet.size} replicas: ${sliceAssignment.resourcesSet.mkString}"
        )
      }
    }

    // Case 2: one isolated hot key of load 900 with max_load_hint = 1000. On its own the average
    // would be low and 0.6 * max_load_hint = 600 < 900 would replicate the key. Adding cold-but-
    // substantial filler load raises the average per-resource load to ~900, so maxDesiredLoad ~=
    // 1010 wins the max(...) and the key is not replicated. The filler is spread across resources
    // so the assignment can still be balanced.
    {
      val baseConfig: InternalTargetConfig =
        createConfigForLoadBalancing(
          ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
          maxLoadHint = 1000.0
        )
      val targetConfig: InternalTargetConfig = baseConfig.copy(
        loadBalancingConfig = baseConfig.loadBalancingConfig
          .copy(replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3)
      )
      val predecessor: Assignment = createAssignment(
        generation = 42,
        assignerServiceInfoOpt = None,
        ("" -- 10) @@ 42 -> Seq("resource0"),
        (10 -- 20) @@ 42 -> Seq("resource0"),
        (20 -- 1000) @@ 42 -> Seq("resource0"),
        (1000 -- 1001) @@ 42 -> Seq("resource1"), // hot key
        (1001 -- 2000) @@ 42 -> Seq("resource2"),
        (2000 -- 3000) @@ 42 -> Seq("resource2"),
        (3000 -- ∞) @@ 42 -> Seq("resource2")
      )
      val loadMap: LoadMap = LoadMap
        .newBuilder()
        .putLoad(
          LoadMap.Entry("" -- 10, 300.0),
          LoadMap.Entry(10 -- 20, 300.0),
          LoadMap.Entry(20 -- 1000, 300.0),
          LoadMap.Entry(1000 -- 1001, 900.0),
          LoadMap.Entry(1001 -- 2000, 300.0),
          LoadMap.Entry(2000 -- 3000, 300.0),
          LoadMap.Entry(3000 -- ∞, 300.0)
        )
        .build()
      val resources: Resources = createResources("resource0", "resource1", "resource2")
      val assignment: Assignment =
        generateAssignment(target, targetConfig, resources, predecessor, loadMap)

      assertDesirableAssignmentProperties(targetConfig, assignment, resources)
      for (sliceAssignment: SliceAssignment <- assignment.sliceAssignments) {
        assert(
          sliceAssignment.resourcesSet.size == 1,
          s"Case 2: slice ${sliceAssignment.slice} was unexpectedly replicated to " +
          s"${sliceAssignment.resourcesSet.size} replicas: ${sliceAssignment.resourcesSet.mkString}"
        )
      }
    }

    // Now, verify that if the hot key's load is above maxDesiredLoad, it is replicated. Create
    // 1800 units of filler load, but raise the hot key's load to 2000. The average per-resource
    // load is now ~1277, so maxDesiredLoad ~= 1404.
    {
      val baseConfig: InternalTargetConfig =
        createConfigForLoadBalancing(
          ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
          maxLoadHint = 1000.0
        )
      val targetConfig: InternalTargetConfig = baseConfig.copy(
        loadBalancingConfig = baseConfig.loadBalancingConfig
          .copy(replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3)
      )
      val predecessor: Assignment = createAssignment(
        generation = 42,
        assignerServiceInfoOpt = None,
        ("" -- 10) @@ 42 -> Seq("resource0"),
        (10 -- 20) @@ 42 -> Seq("resource0"),
        (20 -- 1000) @@ 42 -> Seq("resource0"),
        (1000 -- 1001) @@ 42 -> Seq("resource1"), // hot key
        (1001 -- 2000) @@ 42 -> Seq("resource2"),
        (2000 -- 3000) @@ 42 -> Seq("resource2"),
        (3000 -- ∞) @@ 42 -> Seq("resource2")
      )
      val loadMap: LoadMap = LoadMap
        .newBuilder()
        .putLoad(
          LoadMap.Entry("" -- 10, 300.0),
          LoadMap.Entry(10 -- 20, 300.0),
          LoadMap.Entry(20 -- 1000, 300.0),
          LoadMap.Entry(1000 -- 1001, 2000.0),
          LoadMap.Entry(1001 -- 2000, 300.0),
          LoadMap.Entry(2000 -- 3000, 300.0),
          LoadMap.Entry(3000 -- ∞, 300.0)
        )
        .build()
      val resources: Resources = createResources("resource0", "resource1", "resource2")
      val assignment: Assignment =
        generateAssignment(target, targetConfig, resources, predecessor, loadMap)

      val hotKeySlice: Slice = 1000 -- 1001
      val hotKeyAssignment: SliceAssignment =
        assignment.sliceMap.lookUp(hotKeySlice.lowInclusive)
      assert(
        hotKeyAssignment.slice == hotKeySlice && hotKeyAssignment.resourcesSet.size == 2,
        s"Expected the hot key slice $hotKeySlice to be replicated when its load (2000) exceeds " +
        s"maxDesiredLoad, but got slice ${hotKeyAssignment.slice} with " +
        s"${hotKeyAssignment.resourcesSet.size} replica(s)"
      )
      for (sliceAssignment: SliceAssignment <- assignment.sliceAssignments) {
        if (sliceAssignment.slice != hotKeySlice) {
          assert(
            sliceAssignment.resourcesSet.size == 1,
            s"Case 2: slice ${sliceAssignment.slice} was unexpectedly replicated to " +
            s"${sliceAssignment.resourcesSet.size} replicas: " +
            s"${sliceAssignment.resourcesSet.mkString}"
          )
        }
      }
    }
  }

  test(
    "generateAssignment with replication_threshold_override MAX_LOAD_HINT_BASED de-replicates " +
    "keys according to the max load hint threshold"
  ) {
    // Test plan: Verify end-to-end that when max-load-hint-based replication thresholds are
    // enabled, the de-replication threshold also follows the max load hint. It is a quarter of the
    // replication threshold, so here (average pod load low, max_load_hint = 1000) it is
    // 0.6 * 1000 / 4 = 150. A key that starts with two replicas keeps them while its per-replica
    // load stays above the threshold (load 350 -> per-replica 175 > 150), and is de-replicated
    // once its per-replica load falls below it (load 200 -> per-replica 100 < 150).
    val baseConfig: InternalTargetConfig =
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1000.0)
        .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3))
    val targetConfig: InternalTargetConfig = baseConfig.copy(
      loadBalancingConfig = baseConfig.loadBalancingConfig.copy(
        replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased
      )
    )
    // The hot key starts with two replicas; the rest of the keyspace is cold.
    val predecessor: Assignment = createAssignment(
      generation = 42,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ 42 -> Seq("resource0"),
      (10 -- 11) @@ 42 -> Seq("resource0", "resource1"), // hot key with two replicas
      (11 -- ∞) @@ 42 -> Seq("resource2")
    )
    val resources: Resources = createResources("resource0", "resource1", "resource2")
    val hotKeySlice: Slice = 10 -- 11

    // The hot key's per-replica load (350 / 2 = 175) stays above the de-replication threshold
    // (150), so it keeps both replicas.
    val loadMapRetained: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 1.0),
        LoadMap.Entry(10 -- 11, 350.0),
        LoadMap.Entry(11 -- ∞, 1.0)
      )
      .build()
    val retainedAssignment: Assignment =
      generateAssignment(target, targetConfig, resources, predecessor, loadMapRetained)
    val retainedHotKey: SliceAssignment =
      retainedAssignment.sliceMap.lookUp(hotKeySlice.lowInclusive)
    assert(
      retainedHotKey.slice == hotKeySlice && retainedHotKey.resourcesSet.size == 2,
      s"Expected the hot key slice $hotKeySlice to keep 2 replicas at load 350, but got slice " +
      s"${retainedHotKey.slice} with ${retainedHotKey.resourcesSet.size} replica(s)"
    )

    // When the hot key's load drops to 200, its per-replica load (200 / 2 = 100) falls below the
    // de-replication threshold (150), so it is de-replicated to 1 replica.
    val loadMapDeReplicated: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 1.0),
        LoadMap.Entry(10 -- 11, 200.0),
        LoadMap.Entry(11 -- ∞, 1.0)
      )
      .build()
    val deReplicatedAssignment: Assignment =
      generateAssignment(target, targetConfig, resources, predecessor, loadMapDeReplicated)
    val deReplicatedHotKey: SliceAssignment =
      deReplicatedAssignment.sliceMap.lookUp(hotKeySlice.lowInclusive)
    assert(
      deReplicatedHotKey.slice == hotKeySlice && deReplicatedHotKey.resourcesSet.size == 1,
      s"Expected the hot key slice $hotKeySlice to be de-replicated to 1 replica at load 200, " +
      s"but got slice ${deReplicatedHotKey.slice} with ${deReplicatedHotKey.resourcesSet.size} " +
      s"replica(s)"
    )
  }

  test("Size de-replication removes the replicas that are cheapest per unit of size saved") {
    // Test plan: Verify that the size pass of the de-replication phase removes one replica at a
    // time from the Slice with the lowest raw load per replica (after removal) per unit of size,
    // stops once the total target size fits within the size limit hint with headroom, never
    // goes below the minimum number of replicas, and never leaves a Slice above the replication
    // threshold. Do this by running the de-replication phase on three replicated Slices with
    // different loads and sizes, with min replicas 1 and 2, and checking the resulting replica
    // counts.
    val resources: Resources = createResources("pod-0", "pod-1", "pod-2", "pod-3")
    val generation: Generation = createLooseGeneration(42)
    val sliceA: Slice = "" -- 10L
    val sliceB: Slice = 10L -- 20L
    val sliceC: Slice = 20L -- 30L
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      sliceA @@ generation -> Seq("pod-0", "pod-1", "pod-2"),
      sliceB @@ generation -> Seq("pod-1", "pod-2", "pod-3"),
      sliceC @@ generation -> Seq("pod-0", "pod-2", "pod-3"),
      (30L -- ∞) @@ generation -> Seq("pod-0")
    )
    // Costs per unit of size saved for the first removal (load / 2 / size): A = 0.75, B = 3,
    // C = 0.3. For the second removal (load / 1 / size): A = 1.5, B = 6, C = 0.6. The per-replica
    // loads (50, 20, 20) are all above the load-based de-replication threshold. The replication
    // threshold is the average load per resource plus a small tolerance, 270 / 4 = 67.5+, so A
    // cannot drop to 2 replicas (75 per replica) while B and C can drop to 1 (60 per replica).
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry(sliceA, 150.0),
        LoadMap.Entry(sliceB, 60.0),
        LoadMap.Entry(sliceC, 60.0)
      )
      .build()
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(
        SizeMap.Entry(sliceA, 100.0),
        SizeMap.Entry(sliceB, 10.0),
        SizeMap.Entry(sliceC, 100.0)
      )
      .build()
    // The total target size is 3 * (100 + 10 + 100) = 630. With a hint of 135, the
    // de-replication threshold is 135 * 4 / 1.2 = 450.
    val sizeLimitHint: Double = 135

    // With min replicas 1, C (cost 0.3) then C again (cost 0.6) brings the total to 430 <= 450.
    val minReplicas1Config: Algorithm.Config = createAlgorithmConfig(
      withSizeLimit(
        createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1)
          .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3)),
        sizeLimitHint
      ),
      resources,
      loadMap
    )
    // The expected counts rely on where the load thresholds fall, so check them first. Every
    // per-replica load (50, 20, 20) is above the load-based de-replication threshold, so only the
    // size pass removes replicas. The replication threshold is at least 60, so B or C can drop to
    // one replica (60), and below 75, so A cannot drop to two replicas (75).
    assert(minReplicas1Config.desiredLoadRange.deReplicateThreshold < 20, s"$minReplicas1Config")
    assert(minReplicas1Config.desiredLoadRange.replicateThreshold >= 60, s"$minReplicas1Config")
    assert(minReplicas1Config.desiredLoadRange.replicateThreshold < 75, s"$minReplicas1Config")
    val minReplicas1Assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
    DereplicatePhase.deReplicate(minReplicas1Config, minReplicas1Assignment)
    val minReplicas1Counts: Map[Slice, Int] = minReplicas1Assignment.sliceAssignmentsIterator.map {
      sliceAssignment: minReplicas1Assignment.MutableSliceAssignment =>
        (sliceAssignment.slice, sliceAssignment.currentNumReplicas)
    }.toMap
    assert(minReplicas1Counts(sliceA) == 3)
    assert(minReplicas1Counts(sliceB) == 3)
    assert(minReplicas1Counts(sliceC) == 1)

    // With min replicas 2, C (cost 0.3) goes first. A (cost 0.75) is next cheapest but would exceed
    // the replication threshold, so B (cost 3) goes instead, leaving the total at 520 > 450. The
    // load thresholds don't depend on min replicas, so the checks above still hold.
    val minReplicas2Config: Algorithm.Config = createAlgorithmConfig(
      withSizeLimit(
        createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 1)
          .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 2, maxReplicas = 3)),
        sizeLimitHint
      ),
      resources,
      loadMap
    )
    val minReplicas2Assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
    DereplicatePhase.deReplicate(minReplicas2Config, minReplicas2Assignment)
    val minReplicas2Counts: Map[Slice, Int] = minReplicas2Assignment.sliceAssignmentsIterator.map {
      sliceAssignment: minReplicas2Assignment.MutableSliceAssignment =>
        (sliceAssignment.slice, sliceAssignment.currentNumReplicas)
    }.toMap
    assert(minReplicas2Counts(sliceA) == 3)
    assert(minReplicas2Counts(sliceB) == 2)
    assert(minReplicas2Counts(sliceC) == 2)
  }

  test("Slices replicated for load are not de-replicated for size") {
    // Test plan: Verify that the size pass of the de-replication phase never removes a replica that
    // the load requires, and that the maximum desired size is relaxed instead. Do this by creating
    // a hot key whose load requires 3 replicas and whose replicas do not fit within the size limit
    // hint across all resources (with headroom), and checking its replica count and the maximum
    // desired size with and without a size limit.
    val resources: Resources = createNResources(4)
    val hotKey: SliceKey = "hot-key"
    val hotKeySlice: Slice = hotKey -- hotKey.successor()
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- hotKey, 10.0),
        LoadMap.Entry(hotKeySlice, 300.0),
        LoadMap.Entry(hotKey.successor() -- ∞, 10.0)
      )
      .build()
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(
        SizeMap.Entry("" -- hotKey, 75.0),
        SizeMap.Entry(hotKeySlice, 90.0),
        SizeMap.Entry(hotKey.successor() -- ∞, 75.0)
      )
      .build()
    val config: InternalTargetConfig = createConfigForLoadBalancing(ChurnConfig.DEFAULT, 100)
      .copy(keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 3))

    // Returns the assignment after several rounds with `targetConfig`.
    def generateAssignmentRounds(targetConfig: InternalTargetConfig): Assignment = {
      var assignment: Assignment =
        generateInitialAssignment(target, resources, targetConfig.keyReplicationConfig)
      for (_ <- 0 until 10) {
        assignment = generateAssignmentWithSizes(
          target,
          targetConfig,
          resources,
          assignment,
          loadMap,
          Some(sizeMap)
        )
      }
      assignment
    }

    // Without a size limit, the hot key is replicated as much as allowed.
    val withoutLimit: Assignment = generateAssignmentRounds(config)
    assert(withoutLimit.sliceMap.lookUp(hotKey).resourcesSet.size == 3)

    // With a size limit hint of 100, the de-replication threshold is 100 * 4 / 1.2 = 333.3. Three
    // replicas of the hot key yield a total target size of 420, while two would yield 330, but
    // two replicas would bear 150 load each, above the replication threshold (at most
    // 80 + 40 = 120). So the hot key keeps 3 replicas, and the maximum desired size is relaxed to
    // 420 / 4 * 1.2 = 126.
    val sizeLimitHint: Double = 100
    val withLimit: Assignment = generateAssignmentRounds(withSizeLimit(config, sizeLimitHint))
    assert(withLimit.sliceMap.lookUp(hotKey).resourcesSet.size == 3)
    val maxDesiredSize: Double = getMaxDesiredSize(sizeLimitHint, resources, withLimit, sizeMap)
    assert(Math.abs(maxDesiredSize - 126) < 1e-6, s"$maxDesiredSize")
  }
}
