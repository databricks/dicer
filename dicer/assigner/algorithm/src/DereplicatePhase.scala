package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable

import com.databricks.dicer.assigner.algorithm.Algorithm.{Config, SIZE_LIMIT_HEADROOM_RATIO}
import com.databricks.dicer.assigner.config.InternalTargetConfig.SizeLimitMetricConfig

/**
 * De-replicates slices that are above the minimum replica count but colder than the
 * de-replication load threshold, improving affinity.
 *
 * When size limits are configured, then removes more replicas until the total target size is
 * small enough for every resource to fit within the size limit hint with headroom.
 *
 * Never reduces replicas below the minimum. Replica counts are final once this phase completes
 * (see [[MutableAssignment.lockReplicaCounts]]).
 */
private[assigner] object DereplicatePhase {

  /**
   * Removes replicas from cold Slices of `assignment`. For each Slice whose raw load per replica is
   * below `config.desiredLoadRange.deReplicateThreshold`, sets the replica count to the largest
   * value that brings the load per replica to at least that threshold, but never below the
   * resource-adjusted minimum replicas.
   *
   * When `config.sizeLimitConfigOpt` is defined, then removes more replicas until the total target
   * size is at or below `sizeLimitHint * numAvailableResources / SIZE_LIMIT_HEADROOM_RATIO`, or
   * until no more replicas can be removed. This pass never takes a Slice below the minimum replicas
   * or its raw load per replica above `config.desiredLoadRange.replicateThreshold`.
   *
   * PRECONDITION: The replica counts of `assignment` are not locked.
   */
  def deReplicate(config: Config, assignment: MutableAssignment): Unit = {
    for (entry <- assignment.sliceAssignmentsIterator) {
      val sliceAssignment: assignment.MutableSliceAssignment = entry
      if (sliceAssignment.rawLoadPerReplica < config.desiredLoadRange.deReplicateThreshold) {
        // Choose the largest replica count that brings per-replica load above the threshold.
        // This never increases load above replicateThreshold (which is >2x deReplicateThreshold).
        val numReplicas: Int = Math
          .floor(sliceAssignment.rawLoad / config.desiredLoadRange.deReplicateThreshold)
          .toInt
          .max(config.resourceAdjustedKeyReplicationConfig.minReplicas)
        sliceAssignment.adjustReplicas(numReplicas)
      }
    }
    for (sizeLimitConfig: SizeLimitMetricConfig <- config.sizeLimitConfigOpt) {
      deReplicateForSize(config, sizeLimitConfig, assignment)
    }
  }

  /**
   * Because size metrics do not "divide" when adding replicas, it is possible to reduce the total
   * target size by removing replicas. While the total target size is too high,
   * greedily removes one replica at a time from the Slice with the lowest cost per unit of
   * size saved, until the total target size is at or below the threshold or no more replicas
   * can be removed. The cost of removing a replica is the raw load per replica of the Slice after
   * removal, and the size saved is the size of the Slice (each replica bears it in full).
   *
   * Never removes a replica that the load requires, so this pass never creates a load hotspot to
   * save size.
   */
  private def deReplicateForSize(
      config: Config,
      sizeLimitConfig: SizeLimitMetricConfig,
      assignment: MutableAssignment): Unit = {
    // Stop de-replicating at `sizeLimitHint * numResources / SIZE_LIMIT_HEADROOM_RATIO`, where the
    // average resource is about 83% full. This targets the total size rather than the maximum
    // desired size, which depends on the total and so isn't known until this phase ends. Reaching
    // the threshold keeps the maximum desired size at the hint; otherwise, it is relaxed with the
    // same headroom (see<internal link>).
    val totalSizeThreshold: Double =
      sizeLimitConfig.sizeLimitHint * assignment.numAvailableResources / SIZE_LIMIT_HEADROOM_RATIO
    if (assignment.currentTotalTargetSize <= totalSizeThreshold) {
      return
    }
    val minReplicas: Int = config.resourceAdjustedKeyReplicationConfig.minReplicas
    val loadReplicateThreshold: Double = config.desiredLoadRange.replicateThreshold

    // Returns whether a replica can be removed from `sliceAssignment`: the Slice has more than the
    // minimum replicas and non-zero size, and its raw load per replica after removal stays at or
    // below the replication threshold (so the load never requires the replica). Once a Slice is
    // ineligible, it remains so, as removing replicas only increases load per replica.
    def canRemoveReplica(sliceAssignment: assignment.MutableSliceAssignment): Boolean = {
      val numReplicas: Int = sliceAssignment.currentNumReplicas
      numReplicas > minReplicas && sliceAssignment.rawSize > 0.0 &&
      sliceAssignment.rawLoad / (numReplicas - 1) <= loadReplicateThreshold
    }

    // Dequeue the candidate with the lowest cost per unit of size saved first (PriorityQueue
    // dequeues the greatest element, hence the reversed ordering). Ties are broken by slice order
    // for determinism.
    val candidates = mutable.PriorityQueue.empty[assignment.MutableSliceAssignment](
      Ordering.by { sliceAssignment: assignment.MutableSliceAssignment =>
        val rawLoadPerReplicaAfterRemoval: Double =
          sliceAssignment.rawLoad / (sliceAssignment.currentNumReplicas - 1)
        (rawLoadPerReplicaAfterRemoval / sliceAssignment.rawSize, sliceAssignment.slice)
      }.reverse
    )
    for (entry <- assignment.sliceAssignmentsIterator) {
      val sliceAssignment: assignment.MutableSliceAssignment = entry
      if (canRemoveReplica(sliceAssignment)) {
        candidates.enqueue(sliceAssignment)
      }
    }
    while (candidates.nonEmpty && assignment.currentTotalTargetSize > totalSizeThreshold) {
      val sliceAssignment: assignment.MutableSliceAssignment = candidates.dequeue()
      sliceAssignment.adjustReplicas(sliceAssignment.currentNumReplicas - 1)
      if (canRemoveReplica(sliceAssignment)) {
        // Re-enqueue with its updated priority.
        candidates.enqueue(sliceAssignment)
      }
    }
  }
}
