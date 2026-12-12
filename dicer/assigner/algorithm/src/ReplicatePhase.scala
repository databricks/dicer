package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable

import com.databricks.dicer.assigner.algorithm.Algorithm.Config

/**
 * Adds replicas to hot slices. This phase increases replica counts for slices with per-replica
 * load exceeding the replication threshold, distributing load across multiple resources to reduce
 * per-replica load.
 */
private[assigner] object ReplicatePhase {

  /**
   * Adds replicas to hot Slices of `assignment`. For each Slice whose raw load per replica is above
   * `config.desiredLoadRange.replicateThreshold`, sets the replica count to the smallest value that
   * brings the load per replica to at most that threshold, but never above the resource-adjusted
   * maximum replicas. Other Slices are unchanged.
   *
   * PRECONDITION: The replica counts of `assignment` are not locked.
   */
  def replicate(config: Config, assignment: MutableAssignment): Unit = {
    val remainingCandidateSlices =
      mutable.PriorityQueue
        .empty[assignment.MutableSliceAssignment](assignment.sliceAsnOrderingByRawLoadPerReplica)
    remainingCandidateSlices ++= assignment.sliceAssignmentsIterator
    val replicateThreshold: Double = config.desiredLoadRange.replicateThreshold

    while (remainingCandidateSlices.nonEmpty &&
      remainingCandidateSlices.head.rawLoadPerReplica > replicateThreshold) {
      // If the per-replica load exceeds replicateThreshold (i.e. outside the desired range),
      // increase the replica count by the minimal amount needed to bring it back into range.
      // Concretely, choose the smallest replica count that yields a per-replica load with the
      // desired range, adjusted by the config. Note that the replicating never reduces the
      // per-replica load below deReplicateThreshold, because the deReplicateThreshold is
      // guaranteed by `DesiredLoadRange` to be less than 50% of replicateThreshold (since
      // going from i to j replicas reduces per-replica load by (1 - i/j), which can be at
      // most 1/2).
      val sliceAssignment: assignment.MutableSliceAssignment =
        remainingCandidateSlices.dequeue()

      // Choose the smallest replica count that brings per-replica load below the threshold.
      // This never reduces load below deReplicateThreshold (which is <50% of replicateThreshold).
      val numReplicas: Int =
        Math
          .ceil(sliceAssignment.rawLoad / config.desiredLoadRange.replicateThreshold)
          .toInt
          .min(config.resourceAdjustedKeyReplicationConfig.maxReplicas)
      sliceAssignment.adjustReplicas(numReplicas)
    }
  }
}
