package com.databricks.dicer.assigner.algorithm

import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.caching.util.{
  CachingErrorCode,
  IntrusiveMinHeap,
  IntrusiveMinHeapElement,
  PrefixLogger
}
import com.databricks.dicer.assigner.algorithm.Algorithm.{Config, MAX_AVG_SLICE_REPLICAS}

/**
 * Merges adjacent cold Slices that both have the minimum number of replicas, to keep the total
 * replica count at most MAX_AVG_SLICE_REPLICAS per resource. This phase repeatedly merges the
 * coldest such pairs until the total replica count is within bounds. The merged Slice keeps the
 * minimum number of replicas, so merging never changes how many replicas any key has, or the total
 * target size.
 */
private[assigner] object MergePhase {

  /**
   * Merges adjacent Slices of `assignment` that both have the resource-adjusted minimum number of
   * replicas, coldest pairs first, until `assignment` has at most MAX_AVG_SLICE_REPLICAS replicas
   * per available resource in `resources`, or no candidate pairs remain. Merging does not change
   * the number of replicas of any key or the total target size.
   */
  def merge(config: Config, resources: Resources, assignment: MutableAssignment): Unit = {
    new Merger(config, resources, assignment).run()
  }

  /**
   * Merges the coldest slice pairs until the total number of slice replicas is less than or equal
   * to (MAX_AVG_SLICE_REPLICAS * numResources).
   *
   * A merged Slice may end up above the split threshold, but this should be rare because we merge
   * the coldest pairs.
   * Likewise, it is expected, but not guaranteed, to stay below the replication threshold (see
   * [[CandidateSlicePair.merge]]).
   *
   * Skipping Slices with more than the minimum number of replicas does not keep merging from
   * reaching the bound. Those Slices are hot: de-replication runs first and leaves each of their
   * replicas with at least the de-replication threshold of load, which is at least a quarter of
   * the average load per resource. So together they hold at most 4 replicas per resource, and
   * merging each run of minimum-replica Slices between them brings the total under the bound.
   */
  private class Merger(config: Config, resources: Resources, assignment: MutableAssignment) {

    private val logger = PrefixLogger.create(getClass, config.target.name)

    /**
     * A candidate is a pair of adjacent slices that may be merged. While the [[Merger]] is running,
     * it repeatedly finds the candidate with the lowest priority (the raw heat per replica of the
     * merged Slice; see [[CandidateSlicePair.updatePriority]]) and merges it. To motivate the data
     * structures used in this implementation, consider the assignment with the following Slices and
     * corresponding load values, with one replica each and no size (so priority is total load):
     *
     *     ["","b")->10.0, ["b","c")->5.0, ["c","d")->5.0, ["d",∞)->10.0
     *
     * In this example, there are three candidates for merging: we can choose to merge at "b", "c",
     * or "d". Each [[CandidateSlicePair]] is an [[IntrusiveMinHeapElement]] instance in which the
     * priority is the total load of the adjacent slices, which allows us to efficiently find the
     * best candidate (with the lowest total load) at each step in an [[IntrusiveMinHeap]], and to
     * update the priorities of candidates as their neighbors are merged. The min-heap for the
     * example above contains:
     *
     *     Candidate(left=["b","c")->5.0, right=["c","d")->5.0), priority=10.0)
     *     Candidate(left=["","b")->10.0, right=["b","c")->5.0), priority=15.0)
     *     Candidate(left=["c","d")->5.0, right=["d",∞)->10.0), priority=15.0)
     *
     * The heap is intrusive because after merging a particular candidate, the expected total load
     * for the surrounding candidates is also modified. For example, if we merge at "c" (since the
     * corresponding candidate has the lowest total load), then the heap becomes:
     *
     *    Candidate(left=["","b")->10.0, right=["b","d")->10.0), priority=20.0)
     *    Candidate(left=["b","d")->10.0, right=["d",∞)->10.0), priority=20.0)
     *
     * The original candidate is removed from the heap, and the two surrounding candidates are
     * updated to reflect the new (potentially) affected Slices and the new total load. In addition,
     * we maintain `successorOpt` and `predecessorOpt` links for each candidate so that we can
     * efficiently find the candidates that need to be fixed up after a merge.
     */
    private class CandidateSlicePair(
        private var left: assignment.MutableSliceAssignment,
        private var right: assignment.MutableSliceAssignment,
        private var predecessorOpt: Option[CandidateSlicePair])
        extends IntrusiveMinHeapElement[Double] {

      private var successorOpt: Option[CandidateSlicePair] = None

      // Fix up reverse link.
      if (predecessorOpt.isDefined) {
        predecessorOpt.get.successorOpt = Some(this)
      }

      // Initialize the priority of the candidate pair from the current `left` and `right` values.
      updatePriority()

      /**
       * REQUIRES: this candidate has been removed from [[candidates]].
       *
       * Merges [[left]] and [[right]]. Updates the priority of the predecessor and successor
       * candidates (if any) to reflect the priority they would have if they were merged and
       * fixes up the successor and predecessor links to reflect the merge.
       *
       * For example, suppose we start in this state:
       *
       * <pre>
       *   predecessor   candidate    successor
       *   [a,b)-[b,c)   [b,c)-[c,d)  [c,d)-[d,e)
       * </pre>
       *
       * After merging [b,c) with [c,d) to produce [b,d), we fix up the predecessor and successor
       * slice pairs and links as follows:
       *
       * <pre>
       *   predecessor     successor
       *   [a, b)-[b,d)    [b,d)-[d,e)
       * </pre>
       */
      def merge(): Unit = {
        iassert(!attached, "this candidate must be detached from the heap before merging")
        // Both halves have `minReplicas` (see `populateCandidates`).
        val merged: assignment.MutableSliceAssignment =
          left.mergeWithSuccessor(config.resourceAdjustedKeyReplicationConfig.minReplicas)

        // The merged Slice can exceed the replication threshold when many Slices above
        // `minReplicas` (e.g. replicated for load) leave few, hot candidate pairs, or when size
        // rather than load makes a pair the coldest. This should be rare; if it happens, fire a
        // degraded alert so we can revisit the merging strategy.
        logger.expect(
          merged.rawLoadPerReplica <= config.desiredLoadRange.replicateThreshold,
          CachingErrorCode.ASSIGNER_SLICE_AFTER_MERGE_TOO_HOT,
          // $COVERAGE-OFF$: Unreachable in test because this error condition is very rare or
          //                 impossible to be true.
          s"Merge results in per-replica load exceeding replicate threshold. leftSlice=$left, " +
          s"rightSlice=$right, mergedSlice=$merged, desiredLoadRange=${config.desiredLoadRange}"
          // $COVERAGE-ON$
        )

        if (predecessorOpt.isDefined) {
          val predecessor: CandidateSlicePair = predecessorOpt.get
          predecessor.right = merged
          predecessor.updatePriority()
          predecessor.successorOpt = successorOpt
        }
        if (successorOpt.isDefined) {
          val successor: CandidateSlicePair = successorOpt.get
          successor.left = merged
          successor.updatePriority()
          successor.predecessorOpt = predecessorOpt
        }
      }

      /**
       * Updates this candidate's priority: the raw heat per replica the merged Slice would have,
       * given its total raw load spread over the minimum number of replicas and its total size. The
       * priority determines the candidate's position in the [[candidates]] min-heap. This method
       * should be called when the candidate is initialized and when the candidate's `left` or
       * `right` values have been modified (due to the merging of adjacent Slices).
       */
      private def updatePriority(): Unit = {
        val minReplicas: Int = config.resourceAdjustedKeyReplicationConfig.minReplicas
        val mergedLoad: Double = (left.rawLoad + right.rawLoad) / minReplicas
        val mergedSize: Double = left.rawSize + right.rawSize
        setPriority(assignment.heatOf(mergedLoad, mergedSize))
      }
    }

    private val candidates = new IntrusiveMinHeap[Double, CandidateSlicePair]()

    /** See the main doc of [[Merger]]. */
    def run(): Unit = {
      val maxSliceReplicas: Int = MAX_AVG_SLICE_REPLICAS * resources.availableResources.size
      if (assignment.currentNumTotalSliceReplicas <= maxSliceReplicas) {
        // Early return if the max total replica count is already satisfied, to avoid the overhead
        // of populating candidates below.
        return
      }
      populateCandidates()
      while (assignment.currentNumTotalSliceReplicas > maxSliceReplicas && candidates.nonEmpty) {
        val candidate: CandidateSlicePair = candidates.pop()
        candidate.merge()
      }
    }

    /**
     * Populates all merge candidates: all pairs of adjacent Slices in [[assignment]] that both have
     * the minimum number of replicas.
     */
    private def populateCandidates(): Unit = {
      val minReplicas: Int = config.resourceAdjustedKeyReplicationConfig.minReplicas
      // Iterate over the assignment Slices in order to create candidates for each eligible
      // adjacent left-right pair. A Slice with more than the minimum number of replicas is never
      // merged, so it breaks the chain of predecessor/successor links between candidates.
      val it: Iterator[assignment.MutableSliceAssignment] = assignment.sliceAssignmentsIterator
      var left: assignment.MutableSliceAssignment = it.next()
      var predecessorOpt: Option[CandidateSlicePair] = None
      while (it.hasNext) {
        val right: assignment.MutableSliceAssignment = it.next()
        if (left.currentNumReplicas == minReplicas && right.currentNumReplicas == minReplicas) {
          val candidate = new CandidateSlicePair(left, right, predecessorOpt)
          candidates.push(candidate)
          predecessorOpt = Some(candidate)
        } else {
          predecessorOpt = None
        }
        left = right
      }
    }
  }
}
