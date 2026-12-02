package com.databricks.dicer.assigner.algorithm

import com.databricks.dicer.assigner.algorithm.Algorithm.{Config, PhaseObserver}

/**
 * Orchestrates the execution of the algorithm phases.
 *
 * <h2>Concepts and Precedents</h2>
 *
 * Dicer performs load-driven splits and merges, a partitioning strategy pioneered by Bigtable
 * (OSDI 2006 https://doi.org/10.1145/1365815.1365816) to automatically respond to data hot spots.
 * Dicer's "Slices" are analogous to Bigtable's "Tablets". We reject alternative strategies like
 * manual repartitioning (which involves massive toil and is prone to human error), or strategies
 * assuming uniform data distributions like consistent hashing.
 *
 * As with Slicer (OSDI 2016 https://www.usenix.org/system/files/conference/osdi16/osdi16-adya.pdf),
 * Dicer supports load-driven asymmetric key redundancy, in which hot Slices can have more replicas
 * than cold Slices. Splitting, merging, replicating, and de-replicating Slices are centrally
 * coordinated by the Assigner in both Dicer and Slicer. In contrast, Bigtable's tablet servers are
 * responsible for splits; only merges are centrally coordinated. (And in typical storage systems,
 * replication tends to be statically configured, rather than dynamically adjusted based on load.)
 *
 * To avoid thrashing, where a Slice near split/merge or replicate/de-replicate boundaries is
 * repeatedly split/merged or replicated/de-replicated, Dicer uses different thresholds and triggers
 * for the opposing operations. B-trees provide an early example of this approach (see Ubiquitous
 * B-Tree, ACM Computing Surveys 1979 https://doi.org/10.1145/356770.356776 which proposes splitting
 * at >2d, and concatenating or rebalancing to maintain >=d elements per node). Similarly, Dynamic
 * Tables (see Introduction to Algorithms, 3rd Edition by CLRS
 * https://mitpress.mit.edu/books/introduction-algorithms-third-edition), double capacity when at
 * limit, and halve capacity when at 1/4 limit, maintaining a load factor between 1/4 and 1.
 */
