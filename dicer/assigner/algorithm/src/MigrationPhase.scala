package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable
import scala.concurrent.duration._

import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.caching.util.PrefixLogger
import com.databricks.dicer.assigner.algorithm.Algorithm.Config
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.friend.Squid

/**
 * PRECONDITION: All slice replicas must already be allocated to some resource.
 *
 * Runs the migration phase of the algorithm, which reassigns Slice replicas to different
 * resources to improve load balancing. In this phase, we repeatedly identify the hottest resource
 * and coldest resource and check whether the assignment can be improved by moving a Slice replica
 * from the hottest resource to the coldest resource. This process continues until the hottest and
 * coldest resources are within [[Config.minDesiredLoadExistingResource]] and
 * [[Config.maxDesiredLoad]] for existing resources, or [[Config.minDesiredLoadNewResource]] and
 * [[Config.maxDesiredLoad]] for new resources, or until no further improvements can be made.
 *
 * Resources are compared by effective heat and Slices by raw heat per replica (see
 * [[MutableAssignment]]). Heat is in load units, so it is compared directly against
 * [[Config.maxDesiredLoad]]. The min desired loads are compared against effective load, as there is
 * no min desired size.
 *
 * Throughout this phase, we consider migrating a particular Slice replica only once, both to
 * bound the cost of the search and because such repeated considerations are likely unproductive
 * (see remarks on [[initializeMigrationCandidates()]]).
 *
 * At the hot end, we "exclude" a particular resource from further consideration if there's no
 * Slice replica we can migrate that improves the assignment. For example, if the hottest resource
 * is assigned a single Slice replica, there's no possible benefit in moving that Slice to another
 * resource, as that resource would become at least as hot and there would be a churn cost.
 *
 * Once all resources are sufficiently cold (they have less than [[Config.maxDesiredLoad]]) or
 * have been excluded from consideration, we start to "exclude" resources from the cold end, once
 * they have been sufficiently heated up (they have effective load, not heat, of more than
 * [[Config.minDesiredLoadExistingResource]] or [[Config.minDesiredLoadNewResource]]).
 *
 * The migration phase continues until all resources have been excluded for one of the reasons
 * described above, or until a single resource remains and no migration is possible.
 */
