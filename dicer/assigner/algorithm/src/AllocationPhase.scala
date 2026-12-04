package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable

import com.databricks.caching.util.AssertMacros.iassert

/**
 * Implements the allocation phase of the algorithm, which allocates all slice replicas that are not
 * assigned to resources. Uses a greedy algorithm that repeatedly assigns the hottest unassigned
 * Slice replica to the coldest available resource. `assignment` is updated as appropriate.
 *
 * The reason to start with the hottest unassigned Slice replica is that they are the most difficult
 * to assign. If we were to start with cooler Slice replicas, we'd be reducing the capacity of
 * available resources, making it more difficult to find a resource with the spare capacity for a
 * hot Slice replica.
 */
private[assigner] object AllocationPhase {

  /**
   * PRECONDITION: each slice's number of replicas is less than or equal to the number of eligible
   * resources.
   *
   * Allocates all slice replicas that are not assigned to resources.
   */
  def allocateUnassignedReplicas(assignment: MutableAssignment): Unit = {
    val numAvailableResources: Int = assignment.resourceStatesIteratorFromColdest().size
    for (sliceState: assignment.MutableSliceAssignment <- assignment.sliceAssignmentsIterator) {
      iassert(
        sliceState.currentNumReplicas <= numAvailableResources,
        s"Slice ${sliceState.slice} has ${sliceState.currentNumUnallocatedReplicas} unallocated " +
        s"replicas but only $numAvailableResources resources are available."
      )
    }

    // Gather all Slices that have at least 1 unallocated replica in a priority queue, where
    // slices are dequeued by greatest raw heat per replica first. Ties are broken by slice
    // ordering.
    val slicesWithUnallocatedReplicas =
      mutable.PriorityQueue.empty[assignment.MutableSliceAssignment](Ordering.by {
        sliceAssignment: assignment.MutableSliceAssignment =>
          (sliceAssignment.rawHeatPerReplica, sliceAssignment.slice)
      })
    for (sliceState: assignment.MutableSliceAssignment <- assignment.sliceAssignmentsIterator) {
      if (sliceState.currentNumUnallocatedReplicas > 0) {
        slicesWithUnallocatedReplicas.enqueue(sliceState)
      }
    }

    // Repeatedly assign the hottest unallocated Slice replica to the coldest available resource
    // until no unallocated Slice replicas remain.
    while (slicesWithUnallocatedReplicas.nonEmpty) {
      val sliceWithHottestUnallocatedReplicas: assignment.MutableSliceAssignment =
        slicesWithUnallocatedReplicas.dequeue()
      val numUnallocatedReplicas: Int =
        sliceWithHottestUnallocatedReplicas.currentNumUnallocatedReplicas

      // Collect the coldest set of resources which can be assigned a replica of this slice. Note
      // that we cannot allocate these resources to the slice during iteration because it would
      // change the order of the coldest resources and invalidate the iterator.
      val resourcesToAssign = mutable.ArrayBuffer[assignment.ResourceState]()
      val it: Iterator[assignment.ResourceState] = assignment.resourceStatesIteratorFromColdest()
      // The loop below is guaranteed to terminate, because in this context we have not excluded
      // any resources yet. So per the precondition above, for any slice,
      // `assignment.resourceStatesIteratorFromColdest().size()` >= `currentNumReplicas`
      //                                                         >= `numUnallocatedReplicas`
      while (resourcesToAssign.size < numUnallocatedReplicas) {
        iassert(
          it.hasNext,
          "Unexpected running out of healthy resources when allocating resources for " +
          s"${sliceWithHottestUnallocatedReplicas.slice}."
        )
        val resource: assignment.ResourceState = it.next()
        if (!resource.isAssigned(sliceWithHottestUnallocatedReplicas)) {
          resourcesToAssign += resource
        }
      }

      for (resource: assignment.ResourceState <- resourcesToAssign) {
        sliceWithHottestUnallocatedReplicas.allocateResource(resource)
      }
    }

    for (sliceState: assignment.MutableSliceAssignment <- assignment.sliceAssignmentsIterator) {
      iassert(
        sliceState.currentNumUnallocatedReplicas == 0,
        s"slice $sliceState has unallocated replicas after allocation phase."
      )
    }
  }
}