private[assigner] object AlgorithmExecutor {

  /**
   * Executes the algorithm phases to generate a balanced slice assignment (for references to Slicer
   * algorithm, see https://www.usenix.org/system/files/conference/osdi16/osdi16-adya.pdf):
   *
   * 1. Deallocation phase: Deallocate slice replicas assigned to unhealthy resources. This is like
   *    step 1 of the Slicer sharding algorithm, but may leave some Slice replicas unassigned.
   * 2. ConstraintPhase: Clamp replica counts to configured min/max. This is like step 2 of the
   *    Slicer algorithm, but may leave some Slice replicas unassigned.
   * 3. Split hot load: Split hot slices to reduce per-replica load below split threshold. This is
   *    like step 5 (a) of the Slicer algorithm.
   * 4. ReplicatePhase: Add replicas to hot slices that can't be split further. This handles one
   *    of the variations described in step 4 of the Slicer algorithm.
   * 5. DereplicatePhase: Remove replicas to improve affinity and (when size limits are configured)
   *    to reduce the total target size. This handles one of the variations described in step 4
   *    of the Slicer algorithm.
   * 6. Size limit: Commit to a maximum desired size per resource now that the number of replicas
   *    of each key is final. From here on, heat is the max of load and normalized size (see
   *    [[MutableAssignment]] for terminology); until here, heat is load.
   * 7. Split hot size: Split slices whose size is large relative to the maximum desired size.
   * 8. MergePhase: Merge the coldest adjacent slices (by raw heat per replica) that have the
   *    minimum number of replicas, to stay below max total replicas. This is like step 3 (a) of the
   *    Slicer algorithm (other conditions are not implemented).
   * 9. Split for min replicas: Zero-churn splits to ensure minimum total replicas.
   * 10. Allocation phase: Allocate all unassigned slice replicas to resources, assigning the
   *     hottest replicas (by raw heat per replica) to the coldest resources (by effective heat)
   *     first. This is partly done in steps 1, 2 and 4 of the Slicer algorithm.
   * 11. Migration phase: Migrate slice replicas between resources to balance effective heat,
   *     respecting churn penalties. This handles one of the move variations described in step 4 of
   *     the Slicer algorithm.
   *
   * @param config Configuration for the algorithm.
   * @param resources Resources available for the algorithm.
   * @param assignment Mutable assignment that will be updated by each phase.
   * @param observer Told about `assignment` before the first phase and after each phase, by name.
   */
  def run(
      config: Config,
      resources: Resources,
      assignment: MutableAssignment,
      observer: PhaseObserver): Unit = {
    observer.onPhaseComplete(PhaseObserver.START_PHASE_NAME, assignment)
    DeallocationPhase.deallocateUnhealthyResources(assignment)
    observer.onPhaseComplete("Deallocate", assignment)

    // Clamp replica counts to configured range. This happens now so that:
    // - Later steps can assume replicas are in range and won't be clamped again
    // - Split/merge decisions are made with correct per-replica loads
    ConstraintPhase.clampReplicas(config, assignment)
    observer.onPhaseComplete("ClampReplicas", assignment)
    Splitter.splitHotLoadSlices(config, assignment)
    observer.onPhaseComplete("SplitHotLoad", assignment)
    ReplicatePhase.replicate(config, assignment)
    observer.onPhaseComplete("Replicate", assignment)
    DereplicatePhase.deReplicate(config, assignment)
    observer.onPhaseComplete("Dereplicate", assignment)

    // The number of replicas of each key must not change from here on (splits preserve replica
    // counts and merges only combine Slices that both have the minimum count), so that the total
    // target size that the size limit is based on remains accurate. Locking enforces this, and
    // makes heat available to the remaining phases.
    assignment.lockReplicaCounts()
    Algorithm.applyDesiredSizeLimit(config, assignment)
    // Reported as its own phase because it changes heat without changing any Slice. Observers then
    // see the change in heat here, not mixed into the next phase's splits.
    observer.onPhaseComplete("ApplySizeLimit", assignment)
    Splitter.splitHotSizeSlices(assignment)
    observer.onPhaseComplete("SplitHotSize", assignment)
    // Merging is not expected to undo the size splits. It only runs while there are more than
    // MAX_AVG_SLICE_REPLICAS (64) Slice replicas per resource, and it always merges the adjacent
    // pair whose merged heat is lowest. Total heat is at most total load plus total normalized
    // size, which is under (1 + 1 / SIZE_LIMIT_HEADROOM_RATIO), about 1.83, times the maximum
    // desired load per resource. So some adjacent pair has merged heat under 2 * 1.83 / 64, about
    // 6%, of the maximum desired load, and the merged Slice's size is then under 6% of the maximum
    // desired size, below the 10% size split threshold. Slices above the minimum replica count
    // can't merge, which loosens this bound, so it's an expectation rather than a guarantee.
    MergePhase.merge(config, resources, assignment)
    observer.onPhaseComplete("Merge", assignment)

    // Ensure minimum total replicas. Done now because de-replication/merge may have reduced the
    // count below the minimum.
    Splitter.ensureMinTotalSliceReplicas(resources, assignment)
    observer.onPhaseComplete("SplitForMinReplicas", assignment)

    // Postcondition: currentNumReplicas <= maxReplicas <= numAvailableResources (no resources have
    // been excluded yet), so allocation phase precondition is satisfied.
    AllocationPhase.allocateUnassignedReplicas(assignment)
    observer.onPhaseComplete("Allocate", assignment)
    MigrationPhase.migrate(config, assignment)
    observer.onPhaseComplete("Migrate", assignment)
  }
}
