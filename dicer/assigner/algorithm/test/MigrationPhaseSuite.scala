package com.databricks.dicer.assigner.algorithm

import scala.concurrent.duration._

import com.databricks.dicer.assigner.config.ChurnConfig
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.KeyReplicationConfig
import com.databricks.dicer.assigner.MigrationTestAssignment
import com.databricks.dicer.assigner.MigrationTestAssignment.{
  TestResourceAssignmentFluent,
  TestSliceReplica,
  doubleToTestSliceReplica
}
import com.databricks.dicer.assigner.MigrationTestAssignment.TestSliceReplica.{`--`, `---`}
import com.databricks.dicer.assigner.algorithm.MigrationPhaseSuite.SizeHeavyLowLoadResult
import com.databricks.dicer.common.{Assignment, Generation, SliceWithResources}
import com.databricks.dicer.friend.SliceMap
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  createAssignment,
  createLooseGeneration,
  createResources,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.Slice

/** Tests for the migration phase of the algorithm (see [[MigrationPhase]]). */
class MigrationPhaseSuite extends AlgorithmPhaseSuiteBase {

  /**
   * Runs the migration phase on three existing resources with size limits enabled, where the max
   * desired size is twice the max desired load (so normalized size is half of size). pod-0 has 8
   * Slices, each with load 2.75 and size `pod0SliceSize`. pod-1 and pod-2 each have 7 Slices, each
   * with load 7 and size `otherSliceSize`. Load is 22 on pod-0 and 49 on each of the others, so
   * for existing resources the desired load range is [30, 50]: pod-0's load is below the minimum,
   * and pod-1 and pod-2 do not need cooling as long as their sizes stay below 100.
   */
  private def migrateSizeHeavyLowLoadResource(
      pod0SliceSize: Double,
      otherSliceSize: Double): SizeHeavyLowLoadResult = {
    val resourceNames: Seq[String] = Seq("pod-0", "pod-1", "pod-2")
    val resources: Resources = createResources(resourceNames: _*)
    val generation: Generation = createLooseGeneration(42)
    val slices: Vector[Slice] = (0 until 22).map { i: Int =>
      if (i == 0) "" -- 10L else if (i < 21) (i * 10L) -- ((i + 1) * 10L) else (i * 10L) -- ∞
    }.toVector
    val pod0Slices: Vector[Slice] = slices.take(8)
    val pod1Slices: Vector[Slice] = slices.slice(8, 15)
    val pod2Slices: Vector[Slice] = slices.drop(15)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      pod0Slices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-0")
      } ++ pod1Slices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-1")
      } ++ pod2Slices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-2")
      }
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(pod0Slices.map { slice: Slice =>
        LoadMap.Entry(slice, 2.75)
      }: _*)
      .putLoad((pod1Slices ++ pod2Slices).map { slice: Slice =>
        LoadMap.Entry(slice, 7.0)
      }: _*)
      .build()
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(pod0Slices.map { slice: Slice =>
        SizeMap.Entry(slice, pod0SliceSize)
      }: _*)
      .putSize((pod1Slices ++ pod2Slices).map { slice: Slice =>
        SizeMap.Entry(slice, otherSliceSize)
      }: _*)
      .build()
    val config: Algorithm.Config = createAlgorithmConfig(
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 100),
      resources,
      loadMap
    )
    val maxDesiredLoad: Double = config.desiredLoadRange.maxDesiredLoad
    val assignment: MutableAssignment =
      createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
    assignment.lockReplicaCounts()
    assignment.enableSizeLimit(maxDesiredLoad, maxDesiredSize = 2 * maxDesiredLoad)

    // Returns the heat of each resource bearing `sliceAssignments`, which have one replica each.
    // Resources are excluded as the migration phase completes, so heat is computed from the Slice
    // assignments rather than from resource states.
    def heatByResource(sliceAssignments: SliceMap[SliceWithResources]): Map[String, Double] = {
      resourceNames.map { name: String =>
        name -> assignment.heatOf(
          totalByResource(sliceAssignments, name, loadMap.getLoad),
          totalByResource(sliceAssignments, name, sizeMap.getSize)
        )
      }.toMap
    }

    val heatBeforeByResource: Map[String, Double] = heatByResource(assignment.toSliceAssignments)
    MigrationPhase.migrate(config, assignment)
    assignment.forTest.checkInvariants()
    val sliceAssignmentsAfter: SliceMap[SliceWithResources] = assignment.toSliceAssignments
    // Churn penalties are zero, so effective load equals raw load.
    SizeHeavyLowLoadResult(
      minDesiredLoad = config.desiredLoadRange.minDesiredLoadExistingResource,
      maxDesiredLoad = maxDesiredLoad,
      heatBeforeByResource = heatBeforeByResource,
      heatAfterByResource = heatByResource(sliceAssignmentsAfter),
      loadAfterByResource = resourceNames.map { name: String =>
        name -> totalByResource(sliceAssignmentsAfter, name, loadMap.getLoad)
      }.toMap,
      sizeAfterByResource = resourceNames.map { name: String =>
        name -> totalByResource(sliceAssignmentsAfter, name, sizeMap.getSize)
      }.toMap
    )
  }

  /**
   * Returns the sum of `metric` over the Slices in `sliceAssignments` that are assigned to the
   * resource named `resourceName`.
   */
  private def totalByResource(
      sliceAssignments: SliceMap[SliceWithResources],
      resourceName: String,
      metric: Slice => Double): Double = {
    sliceAssignments.entries.collect {
      case sliceWithResources: SliceWithResources
          if sliceWithResources.resources.contains(toSquid(resourceName)) =>
        metric(sliceWithResources.slice)
    }.sum
  }

  test("Migrates slices to balance load across resources according to expected heuristics") {
    // Test plan: Verify that the migration phase of the algorithm behaves according to the expected
    // set of rules (e.g. greedily considers moves from hottest resource to coldest, skips the
    // hottest slice on the source, avoids moves that make the destination hotter than the source,
    // takes churn penalty into account when considering a move, etc.). Verify this by running the
    // algorithm against various input assignments and checking that the resulting assignment meets
    // the expected properties (see comments above each test case for details of the expectations).

    // Shorthand to create a FiniteDuration of `value` seconds using `sec` suffix after the value.
    // Used to shorten the row length of MigrationTestAssignment tables to make the rows aligned
    // literally.
    implicit class DoubleToDurationFluent(value: Double) {
      def sec: FiniteDuration = value.seconds
    }

    val testCases: Seq[MigrationTestCase] = Seq(
      // Verify: Nothing gets migrated if the assignment is already perfectly load balanced.
      MigrationTestCase(
        description = "already perfectly balanced",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, 20.0, --.-, --.-, --.-, --.-) withTotal 40.0,
          "resource1" --> Seq(--.-, --.-, 10.0, 25.0, 5.00, --.-) withTotal 40.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, 40.0) withTotal 40.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, 20.0, --.-, --.-, --.-, --.-) withTotal 40.0,
          "resource1" --> Seq(--.-, --.-, 10.0, 25.0, 5.00, --.-) withTotal 40.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, 40.0) withTotal 40.0
        )
      ),
      // Verify: Nothing gets migrated if the assignment is already load balanced to within the
      // imbalance tolerance (all resources have total load that is average resource load +/- 10% of
      // the max load hint, or 40 +/- 10).
      MigrationTestCase(
        description = "already close enough",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, 29.0, --.-, --.-, --.-, --.-) withTotal 49.0,
          "resource1" --> Seq(--.-, --.-, 10.0, 25.0, 5.00, --.-) withTotal 40.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, 31.0) withTotal 31.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, 29.0, --.-, --.-, --.-, --.-) withTotal 49.0,
          "resource1" --> Seq(--.-, --.-, 10.0, 25.0, 5.00, --.-) withTotal 40.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, 31.0) withTotal 31.0
        )
      ),
      // Verify: Skips considering the hottest slice on the source as a candidate for migration as a
      // heuristic to avoid the hot potato problem. Check this by constructing an assignment where
      // perfect load balancing *could* have been achieved by moving the hottest slice on resource1
      // to resource2, but the algorithm skips this move and instead migrates the second hottest
      // slice on resource1 to resource2.
      MigrationTestCase(
        description = "skips hottest slice on resource to avoid hot potato",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(50, 30, --, --, --, --, --, --, --, --, --) withTotal 80,
          "resource1" --> Seq(--, --, 10, 10, 15, 15, 15, 15, 20, --, --) withTotal 100,
          "resource2" --> Seq(--, --, --, --, --, --, --, --, --, 30, 30) withTotal 60
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(50, 30, --, --, --, --, --, --, --, --, --) withTotal 80,
          // Note that if the Slice with load 20.0 (rather than the 15.0 one that is actually moved)
          // is moved to resource2, each resource will have perfect 80.0 load. But the Algorithm
          // does not do so to avoid hot potato problem.
          "resource1" --> Seq(--, --, 10, 10, 15, 15, 15, --, 20, --, --) withTotal 85,
          "resource2" --> Seq(--, --, --, --, --, --, --, 15, --, 30, 30) withTotal 75
        )
      ),
      // Verify: Skips considering moves where the destination would become hotter than the source.
      // Check this by constructing an assignment where the second hottest slice on resource1 could
      // have been moved to resource2 to meet the imbalance tolerance (resulting in loads 80, 75,
      // 85), but the algorithm skips this move because it would make resource2 hotter than
      // resource1 (and in this case, the next candidate move turns out to be optimal).
      MigrationTestCase(
        description =
          "migration of third hottest slice in resource1 to resource2 restores perfect balance",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 15.0, 20.0, 25.0, 40.0, --.-, --.-) withTotal 100.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, --.-, 30.0, 30.0) withTotal 60.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 15.0, --.-, 25.0, 40.0, --.-, --.-) withTotal 80.0,
          "resource2" --> Seq(--.-, --.-, --.-, 20.0, --.-, --.-, 30.0, 30.0) withTotal 80.0
        )
      ),
      // Verify: Skips considering moves where the destination would become hotter than the source,
      // even if the skipping cannot result in perfect load balancing. Check this by constructing an
      // assignment similar to the one in the above test case, but adjusted slightly so that the
      // result is an assignment that is not perfectly balanced.
      MigrationTestCase(
        description = "migration of third hottest slice in resource1 to resource2 is good enough",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 16.0, 19.0, 25.0, 40.0, --.-, --.-) withTotal 100.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, --.-, 30.0, 30.0) withTotal 60.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 16.0, --.-, 25.0, 40.0, --.-, --.-) withTotal 81.0,
          "resource2" --> Seq(--.-, --.-, --.-, 19.0, --.-, --.-, 30.0, 30.0) withTotal 79.0
        )
      ),
      // Verify: Skips considering moves where the destination would become hotter than the source,
      // even if the skipping would result in a less load balanced assignment. Check this by
      // constructing an assignment where moving the second hottest Slice (21.0) on resource1 to
      // resource2 would have resulted in (80, 79, 81), but the algorithm skips this move because it
      // would make resource2 hotter than resource1, and instead chooses to move the third hottest
      // Slice on resource1 to resource2, resulting in (80, 85, 75) which is less optimal.
      MigrationTestCase(
        description = "sub-optimal example",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 12.0, 12.0, 15.0, 21.0, 40.0, --.-, --.-) withTotal 100.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, --.-, --.-, --.-, 30.0, 30.0) withTotal 60.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(50.0, 30.0, --.-, --.-, --.-, --.-, --.-, --.-, --.-) withTotal 80.0,
          "resource1" --> Seq(--.-, --.-, 12.0, 12.0, --.-, 21.0, 40.0, --.-, --.-) withTotal 85.0,
          "resource2" --> Seq(--.-, --.-, --.-, --.-, 15.0, --.-, --.-, 30.0, 30.0) withTotal 75.0
        )
      ),
      // Verify: Takes post-move effective load at the target into account when considering a move.
      // Check this by constructing an assignment where the second-hottest Slice on resource0 would
      // be moved to resource1 if the algorithm considered only the current effective load at the
      // source, but instead skips it because resource1 would become hotter than the source when
      // taking the new (max) churn penalty into account.
      MigrationTestCase(
        description = "max churn penalty at target",
        // Churn penalty ramps from 50% down to 0% over ten seconds.
        churnConfig = ChurnConfig(maxPenaltyRatio = 0.5, duration = 10.seconds),
        predecessor = MigrationTestAssignment.create(
          // If the algo only considered the pre-move effective load at the target when migrating,
          // moving this Slice to resource1 would result in 700/700 perfect load balancing.
          // However, taking post-move churn penalty (max) into account the split would be 700/850
          // (300 * 50% = +150 penalty), so we expect this to be skipped.
          //
          // total rawLoad = effectiveLoad = 1000
          "resource0" -->
          Seq(100 @@ 10.sec, 200 @@ 10.sec, 300 @@ 10.sec, 400 @@ 10.sec, --.--.--.--.-),
          // total rawLoad = effectiveLoad = 400
          "resource1" -->
          Seq(--.--.--.--.-, --.--.--.--.-, --.--.--.--.-, --.--.--.--.-, 400 @@ 10.sec)
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(100, ---, 300, 400, ---),
          // total rawLoad = 600, total effectiveLoad = 700 < 800, so the movement of the 200.0
          // Slice could happen.
          // Effective load:       300,           400,           700
          "resource1" --> Seq(---, 200, ---, ---, 400) withTotal 600
        ),
        assignmentAge = Duration.Zero // ages of individual Slices specified are in `predecessor`
      ),
      // Verify: Takes effective load at the source into account when considering a move. Similar to
      // the previous test case, except that here all the slices on resource0 were just moved to
      // resource0 (age = 0 seconds) and so have max churn. Since the Slices have max churn,
      // resource0 is considered overall hotter than in the previous test case, and now the second
      // hottest Slice (300.0) can be moved without making the targets total effective load hotter
      // than the source's.
      MigrationTestCase(
        description = "churn penalty at source",
        // Churn penalty ramps from 50% down to 0% over ten seconds.
        churnConfig = ChurnConfig(maxPenaltyRatio = 0.5, duration = 10.seconds),
        predecessor = MigrationTestAssignment.create(
          // total rawLoad = effectiveLoad = 1000
          "resource0" -->
          // If the algo only considered raw load at the source when migrating (but effective load
          // at the target), moving the slice with 300.0 load to resource1 would result in
          // 700/850 and thus not be considered a good move (because it makes the target hotter
          // than the source). But since it considers effective load on both sides, the result
          // of moving this slice to the target means the effective load is 1050/850, which is a
          // good move that the algo should take.
          //
          // Effective load:
          //  * 1.5 = 150,  * 1.5 = 300,  * 1.5 = 450,  * 1.5 = 600,                           1500
          Seq(100 @@ 0.sec, 200 @@ 0.sec, 300 @@ 0.sec, 400 @@ 0.sec, --.--.--.--.-) withTotal 1000,
          "resource1" -->
          // Effective load:                                          400,                     400
          Seq(--.--.--.-.-, --.--.--.-.-, --.--.--.-.-, --.--.--.-.-, 400 @@ 10.sec) withTotal 400
        ),
        expectedOutput = MigrationTestAssignment.create(
          // Effective load:  150, 300,      600,                1050
          "resource0" --> Seq(100, 200, ---, 400, ---) withTotal 700,
          // Effective load:            450,      400            850
          "resource1" --> Seq(---, ---, 300, ---, 400) withTotal 700
        ),
        assignmentAge = Duration.Zero // ages of individual Slices specified are in `predecessor`
      ),
      // Verify: Calculates churn penalty based on the age of the assignment. Similar setup as the
      // previous test, but where the age of the assignments on resource0 are 6 seconds, making the
      // churn penalty at the source 20% instead of 50% (above). This lowers the effective load at
      // the source enough that the second hottest Slice gets skipped, as moving it now makes the
      // target hotter than the source.
      MigrationTestCase(
        description = "churn penalty scaled by time",
        // Churn penalty ramps from 50% down to 0% over ten seconds.
        churnConfig = ChurnConfig(maxPenaltyRatio = 0.5, duration = 10.seconds),
        predecessor = MigrationTestAssignment.create(
          "resource0" -->
          // If we moved the 200.0 Slice from resource0 (-240) to resource1 (+300), the net effect
          // on effective load would be 1200-240=960 (resource0) > 700=400+300 (resource1), so it
          // is possible to happen.
          //
          // If we moved the 300.0 Slice from resource0 (-360) to resource1 (+450), the net effect
          // on effective load would be 1200-360=840 (resource0) < 850=400+450 (resource1), so it
          // should be skipped.
          //
          // Effective load:
          //  * 1.2 = 120,  * 1.2 = 240,  * 1.2 = 360,  * 1.2 = 480,                           1200
          Seq(100 @@ 6.sec, 200 @@ 6.sec, 300 @@ 6.sec, 400 @@ 6.sec, --.--.--.--.-) withTotal 1000,
          "resource1" -->
          // Effective load:                                          400,                     400
          Seq(--.--.--.-.-, --.--.--.-.-, --.--.--.-.-, --.--.--.-.-, 400 @@ 10.sec) withTotal 400
        ),
        expectedOutput = MigrationTestAssignment.create(
          // Effective load:  120,      360, 480                 960
          "resource0" --> Seq(100, ---, 300, 400, ---) withTotal 800,
          // Effective load:       300            400            700
          "resource1" --> Seq(---, 200, ---, ---, 400) withTotal 600
        ),
        assignmentAge = Duration.Zero // ages of individual Slices specified are in `predecessor`
      ),
      MigrationTestCase(
        description = "moves beyond the resources for which there's nothing to do",
        // Verify: Even if there's nothing that can be done for the hottest resource (e.g. because
        // it is assigned a single hot slice), the Algorithm will still consider moves for the other
        // resources. Check this by constructing an assignment where resource0 has a single slice
        // with load 100, and two other resources with load 80 and 60. Because the imbalance
        // tolerance is +/- 10, the Algorithm should move past the hottest resource and consider
        // heating up the resource with 60 load using slice(s) from the resource with 80 load.
        //
        // This is a regression test for a bug in the algo where it would early exit the migration
        // phase if it encountered a resource that had no candidate slices to move to other
        // resources.
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(100.0, ---, --.-, --.-, --.-, --.-) withTotal 100.0,
          "resource1" --> Seq(--.--, 5.0, 20.0, 55.0, --.-, --.-) withTotal 80.0,
          "resource2" --> Seq(--.--, ---, --.-, --.-, 30.0, 30.0) withTotal 60.0
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(100.0, ---, --.-, --.-, --.-, --.-) withTotal 100.0,
          "resource1" --> Seq(--.--, ---, 20.0, 55.0, --.-, --.-) withTotal 75.0,
          "resource2" --> Seq(--.--, 5.0, --.-, --.-, 30.0, 30.0) withTotal 65.0
        )
      ),
      MigrationTestCase(
        description = "Migration phase can heat up a new resource",
        // Verify: The migration phase is able to assign slices to a new resource and heat it up.
        // Verify this by creating a predecessor with 3 resources, and supplying the algorithm with
        // 4 resources where 1 of them is newly joined. Verify the new resource is heated up in the
        // new assignment.
        // Historical note: This test case also intentionally constructs a scenario where the new
        // resource (resource3 below) is joined at a time when the hottest existing resource has
        // only 1 hot slice (see resource2 below). This case historically triggered a production
        // incident with a buggy attempted Algorithm change, where the single slice on the hottest
        // resource incorrectly short-circuit terminates the migration phase, leaving the new
        // resource with no assigned slice. See
        // <internal link>
        // for more information.
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, 10.0, --.-, --.-) withTotal 30.0,
          "resource1" --> Seq(--.-, --.-, 20.0, --.-) withTotal 20.0,
          "resource2" --> Seq(--.-, --.-, --.-, 80.0) withTotal 80.0
        ),
        resourcesOverrideOpt = // resource3 is the new resource.
          Some(Resources.create(Set("resource0", "resource1", "resource2", "resource3"))),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(20.0, --.-, --.-, --.-) withTotal 20.0,
          "resource1" --> Seq(--.-, --.-, 20.0, --.-) withTotal 20.0,
          "resource2" --> Seq(--.-, --.-, --.-, 80.0) withTotal 80.0,
          "resource3" --> Seq(--.-, 10.0, --.-, --.-) withTotal 10.0
        )
      ),
      MigrationTestCase(
        description = "Migration phase should heat up new resource to average load",
        predecessor = {
          // Predecessor has only one resource with 10 slices, each has load 10. Total load = 100.
          val loads: Seq[TestSliceReplica.Assigned] = (0 until 10).map { _ =>
            TestSliceReplica.Assigned(10.0, continuouslyAssignedDuration = Duration.Zero)
          }
          MigrationTestAssignment.create(
            "resource0" --> loads
          )
        },
        resourcesOverrideOpt = // resource1 is the new resource.
          Some(Resources.create(Set("resource0", "resource1"))),
        // Note MaxLoadHint = 100 and ImbalanceToleranceHint = Default in this test, so
        // [40, 60] is a balanced load with tolerance. However, resource1 is a new resource, and
        // we want to heat the new resource up to average load, so finally both resources have
        // 50 load.
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(10, 10, 10, 10, 10, --, --, --, --, --),
          "resource1" --> Seq(--, --, --, --, --, 10, 10, 10, 10, 10)
        )
      ),
      MigrationTestCase(
        description = "Overheated source with two large slices should migrate last slice to target",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, 20, 10) withTotal 30.0,
          "resource1" --> Seq(90, 85, --, --) withTotal 175.0 // Two hot slices on resource1.
        ),
        // The simple migration rule would typically prevent swapping the ranks of resource0 and
        // resource1, but the "last resort" migration rule allows it because resource1 is
        // overheated and LB is improved by migrating the Slice with load 85 to resource0.
        //
        // After migrating the 85, resource0 becomes hotter than resource1, so the algorithm can
        // then migrate the 10 from resource0 to resource1 in the same migration phase to further
        // improve load balancing. This demonstrates that the "last resort" rule can enable a swap
        // within the migration phase.
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(--, 85, 20, --) withTotal 105.0,
          "resource1" --> Seq(90, --, --, 10) withTotal 100.0
        )
      ),
      MigrationTestCase(
        description = "Overheated source with two large slices stuck in migration phase",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, 55, 45) withTotal 100.0,
          "resource1" --> Seq(90, 85, --, --) withTotal 175.0 // Two hot slices on resource1.
        ),
        // Neither hot slice assigned to resource1 can be migrated without heating resource0 above
        // the load already borne by resource1 (100 + 85 > 175). This demonstrates that the "last
        // resort" rule does not address all cases, since it's unable to swap the slices with load
        // 85 and 55 in one step, even though that would be a better outcome.
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, 55, 45) withTotal 100.0,
          "resource1" --> Seq(90, 85, --, --) withTotal 175.0
        )
      ),
      MigrationTestCase(
        description = "Last resort rule does not apply when source is not above max desired load",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, 55, 45, 65) withTotal 165.0,
          "resource1" --> Seq(90, 85, --, --, --) withTotal 175.0 // Two hot slices on resource1.
        ),
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, 55, 45, 65) withTotal 165.0,
          "resource1" --> Seq(90, 85, --, --, --) withTotal 175.0
        )
      ),
      MigrationTestCase(
        description = "Last resort rule does not apply when hot slice is not the last slice",
        predecessor = MigrationTestAssignment.create(
          "resource0" --> Seq(--, --, --, 10, 10) withTotal 20.0,
          "resource1" --> Seq(90, 10, 85, --, --) withTotal 185.0
        ),
        // Only the smallest Slice on resource1 can be migrated.
        expectedOutput = MigrationTestAssignment.create(
          "resource0" --> Seq(--, 10, --, 10, 10) withTotal 30.0,
          "resource1" --> Seq(90, --, 85, --, --) withTotal 175.0
        )
      )
    )
    for (testCase <- testCases) {
      testCase.run()
    }
  }

  test("Asymmetric key replication: migration phase") {
    // Test plan: Verify that the migration phase of the algorithm behaves according to the expected
    // set of rules for multiple replicas. Verify this by running the algorithm against various
    // input assignments and checking that the resulting assignment meets the expected properties
    // (see comments in each test case for details of the expectations). Note that some of these
    // rules are already verified in the migration tests for single replica ("Migrates slices to
    // balance load across resources according to expected heuristics"), and this test will double
    // verify them for multiple replicas.

    val testCases: Seq[MigrationTestCase] = Seq(
      MigrationTestCase(
        description = "Migration won't happen for replicas when load imbalance is within tolerance",
        // Verify: Migration won't happen for replicas when load imbalance is within tolerance.
        // With 100.0 maxLoadHint and DEFAULT imbalance tolerance ratio, the imbalance tolerance is
        // roughly 10.0, so the predecessor is already balanced.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(10.0, --.-, 15.0) withTotal 25.0,
          "pod1" --> Seq(10.0, 15.0, --.-) withTotal 25.0,
          "pod2" --> Seq(--.-, 15.0, 15.0) withTotal 30.0
        ),
        // Exactly the same as the predecessor.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(10.0, --.-, 15.0) withTotal 25.0,
          "pod1" --> Seq(10.0, 15.0, --.-) withTotal 25.0,
          "pod2" --> Seq(--.-, 15.0, 15.0) withTotal 30.0
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)
      ),
      MigrationTestCase(
        description = "Hottest slice replica will be skipped",
        // Verify: Hottest slice replica will be skipped. In the predecessor assignment, if the
        // slice replica with 35.0 load is moved from pod0 to pod2, it will achieve perfect balanced
        // load [100.0, 100.0, 100.0]. But 35.0 is the hottest slice replica so it is skipped, and
        // the second-hottest slice replica 30.0 is moved from pod0 to pod2.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 30.0) withTotal 135.0,
          "pod1" --> Seq(35.0, 30.0) withTotal 100.0,
          "pod2" --> Seq(--.-, --.-) withTotal 65.00
        ),
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, --.-) withTotal 105.0,
          "pod1" --> Seq(35.0, 30.0) withTotal 100.0,
          "pod2" --> Seq(--.-, 30.0) withTotal 95.0
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)
      ),
      MigrationTestCase(
        description = "Migration stops at the expected point.",
        // Verify: The migration phase stops right after all the resources are within the imbalance
        // tolerance. By moving a slice replica with 30.0 load and one with 5.0 load from pod0 to
        // pod2, it can achieve perfect load balance [100.0, 100.0, 100.0]. But after moving the
        // 30.0 slice replica, all the resources are already within the imbalance tolerance, so the
        // migration won't continue.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(30.0, 30.0, 5.0) withTotal 135.0,
          "pod1" --> Seq(30.0, 30.0, ---) withTotal 100.0,
          "pod2" --> Seq(--.-, --.-, ---) withTotal 65.00
        ),
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(--.-, 30.0, 5.0) withTotal 105.0,
          "pod1" --> Seq(30.0, 30.0, ---) withTotal 100.0,
          "pod2" --> Seq(30.0, --.-, ---) withTotal 95.0
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)
      ),
      MigrationTestCase(
        description = "Not making target hotter than source",
        // Verify: The migration phase won't make any target hotter than its source. By moving one
        // slice replica with load 35.0 from pod0 to pod2, it can achieve a better balance
        // [95.0, 100.0, 105.0]. But this will make the target (pod2) hotter than the source (pod0),
        // so it won't happen.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 35.0) withTotal 130.0,
          "pod1" --> Seq(35.0, 35.0) withTotal 100.0,
          "pod2" --> Seq(--.-, --.-) withTotal 70.0
        ),
        // Note that some small slices to fill up the total load have been moved to make a better
        // load balance.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 35.0) withTotal 111.0,
          "pod1" --> Seq(35.0, 35.0) withTotal 100.0,
          "pod2" --> Seq(--.-, --.-) withTotal 89.0
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)
      ),
      MigrationTestCase(
        description = "Different replicas may have different churn penalties",
        // Verify: Slice replicas for the same resource assigned to different resources might have
        // different churn penalties. Note the 30.0 slice replica on pod1 is not continuously
        // assigned at all, yielding a churn penalty of 25%; the 30.0 slice replica on pod0 is
        // continuously assigned for 2 minutes, yielding no churn penalty. So the total effective
        // load on pod1 is larger than that on pod0, and the 30.0 slice replica is moved from pod1
        // to pod2 (rather than from pod0 to pod2).
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0 @@ 2.minutes, 30.0 @@ 2.minutes) withTotal 131.0,
          "pod1" --> Seq(35.0 @@ 2.minutes, 30.0 @@ 0.minutes) withTotal 129.0,
          "pod2" --> Seq(--.--.--.--.--.--, --.--.--.--.--.--) withTotal 60.00
        ),
        // Note that some extra small slices to fill up the total load have been moved to make a
        // better load balance.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 30.0) withTotal 114.0,
          "pod1" --> Seq(35.0, --.-) withTotal 108.0,
          "pod2" --> Seq(--.-, 30.0) withTotal 98.00
        ),
        churnConfig = ChurnConfig.DEFAULT,
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2),
        assignmentAge = Duration.Zero
      ),
      MigrationTestCase(
        description = "Maximum churn penalty is applied to migration target after movement",
        // Verify that after moving a slice replica to a target, maximum churn penalty is applied
        // on the target. Verifying this by the following predecessor assignment where moving
        // a slice replica with 35.0 load from pod0 to pod2 can lead to perfect load balancing
        // [100, 100, 100]. But this doesn't happen because after the movement,
        // sourceEffectiveLoad = 135 - 35 = 100 < 65 + 35 * 1.25 = 108.75 = targetEffectiveLoad,
        // thus making the target hotter than the source.
        // While after moving the 28.0 slice from pod0 to pod1,
        // sourceEffectiveLoad = 135 - 28 = 107 > 65 + 28 * 1.25 = 100 = targetEffectiveLoad,
        // so this movement can happen. This proves that maximum churn penalty is applied after a
        // slice replica is moved to the target.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0 @@ 2.minutes, 35.0 @@ 2.minutes, 28.0 @@ 2.minutes) withTotal 135.0,
          "pod1" --> Seq(35.0 @@ 2.minutes, 35.0 @@ 2.minutes, 28.0 @@ 2.minutes) withTotal 100.00,
          "pod2" --> Seq(--.--.--.--.--.--, --.--.--.--.--.--, --.--.--.--.--.--) withTotal 65.00
        ),
        // Note that some small slices to fill up the total load have been moved to make a better
        // load balance.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0 @@ 2.minutes, 35.0 @@ 2.minutes, --.--.--.--.--.--) withTotal 104.0,
          "pod1" --> Seq(35.0 @@ 2.minutes, 35.0 @@ 2.minutes, 28.0 @@ 2.minutes) withTotal 106.0,
          "pod2" --> Seq(--.--.--.--.--.--, --.--.--.--.--.--, 28.0 @@ 0.minutes) withTotal 90.00
        ),
        churnConfig = ChurnConfig.DEFAULT,
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2),
        assignmentAge = Duration.Zero
      ),
      MigrationTestCase(
        description = "Churn penalties for slice replicas are considered in migration sources",
        // Verify that effective load with churn penalties are considered on the slice replicas on
        // migration sources. Verify this by running algo with the following predecessor assignment.
        // If the algo only considered raw load at the source when migrating (but effective load
        // at the target), moving the slice with 30.0 load from pod0 to pod1 would result in
        // sourceLoad = 125 - 30 = 95 < 65 + 30 * 1.25 = 102.5 = targetEffectiveLoad,
        // and thus not be considered a good move (because it makes the target hotter
        // than the source). But since it considers effective load on both sides, the result
        // of moving this slice to the target means the effective load is
        // sourceEffectiveLoad = 141.25 - 30 * 1.25 = 103.75 > 102.5 = targetEffectiveLoad,
        // which is a good move that the algo should take.
        predecessor = MigrationTestAssignment.create(
          // Effective:  43.75              37.5                         141.25
          "pod0" --> Seq(35.0 @@ 0.minutes, 30.0 @@ 0.minutes) withTotal 125.0,
          "pod1" --> Seq(35.0 @@ 0.minutes, 30.0 @@ 0.minutes) withTotal 110.00,
          "pod2" --> Seq(--.--.--.--.--.--, --.--.--.--.--.--) withTotal 65.00
        ),
        // Note that some small slices to fill up the total load have been moved to make a better
        // load balance.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0 @@ 0.minutes, --.--.--.--.--.--) withTotal 98.00,
          "pod1" --> Seq(35.0 @@ 0.minutes, 30.0 @@ 0.minutes) withTotal 101.0,
          "pod2" --> Seq(--.--.--.--.--.--, 30.0 @@ 0.minutes) withTotal 101.0
        ),
        churnConfig = ChurnConfig.DEFAULT,
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2),
        assignmentAge = Duration.Zero
      ),
      MigrationTestCase(
        description = "Not migrate slice replicas to resources that already have them",
        // Verify: The Algorithm will not migrate a slice replica to a resource that already owns
        // a replica of the same slice. If the 30.0 slice replica is moved from pod0 to pod2, it
        // can achieve perfect load balance [100.0, 100.0, 100.0]. But pod2 already owns the same
        // slice, so this will not happen.
        predecessor = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 30.0) withTotal 130.0,
          "pod1" --> Seq(--.-, --.-) withTotal 100.0,
          "pod2" --> Seq(35.0, 30.0) withTotal 70.00
        ),
        // Note that some small slices to fill up the total load have been moved to make a better
        // load balance.
        expectedOutput = MigrationTestAssignment.create(
          "pod0" --> Seq(35.0, 30.0) withTotal 111.0,
          "pod1" --> Seq(--.-, --.-) withTotal 100.0,
          "pod2" --> Seq(35.0, 30.0) withTotal 89.00
        ),
        keyReplicationConfig = KeyReplicationConfig(minReplicas = 1, maxReplicas = 2)
      )
    )
    for (testCase: MigrationTestCase <- testCases) {
      testCase.run()
    }
  }

  test("Migration moves size off a resource above the maximum desired size") {
    // Test plan: Verify that once size limits are enabled, the migration phase cools a resource
    // whose effective heat is dominated by size, using post-migration heats computed from load and
    // size totals. Do this by assigning many small, size-heavy Slices to one resource and
    // load-heavy Slices to another, running the migration phase with and without size limits, and
    // checking that the size borne by the first resource drops to within one Slice of the maximum
    // desired size.
    val resources: Resources = createResources("pod-0", "pod-1")
    val generation: Generation = createLooseGeneration(42)
    val sizeHeavySlices: Vector[Slice] = (0 until 10).map { i: Int =>
      if (i == 0) "" -- 10L else (i * 10L) -- ((i + 1) * 10L)
    }.toVector
    val loadHeavySlices: Vector[Slice] = (10 until 20).map { i: Int =>
      if (i < 19) (i * 10L) -- ((i + 1) * 10L) else (i * 10L) -- ∞
    }.toVector
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      sizeHeavySlices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-0")
      } ++ loadHeavySlices.map { slice: Slice =>
        slice @@ generation -> Seq("pod-1")
      }
    )
    // Load is balanced: 10 * 5 = 50 on each resource.
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad((sizeHeavySlices ++ loadHeavySlices).map { slice: Slice =>
        LoadMap.Entry(slice, 5.0)
      }: _*)
      .build()
    // pod-0 bears size 150, above the maximum desired size of 100.
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(sizeHeavySlices.map { slice: Slice =>
        SizeMap.Entry(slice, 15.0)
      }: _*)
      .build()
    val maxDesiredSize: Double = 100
    val config: Algorithm.Config = createAlgorithmConfig(
      createConfigForLoadBalancing(ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, maxLoadHint = 100),
      resources,
      loadMap
    )

    // Returns the size borne by pod-0 after migration, optionally with size limits enabled.
    def sizeOnPod0AfterMigration(enableSizeLimit: Boolean): Double = {
      val assignment: MutableAssignment =
        createMutableAssignment(predecessor, resources, loadMap, Some(sizeMap))
      assignment.lockReplicaCounts()
      if (enableSizeLimit) {
        assignment.enableSizeLimit(config.desiredLoadRange.maxDesiredLoad, maxDesiredSize)
      }
      MigrationPhase.migrate(config, assignment)
      assignment.forTest.checkInvariants()
      // Resources are excluded as the migration phase completes, so compute the size from the
      // resulting Slice assignments.
      assignment.toSliceAssignments.entries.collect {
        case sliceWithResources: SliceWithResources
            if sliceWithResources.resources.contains(toSquid("pod-0")) =>
          sizeMap.getSize(sliceWithResources.slice)
      }.sum
    }

    // Load is already balanced, so without size limits nothing moves.
    assert(sizeOnPod0AfterMigration(enableSizeLimit = false) == 150)
    // With size limits, size moves to pod-1 until doing so would make pod-1 (whose heat is its
    // growing load) hotter than pod-0, which leaves pod-0 within one Slice of the maximum desired
    // size.
    val sizeWithLimit: Double = sizeOnPod0AfterMigration(enableSizeLimit = true)
    assert(sizeWithLimit < 150)
    assert(sizeWithLimit <= maxDesiredSize + 15, s"$sizeWithLimit")
  }

  test("Migration heats a resource whose heat but not load is above the minimum desired load") {
    // Test plan: Verify that the migration phase heats a resource until its load, not just its
    // heat, reaches the minimum desired load, since there is no minimum desired size. Do this by
    // giving pod-0 enough size that its heat is within the desired load range while its load is
    // below the minimum, giving the Slices on pod-1 and pod-2 no size, and checking that pod-0's
    // load reaches the minimum after migration.
    val result: SizeHeavyLowLoadResult =
      migrateSizeHeavyLowLoadResource(pod0SliceSize = 10, otherSliceSize = 0)
    val pod0HeatBefore: Double = result.heatBeforeByResource("pod-0")
    assert(pod0HeatBefore >= result.minDesiredLoad && pod0HeatBefore <= result.maxDesiredLoad)

    assert(result.loadAfterByResource("pod-0") >= result.minDesiredLoad)
  }

  test("Migration leaves a resource below the minimum desired load rather than overheating it") {
    // Test plan: Verify that when heating a size-heavy resource with load would push its heat
    // above the maximum desired load, the migration phase leaves the resource below the minimum
    // desired load instead. Do this by giving pod-0 size just under the maximum and load below the
    // minimum, giving every Slice on pod-1 and pod-2 enough size that moving any of them to pod-0
    // would overheat it, and checking that after migration pod-0's load is still below the
    // minimum and no resource's heat is above the maximum.
    val otherSliceSize: Double = 10
    val result: SizeHeavyLowLoadResult =
      migrateSizeHeavyLowLoadResource(pod0SliceSize = 12, otherSliceSize)

    // Verify the setup: pod-0's heat (from its normalized size, 96 / 2 = 48) is within the
    // desired load range, but moving any Slice from pod-1 or pod-2 would raise it to
    // (96 + 10) / 2 = 53, above the maximum.
    val pod0HeatBefore: Double = result.heatBeforeByResource("pod-0")
    assert(pod0HeatBefore <= result.maxDesiredLoad)
    assert((result.sizeAfterByResource("pod-0") + otherSliceSize) / 2 > result.maxDesiredLoad)

    assert(result.loadAfterByResource("pod-0") < result.minDesiredLoad)
    for (heat: Double <- result.heatAfterByResource.values) {
      assert(heat <= result.maxDesiredLoad)
    }
  }
}

object MigrationPhaseSuite {

  /**
   * Outcome of [[MigrationPhaseSuite.migrateSizeHeavyLowLoadResource]], with per-resource values
   * keyed by resource name.
   *
   * @param minDesiredLoad the min desired load for existing resources.
   * @param maxDesiredLoad the max desired load.
   * @param heatBeforeByResource each resource's heat before migration.
   * @param heatAfterByResource each resource's heat after migration.
   * @param loadAfterByResource each resource's total load after migration.
   * @param sizeAfterByResource each resource's total size after migration.
   */
  case class SizeHeavyLowLoadResult(
      minDesiredLoad: Double,
      maxDesiredLoad: Double,
      heatBeforeByResource: Map[String, Double],
      heatAfterByResource: Map[String, Double],
      loadAfterByResource: Map[String, Double],
      sizeAfterByResource: Map[String, Double])
}