private[assigner] object MigrationPhase {

  /**
   * Maximum amount of time that we let the load balancing portion of the algorithm take. If this is
   * exceeded we abort and use whatever assignment we have calculated so far.
   */
  val LOAD_BALANCE_TIMEOUT: FiniteDuration = 5.seconds

  /**
   * Improves the load balance of `assignment` in place by moving Slice replicas from hot resources
   * to cold resources, as described in [[MigrationPhase]]. Stops early, keeping the moves made so
   * far, if the phase runs longer than [[LOAD_BALANCE_TIMEOUT]].
   *
   * PRECONDITION: All slice replicas must already be allocated to some resource.
   *
   * @param config Configuration for the algorithm.
   * @param assignment Mutable assignment that will be updated by the migration phase.
   */
  def migrate(config: Config, assignment: MutableAssignment): Unit = {
    val migrator = new Migrator(config, assignment)
    migrator.migrate()
  }

  /**
   * Runs the migration phase described in [[MigrationPhase]] over `assignment`. Each instance is
   * single-use: call [[migrate]] at most once.
   *
   * @param config Configuration for the algorithm.
   * @param assignment Mutable assignment that the migration phase updates.
   */
  private class Migrator(config: Config, assignment: MutableAssignment) {

    private val logger = PrefixLogger.create(this.getClass, config.target.getLoggerPrefix)

    /**
     * The time at which the migration phase started. Used to short-circuit after
     * [[LOAD_BALANCE_TIMEOUT]].
     */
    private val startTimeNanos: Long = System.nanoTime()

    /**
     * Keeps track of migration candidates for each resource (see
     * [[initializeMigrationCandidates]]). A priority queue of candidate Slice replicas (for
     * migration) is lazily initialized for each resource when it is first considered in the
     * migration phase. Slice replicas are ordered by their Slice's raw heat per replica, and are
     * dequeued in order of decreasing heat.
     */
    private val migrationCandidatesByResource
        : mutable.Map[Squid, mutable.PriorityQueue[assignment.MutableSliceAssignment]] =
      mutable.Map.empty

    /** Runs the migration phase. */
    def migrate(): Unit = {
      // Verify precondition: all slice replicas must be allocated to some resource.
      for (sliceState: assignment.MutableSliceAssignment <- assignment.sliceAssignmentsIterator) {
        iassert(
          sliceState.currentNumUnallocatedReplicas == 0,
          s"Slice ${sliceState.slice} has ${sliceState.currentNumUnallocatedReplicas} " +
          s"unallocated replicas. All slice replicas must be allocated before the migration phase."
        )
      }

      // Implementation notes:
      //  - Each iteration of the loop considers the hottest remaining slice replica on the
      //    hottest remaining resource for migration. This greedy move exploration strategy helps
      //    us to minimize the number of moves we need to consider to achieve the load balancing
      //    objective, as the hottest/coldest resources benefit the most from migration, and
      //    moving the hottest slices first will generally minimize the total number of moves we
      //    need to consider.
      //  - After each iteration of the loop the search space is always reduced by eliminating
      //    either a source resource or a candidate slice replica from further consideration. Each
      //    iteration of the loop may additionally eliminate target resources from further
      //    consideration (see `migrateCandidateSliceIfNeeded` method comments). This guarantees
      //    that the algorithm will terminate.
      //    - Due to the above, and the fact that `migrateCandidateSliceIfNeeded` has a runtime of
      //      O(resources), the migration phase has a worst-case runtime of O(resources * slice
      //      replicas). To improve on that, optimizations are made to either short-circuit
      //      searching for migration targets for slices or eliminate targets from any further
      //      consideration if they are known to not be needed anymore.
      //  - In general, we only migrate a Slice if it doesn't make the target hotter than the source
      //    (post-migration). In one edge case, we apply a looser "last resort rule": if the source
      //    is overheated (has more than [[Config.maxDesiredLoad]]), has only one remaining Slice
      //    candidate, and migrating the Slice would make the target cooler post-migration than the
      //    source was _before_ migration, we migrate the Slice.
      //  - A slice replica is only ever considered once for migration. To ensure this is the case
      //    migration candidates for each resource are initialized lazily and only once in a
      //    priority queue, where we dequeue the hottest slice replica for migration consideration
      //    in each iteration of the loop.
      //  - `eligibleResourcesRemain` may be false after all resources have been excluded from
      //     further consideration (e.g., because they have only one remaining Slice and cannot be
      //     cooled).
      //  - `MutableAssignment` determines which resources are hottest and coldest based on
      //    effective heat, which is transiently higher after reassignments due to churn
      //    penalties.
      //  - Churn penalties are accounted for in this phase to slow down the rate at which keys
      //    are migrated, and to ensure that resources are not overwhelmed by warmup costs for
      //    newly assigned keys.
      while (true) {
        if (!assignment.eligibleResourcesRemain) {
          // Terminate the migration phase as we ran out of all eligible resources.
          return
        }
        if (Duration.fromNanos(System.nanoTime() - startTimeNanos) >= LOAD_BALANCE_TIMEOUT) {
          // There's still work to do, but we've exceeded the time budget for the migration phase.
          // Terminate the migration phase and log an error.
          // $COVERAGE-OFF$: Unreachable because we never expect algorithm to timeout in unit test.
          logger.error(s"Exceeded load balance timeout $LOAD_BALANCE_TIMEOUT")
          return
          // $COVERAGE-ON$
        }

        val source: assignment.ResourceState = assignment.hottestResourceState
        val migrationCandidates: mutable.PriorityQueue[assignment.MutableSliceAssignment] =
          this.migrationCandidatesByResource.getOrElseUpdate(
            source.resource,
            initializeMigrationCandidates(source)
          )

        if (migrationCandidates.isEmpty) {
          // The current hottest resource has no remaining migration candidates so it's no longer a
          // possible "source" for migration. Per our migration rule, it's also not a viable
          // "target" for migration, because it's already as hot as any potential source. So we
          // exclude it from further consideration in the migration phase.
          source.exclude()
        } else {
          val candidateSlice: assignment.MutableSliceAssignment = migrationCandidates.dequeue()
          migrateCandidateSliceIfNeeded(
            source,
            candidateSlice,
            isLastSlice = migrationCandidates.isEmpty
          )
        }
      }
    }

    /**
     * REQUIRES: `candidateSlice` is assigned to `hottestSource`
     *
     * Decides if `candidateSlice` should be migrated to improve the load balancing objective, and
     * if so, migrates it to a suitable target.
     *
     * The runtime of this method is O(resources) where resources is the number of remaining
     * eligible resources (see [[MutableAssignment.eligibleResourcesRemain]]).
     *
     * May exclude targets from further consideration if they no longer need to be heated and also
     * will never be needed to provide load to heat up any other resource.
     *
     *   IMPORTANT: Due to the above, this method may invalidate resource iterators from
     *   [[MutableAssignment]]. Callers must not maintain iterators across invocations of this
     *   method.
     *
     * When this method returns, `candidateSlice` no longer needs to be considered for migration,
     * whether it was migrated or not.
     */
    private def migrateCandidateSliceIfNeeded(
        hottestSource: assignment.ResourceState,
        candidateSlice: assignment.MutableSliceAssignment,
        isLastSlice: Boolean): Unit = {
      var resourceIteratorFromColdest: Iterator[assignment.ResourceState] =
        assignment.resourceStatesIteratorFromColdest()
      while (resourceIteratorFromColdest.hasNext) {
        val candidateTarget: assignment.ResourceState = resourceIteratorFromColdest.next()
        if (candidateTarget == hottestSource) {
          // We've exhausted all options, the candidate slice cannot be moved from the source.
          // Give up on migrating this candidate slice.
          return
        } else if (hottestSource.getEffectiveHeat <= config.desiredLoadRange.maxDesiredLoad &&
          candidateTarget.getEffectiveLoad >= targetMinDesiredLoad(candidateTarget)) {
          // The source doesn't require cooling and the candidate target resource doesn't require
          // heating. Heat is in load units, and staying at or below the max desired load bounds
          // both load and size. The min applies to load alone: there is no min desired size, so a
          // target that is warm only because of its size still needs load.
          //
          // As an optimization, if the candidate target is the coldest resource, we can exclude it
          // from further consideration; it will never need to be the recipient of load (it is hot
          // enough and the hottest resource is cold enough), nor need to provide load (it's the
          // coldest candidate and will remain the coldest, so by the migration rule, it cannot
          // provide load to another).
          if (candidateTarget == assignment.coldestResourceState) {
            candidateTarget.exclude()
            // Excluding resources invalidates our iterator, reset it.
            resourceIteratorFromColdest = assignment.resourceStatesIteratorFromColdest()
          } else {
            // The candidate target isn't the coldest resource, so it may be useful to serve as a
            // source and supply load to a colder resource later on. Do not exclude it. We should
            // continue our exploration of candidate targets to move the candidate slice to.
          }
        } else if (!satisfiesMigrationRule(
            hottestSource,
            candidateTarget,
            candidateSlice,
            isLastSlice
          )) {
          // If moving this slice would make the current candidate target hotter than the source,
          // since any more targets that we could consider later are all hotter than this one, then
          // it follows that all candidate targets beyond this point would also not be suitable for
          // this slice. We can abandon this slice as a migration candidate.
          return
        } else if (candidateTarget.isAssigned(candidateSlice)) {
          // This target is already assigned this slice, so we should continue searching for a
          // candidate target for this slice.
        } else {
          // If none of the above are true (i.e. this target isn't the source, either the source
          // needs cooling and/or the target needs heating, the candidate slice satisfies the
          // migration rule, and the target isn't already assigned the slice), then we can migrate
          // this candidate slice.
          //
          // Before migrating the candidate to the target, we initialize migration candidates
          // for that target. Otherwise, the candidate might be considered as a candidate for
          // migration _again_ if the target is the hottest resource in a later iteration. See
          // remarks on `initializeMigrationCandidates` for more details on the decision to
          // explore each Slice replica only once in the migration phase.
          this.migrationCandidatesByResource.getOrElseUpdate(
            candidateTarget.resource,
            initializeMigrationCandidates(candidateTarget)
          )
          candidateSlice.deallocateResource(hottestSource)
          candidateSlice.allocateResource(candidateTarget)
          return
        }
      }
    }

    /** Returns the min desired load for the given resource. */
    private def targetMinDesiredLoad(target: assignment.ResourceState): Double = {
      if (target.isNew) {
        config.desiredLoadRange.minDesiredLoadNewResource
      } else {
        config.desiredLoadRange.minDesiredLoadExistingResource
      }
    }

    /**
     * REQUIRES: `slice` is currently assigned to `source`.
     *
     * Returns true if moving `slice` from `source` to `target` would satisfy either of the
     * following rules:
     *
     *  - after migration, `source` remains at least as hot as `target` in terms of effective heat,
     *    OR;
     *  - the last resort rule is satisfied: `source` is overheated (above `Config.maxDesiredLoad`),
     *    no other candidate slices remain (`isLastSlice`), and load balancing is improved by the
     *    migration (`target` after migration is cooler than `source` before migration. This is the
     *    "last resort" rule because after `slice`, there will be no other opportunities to address
     *    the overload for `source`.
     *
     * The last resort rule avoids some edge cases in which the algorithm is "stuck" because
     * migrating either of two hot slice replicas assigned to one resource would make any potential
     * target of the migration the new hottest resource. Take the following example, where pod-0 is
     * our source, pod-1 is our target, and assuming a max desired load of 90 units:
     * <pre>
     *   slice  | load | assignee
     *   ------ | ---- | -------
     *   [a..b) | 50   | pod-0
     *   [b..c) | 10   | pod-1
     *   [c..d) | 45   | pod-0 // This is the slice we want to migrate to pod-1.
     * </pre>
     *
     * Using the first rule, we would not migrate [c..d) to pod-1, because after migration, pod-1
     * would have 55 units of load, while pod-0 would have only 50 units of load. But using the last
     * resort rule, the migration is permitted because 55 units of load of load is still less than
     * the 95 units borne by pod-0 before migration!
     *
     * The last resort rule doesn't always find the best move, as in the following example:
     *
     * </pre>
     *   slice  | load | assignee
     *   ------ | ---- | --------
     *   [a..b) | 50   | pod-0
     *   [b..c) | 10   | pod-1
     *   [c..d) | 45   | pod-0
     *   [d..e) | 20   | pod-1
     *   [e..f) | 20   | pod-1
     * <pre>
     *
     * The only way to cool both pod-0 and pod-1 below 90 units of load is to swap slices (e.g.,
     * [c..d) from pod-0 to pod-1 and [d..e) from pod-1 to pod-0). Note that if [b..c) had load 9
     * instead of 10, a swap _would_ occur, because the last resort rule would be satisfied for
     * [c..d) and in a subsequent migration round, pod-1 could swap [d..e) to pod-0 for example.
     *
     * We now explore applications of the simple migration rule to various inputs. By definition,
     * the estimate of the load borne by `source` before migration is `candidate.effectiveLoad`, and
     * the estimate of the load that would be borne by `target` after migration is
     * `candidate.reassignmentLoad`. See the specs for these alternative measurements for more
     * information.
     *
     * Examples:
     *
     * <pre>
     * source.load | target.load | candidate.     | candidate.       | shouldMigrate
     *             |             | effectiveLoad  | reassignmentLoad |
     * ----------- | ----------- | -------------- | ---------------- | ----------------------------
     * 100         | 50          | 20             |                  | true (100-20 > 50+20)
     * 100         | 50          | 25             |                  | true (100-25 == 50+25)
     * 100         | 50          | 30             |                  | false (100-30 < 50+30)
     * </pre>
     */
    private def satisfiesMigrationRule(
        source: assignment.ResourceState,
        target: assignment.ResourceState,
        slice: assignment.MutableSliceAssignment,
        isLastSlice: Boolean): Boolean = {
      // Heat is not additive (it is the max of load and normalized size), so the post-migration
      // effective heats are computed from the post-migration load and size totals.
      val sourceHeatBefore: Double = source.getEffectiveHeat
      val sourceHeatAfter: Double = source.effectiveHeatAfterRemoving(slice)
      val targetHeatAfter: Double = target.effectiveHeatAfterAdding(slice)

      // Check if the simple migration rule is satisfied.
      if (sourceHeatAfter >= targetHeatAfter) {
        return true
      }
      // Check if the "last resort" migration rule is satisfied (the source needs cooling, there are
      // no other Slices it can migrate, and LB is improved by the migration).
      (isLastSlice
      && sourceHeatBefore > config.desiredLoadRange.maxDesiredLoad
      && sourceHeatBefore > targetHeatAfter)
    }

    /**
     * Initializes and returns a priority queue containing Slices that have a replica assigned to
     * `resourceState`, ordered by Slice replica load (Slices will be dequeued in decreasing load
     * order), that should be considered for migration to colder resources. Must only be called once
     * per resource (result should be stored in [[migrationCandidatesByResource]]) so that Slices
     * are not visited repeatedly.
     *
     * Although a particular resource may be visited multiple times during the migration phase, each
     * Slice will only be considered for migration once when it is dequeued from this priority
     * queue. This minimizes search time, and is a reasonable heuristic: as the migration phase
     * progresses, the coldest resource heats up, so a Slice that was not a viable migration
     * candidate early in that phase is unlikely to become viable later. There are edge cases where
     * a candidate is bad for one resource but good for another, but only when we're allowed to
     * repeatedly move Slices during the migration phase (e.g., moving a Slice from pod-1 to pod-0
     * then back to pod-1, such that the second migration has a lower churn penalty), but we
     * intentionally do not explore those edge cases.
     *
     * In general, we consider the hottest Slice candidates (hottest by raw heat per replica) first
     * in the migration phase, because they are easiest to migrate early on (before heating up cold
     * resources), and the algorithm can more quickly converge on a well-balanced assignment.
     * Importantly, we skip the hottest Slice on each resource, an old trick to minimize the risk of
     * hot potato Slice replicas that are repeatedly bounced between resources.
     *
     * Slices with zero raw heat per replica (no load and no size) are ignored in this phase, as
     * there is no benefit to migrating them, and possible harm if they end up concentrated on a
     * single "coldest" resource.
     */
    private def initializeMigrationCandidates(resourceState: assignment.ResourceState)
        : mutable.PriorityQueue[assignment.MutableSliceAssignment] = {
      // Initialize a priority queue of migration candidates for this resource, where slices by
      // greatest raw heat per replica are dequeued first. Ties are broken by slice ordering.
      val migrationCandidates =
        mutable.PriorityQueue.empty[assignment.MutableSliceAssignment](Ordering.by {
          sliceAssignment: assignment.MutableSliceAssignment =>
            (sliceAssignment.rawHeatPerReplica, sliceAssignment.slice)
        })
      for (sliceAssignment: assignment.MutableSliceAssignment <- resourceState.getAssignedSlices) {
        // Don't migrate Slices with zero heat (no load and no size).
        if (sliceAssignment.rawHeatPerReplica != 0.0) {
          migrationCandidates.enqueue(sliceAssignment)
        }
      }
      if (migrationCandidates.nonEmpty) {
        // Skip the hottest Slice to minimize hot-potato churn (see function comments above).
        migrationCandidates.dequeue()
      }
      migrationCandidates
    }
  }
}
