package com.databricks.dicer.assigner.algorithm

import java.time.Instant

import scala.collection.mutable

import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.dicer.assigner.config.ChurnConfig
import com.databricks.dicer.common.{SliceAssignment, SliceWithResources}
import com.databricks.dicer.external.{Slice, SliceKey}
import com.databricks.dicer.friend.{SliceMap, Squid}

/**
 * A mutable assignment of Slices to resources. It supports the following operations efficiently:
 *
 *  - Get the coldest and hottest resources (by effective heat, see below).
 *  - Get the list of Slices assigned to a resource.
 *  - Allocate/deallocate a resource to/from a Slice.
 *
 * Any resource that is in `baseAssignmentSliceMap` but not `resources.availableResources` is
 * considered unhealthy and returned by [[getUnhealthyResourceStates]], and unhealthy resources are
 * never returned by [[hottestResourceState]], [[coldestResourceState]] or
 * [[resourceStatesIteratorFromColdest]]. Resources in `resources.availableResources` but not
 * `assignment` are considered healthy, just with 0 slice replicas assigned to them initially (thus
 * they will be the coldest resources).
 *
 * <h1>Terminology</h1>
 *
 * See<internal link> for background. In brief:
 *
 *  - Load (e.g. queries per second) is split evenly among a Slice's replicas. Size (e.g. bytes of
 *    memory) is not: every replica holds the whole Slice. "Raw" load excludes churn penalties and
 *    "effective" load includes them (see [[MutableSliceAssignment]]); size has no penalty.
 *  - Total target size: size times replica count, summed over all Slices; equivalently, the total
 *    size that all resources are expected to bear. The name sets it apart from other senses of
 *    "assignment size", such as the serialized size of an assignment or its number of Slices.
 *  - Heat: one number for how full a Slice replica or resource is: the max of its load and its
 *    normalized size (`size / maxDesiredSize * maxDesiredLoad`), in load units (see [[heatOf]]).
 *    Normalizing makes a resource at the maximum desired size as hot as one at the maximum desired
 *    load. Heat equals
 *    load until [[enableSizeLimit]] is called. Because it is a max, a resource's heat is generally
 *    not the sum of its replicas' heats.
 *
 * <h1>Stages</h1>
 *
 * Heat depends on the total target size, which is only final once replica counts are. So a
 * MutableAssignment starts in a load stage, where replica counts may change but heat is
 * unavailable, and [[lockReplicaCounts]] moves it to a locked stage, where heat is available but
 * replica counts are fixed. Calls that violate the current stage throw `IllegalStateException`.
 * Sizes are tracked in both stages.
 *
 * Note that this mutable assignment abstraction is only used as a helper of [[Algorithm]],
 * providing efficient methods for the Algorithm to conveniently represent, inspect and manipulate
 * the assignment. Its interfaces are closely coupled with Algorithm's implementation and is not
 * meant to be used elsewhere.
 *
 * @param instant the time at which generation of the assignment started.
 * @param baseAssignmentSliceMap the slice map of the base assignment that is used to initialize the
 *                               current assignment.
 * @param resources the set of available resources.
 * @param adjustedLoadMap load information to use for load balancing. Load may include adjustments
 *                        to actual recent load measurements to account for (say) estimated future
 *                        load.
 * @param sizeMapOpt size information (borne in full by each replica of a Slice). When empty, all
 *                   Slices have zero size.
 * @param churnConfig configuration used to apply a churn penalty to recently reassigned
 *                    keys/Slices, where "recently" is relative to the provided `instant`.
 */
private[assigner] class MutableAssignment(
    instant: Instant,
    baseAssignmentSliceMap: SliceMap[SliceAssignment],
    resources: Resources,
    adjustedLoadMap: LoadMap,
    sizeMapOpt: Option[SizeMap],
    churnConfig: ChurnConfig) {

  /**
   * Defines an ordering that can be used to sort Slice assignments by per-replica load.
   *
   * The load for a Slice replica is measured in three ways: `rawLoadPerReplica`,
   * `effectiveLoadOnReplica`, and `reassignmentLoadPerReplica`. We use `rawLoadPerReplica` instead
   * of the alternatives:
   *
   *  - Because `reassignmentLoadPerReplica` is proportional to `rawLoad`, these two measurements
   *    can be used interchangeably.
   *  - `effectiveLoadOnReplica` is transiently higher after reassignments, but we prefer to
   *    prioritize processing Slices based their steady state load.
   *
   * Orders by `MutableSliceAssignment.slice` after load, so that Slices with the same load are not
   * sorted in an arbitrary order. This is not strictly necessary, but it makes the algorithm
   * deterministic, facilitating testing.
   */
  val sliceAsnOrderingByRawLoadPerReplica: Ordering[MutableSliceAssignment] = Ordering.by {
    sliceAssignment: MutableSliceAssignment =>
      (sliceAssignment.rawLoadPerReplica, sliceAssignment.slice)
  }

  /**
   * The size limit set by [[enableSizeLimit]], used to normalize size when computing heat. While
   * empty, heat is identical to load.
   */
  private var sizeLimitOpt: Option[MutableAssignment.SizeLimit] = None

  /** Whether [[lockReplicaCounts]] has been called (see "Stages" in the class docs). */
  private var replicaCountsLocked: Boolean = false

  /**
   * States for resources in the assignment, sorted by [[ResourceState.getEffectiveHeat]] and then
   * by [[ResourceState.resource]]. Because heat is mutable, it is critical to remove and then
   * re-add entries from the set when modifying load, size, or [[sizeLimitOpt]], otherwise the
   * data structure will be corrupted.
   *
   * Includes only resources that are in `resources.availableResources` and that have not been
   * excluded from load balancing consideration by calling [[ResourceState.exclude()]].
   *
   * Implementation note: initially populated in [[unhealthyResourceStates]] initializer.
   */
  private val resourceStatesByEffectiveHeat = mutable.SortedSet.empty[ResourceState](Ordering.by {
    resourceState: ResourceState =>
      (resourceState.effectiveHeatInternal, resourceState.resource)
  })

  /**
   * All Slice assignments ordered and keyed by [[MutableSliceAssignment.slice.lowInclusive]] so
   * that successor Slice assignments can be found efficiently for
   * [[MutableSliceAssignment.mergeWithSuccessor()]].
   *
   * INVARIANT: `sliceAssignments` are disjoint and complete.
   *
   * Implementation note: initially populated in [[unhealthyResourceStates]] initializer.
   */
  private val mutableSliceAssignments = mutable.TreeMap.empty[SliceKey, MutableSliceAssignment]

  /** The set of resources assigned in the [[baseAssignmentSliceMap]]. */
  private val baseAssignmentAssignedResources: Set[Squid] =
    baseAssignmentSliceMap.entries.flatMap { sliceAssignment: SliceAssignment =>
      sliceAssignment.resourcesSet
    }.toSet

  /** Tracks the current total number of slice replicas, including the unassigned ones. */
  private var numTotalSliceReplicas: Int = 0

  /**
   * Tracks the current total size across all slice replicas, including the unassigned ones. Each
   * replica bears the full size of its Slice.
   */
  private var totalTargetSize: Double = 0.0

  /**
   * The state for each resource that is in the [[baseAssignmentSliceMap]] but not in
   * [[resources.availableResources]]. These resources are considered unhealthy and will have all of
   * their slice replicas unassigned in the algorithm's policy phase.
   *
   * During initialization of this vector (which is immutable), we also populate the mutable
   * [[resourceStatesByEffectiveHeat]] and [[mutableSliceAssignments]] collections.
   */
  private val unhealthyResourceStates: Vector[ResourceState] = {
    // Add all slices from `baseAssignmentSliceMap` into `mutableSliceAssignments`, and add all
    // resources from `baseAssignmentSliceMap` in to `existingResourceStatesBySquid` below.
    //
    // Note that `existingResourceStatesBySquid` is updated inside
    // `MutableSliceAssignment.createFromExisting` to avoid the duplicated logic to inspect the
    // resources inside `existingSliceAssignment`.
    val existingResourceStatesBySquid = mutable.Map[Squid, ResourceState]()
    for (existingSliceAssignment: SliceAssignment <- baseAssignmentSliceMap.entries) {
      val sliceAssignment = MutableSliceAssignment.createFromExisting(
        existingSliceAssignment,
        // `existingResourceStatesBySquid` will be updated with the resources contained in
        // `existingSliceAssignment`, if it hasn't contained them already.
        resourceStatesBuilder = existingResourceStatesBySquid
      )
      addMutableSliceAssignment(sliceAssignment)
    }

    // Populate `unhealthyResourceStates` and `resourceStatesByEffectiveHeat` for all resources
    // referenced in `baseAssignmentSliceMap`. Note that we do this _after_ the loop above so that
    // we don't have to repeatedly update the position of resources in
    // `resourceStatesByEffectiveHeat` as their load is repeatedly modified by adding Slices. This
    // is a performance optimization, as `MutableSliceAssignment` will automatically update
    // `resourceStatesByEffectiveHeat` when the `MutableSliceAssignment.resourceState` is updated.
    val unhealthyResourceStatesBuilder = Vector.newBuilder[ResourceState]
    for (resourceState: ResourceState <- existingResourceStatesBySquid.values) {
      if (resources.availableResources.contains(resourceState.resource)) {
        resourceStatesByEffectiveHeat.add(resourceState)
      } else {
        unhealthyResourceStatesBuilder += resourceState
      }
    }

    // Ensure that all resources that are in `availableResources` but not in
    // `baseAssignmentSliceMap` are added to `resourceStatesByEffectiveHeat`.
    for (resource: Squid <- resources.availableResources) {
      if (!existingResourceStatesBySquid.contains(resource)) {
        resourceStatesByEffectiveHeat.add(new ResourceState(resource))
      }
    }

    unhealthyResourceStatesBuilder.result()
  }

  /**
   * Returns state for all unhealthy resources (those in `baseAssignmentSliceMap` but not in
   * `resource.availableResources`). Note the order of the unhealthy resources is not guaranteed.
   */
  def getUnhealthyResourceStates: Vector[ResourceState] = unhealthyResourceStates

  /**
   * Returns whether any resources that are eligible for load balancing remain. An eligible resource
   * is in [[resources.availableResources]] and has not yet been excluded using
   * [[ResourceState.exclude()]].
   */
  def eligibleResourcesRemain: Boolean = {
    resourceStatesByEffectiveHeat.nonEmpty
  }

  /**
   * REQUIRES: `eligibleResourcesRemain` is true.
   *
   * Gets state for an eligible resource with the lowest effective heat.
   */
  def coldestResourceState: ResourceState = resourceStatesByEffectiveHeat.head

  /**
   * Returns an iterator that traverses all the remaining resources that are eligible for load
   * balancing (see remarks on [[eligibleResourcesRemain]]), from the lowest effective heat to the
   * highest.
   *
   * IMPORTANT: The returned iterator is invalidated if any Slice is (re-)assigned or any resource
   * is removed, i.e. either of the following method is called:
   *
   * - [[MutableSliceAssignment.allocateResource]],
   * - [[MutableSliceAssignment.deallocateResource]],
   * - [[MutableSliceAssignment.adjustReplicas]],
   * - [[ResourceState.exclude]].
   */
  def resourceStatesIteratorFromColdest(): Iterator[ResourceState] = {
    resourceStatesByEffectiveHeat.iterator
  }

  /**
   * REQUIRES: `eligibleResourcesRemain` is true.
   *
   * Gets state for an eligible resource with the highest effective heat.
   */
  def hottestResourceState: ResourceState = resourceStatesByEffectiveHeat.last

  /**
   * Returns an iterator over all Slice assignments in the assignment. The iterator is invalidated
   * if the assignment is modified, i.e. either of the following methods is called:
   *
   * - [[MutableSliceAssignment.split]],
   * - [[MutableSliceAssignment.mergeWithSuccessor()]].
   */
  def sliceAssignmentsIterator: Iterator[MutableSliceAssignment] =
    mutableSliceAssignments.values.iterator

  /** Returns the number of available resources (`resources.availableResources`). */
  def numAvailableResources: Int = resources.availableResources.size

  /**
   * Returns the number of slice replicas (rather than base slices) in the current assignment,
   * including those not assigned to any resource!
   */
  def currentNumTotalSliceReplicas: Int = numTotalSliceReplicas

  /**
   * Returns the total target size: the total size across all slice replicas in the current
   * assignment (each replica bears the full size of its Slice), including those not allocated to
   * any resource.
   */
  def currentTotalTargetSize: Double = totalTargetSize

  /**
   * Moves this assignment from the load stage to the locked stage (see "Stages" in the class docs):
   * makes heat available, and prevents any further change to the number of replicas of each key.
   */
  @throws[IllegalStateException]("if replica counts have already been locked")
  def lockReplicaCounts(): Unit = {
    if (replicaCountsLocked) {
      throw new IllegalStateException("Replica counts already locked.")
    }
    replicaCountsLocked = true
  }

  /**
   * REQUIRES: `maxDesiredLoad` and `maxDesiredSize` are positive.
   *
   * Switches the definition of heat (see [[heatOf]]) from load alone to the max of load and
   * normalized size, where a resource bearing `maxDesiredSize` is as hot as one bearing
   * `maxDesiredLoad`. Heat remains expressed in load units, so load thresholds (e.g.,
   * `maxDesiredLoad`) are compared against heat.
   */
  @throws[IllegalArgumentException]("if `maxDesiredLoad` or `maxDesiredSize` is not positive")
  @throws[IllegalStateException]("if replica counts have not been locked")
  @throws[IllegalStateException]("if size limits have already been enabled")
  def enableSizeLimit(maxDesiredLoad: Double, maxDesiredSize: Double): Unit = {
    require(maxDesiredLoad > 0.0, s"maxDesiredLoad must be positive: $maxDesiredLoad")
    require(maxDesiredSize > 0.0, s"maxDesiredSize must be positive: $maxDesiredSize")
    assertReplicaCountsLocked()
    if (sizeLimitOpt.isDefined) {
      throw new IllegalStateException("Size limits already enabled.")
    }
    // Enabling size limits changes every resource's heat, so the sorted set must be rebuilt.
    val eligibleResourceStates: Vector[ResourceState] = resourceStatesByEffectiveHeat.toVector
    resourceStatesByEffectiveHeat.clear()
    sizeLimitOpt = Some(MutableAssignment.SizeLimit(maxDesiredLoad, maxDesiredSize))
    resourceStatesByEffectiveHeat ++= eligibleResourceStates
  }

  /** Returns the maximum desired size per resource if [[enableSizeLimit]] has been called. */
  def getMaxDesiredSizeOpt: Option[Double] = {
    sizeLimitOpt.map((_: MutableAssignment.SizeLimit).maxDesiredSize)
  }

  /**
   * Returns the heat (the max of `load` and normalized `size`, in load units) of a Slice replica
   * or resource bearing the given `load` and `size`. Equal to `load` until [[enableSizeLimit]] is
   * called.
   */
  @throws[IllegalStateException]("if replica counts have not been locked")
  def heatOf(load: Double, size: Double): Double = {
    assertReplicaCountsLocked()
    heatOfInternal(load, size)
  }

  /**
   * Converts this mutable assignment to a complete, disjoint list of Slice -> Resource mappings.
   */
  def toSliceAssignments: SliceMap[SliceWithResources] = {
    // `mutableSliceAssignments` includes Slice assignments in Slice order, so we do not need to
    // sort them in this method.
    val sliceAssignmentsBuilder = Vector.newBuilder[SliceWithResources]
    sliceAssignmentsBuilder.sizeHint(mutableSliceAssignments.size)
    for (sliceAssignment: MutableSliceAssignment <- this.mutableSliceAssignments.values) {
      sliceAssignmentsBuilder += SliceWithResources(
        sliceAssignment.slice,
        sliceAssignment.allocatedReplicasByResource.keys.toSet
      )
    }
    new SliceMap(sliceAssignmentsBuilder.result(), (_: SliceWithResources).slice)
  }

  /**
   * REQUIRES: a slice assignment for `slice.lowInclusive` does not already exist.
   *
   * Adds `sliceAssignment` to [[mutableSliceAssignments]] and maintains [[numTotalSliceReplicas]].
   */
  private def addMutableSliceAssignment(sliceAssignment: MutableSliceAssignment): Unit = {
    val existingOpt: Option[MutableSliceAssignment] =
      mutableSliceAssignments.put(sliceAssignment.slice.lowInclusive, sliceAssignment)
    iassert(
      existingOpt.isEmpty,
      s"Slice assignment already exists for ${sliceAssignment.slice.lowInclusive}: $existingOpt"
    )
    numTotalSliceReplicas += sliceAssignment.currentNumReplicas
    totalTargetSize += sliceAssignment.currentNumReplicas * sliceAssignment.rawSize
  }

  /**
   * REQUIRES: `sliceAssignment` is in [[mutableSliceAssignments]].
   *
   * Removes `sliceAssignment` from [[mutableSliceAssignments]] and maintains
   * [[numTotalSliceReplicas]].
   */
  private def removeMutableSliceAssignment(sliceAssignment: MutableSliceAssignment): Unit = {
    val existingOpt: Option[MutableSliceAssignment] =
      mutableSliceAssignments.remove(sliceAssignment.slice.lowInclusive)
    iassert(
      existingOpt.contains(sliceAssignment),
      s"$sliceAssignment was not in the assignment: existing=$existingOpt"
    )
    numTotalSliceReplicas -= sliceAssignment.currentNumReplicas
    totalTargetSize -= sliceAssignment.currentNumReplicas * sliceAssignment.rawSize
  }

  /** Like [[heatOf]], but available in both stages (heat is load in the load stage). */
  private def heatOfInternal(load: Double, size: Double): Double = {
    sizeLimitOpt match {
      case None =>
        // Avoid any arithmetic so behavior is bit-for-bit identical when size limits are disabled.
        load
      case Some(sizeLimit: MutableAssignment.SizeLimit) =>
        // Warning: always normalize size with `SizeLimit.normalize`. Do not "optimize" this by
        // precomputing `maxDesiredLoad / maxDesiredSize` as a factor: when `maxDesiredSize` is
        // tiny the factor becomes infinity, so heat becomes infinity, or NaN for zero-size Slices,
        // and the ordering of resources by heat stops making sense.
        load.max(sizeLimit.normalize(size))
    }
  }

  /** Verifies that [[lockReplicaCounts]] has been called. */
  @throws[IllegalStateException]("if replica counts have not been locked")
  private def assertReplicaCountsLocked(): Unit = {
    if (!replicaCountsLocked) {
      throw new IllegalStateException("Heat is only available once replica counts are locked.")
    }
  }

  /** Returns the size of `slice` according to `sizeMapOpt` (zero if there is no size map). */
  private def sizeOf(slice: Slice): Double = {
    sizeMapOpt match {
      case Some(sizeMap: SizeMap) => sizeMap.getSize(slice)
      case None => 0.0
    }
  }

  object forTest {

    /**
     * Checks:
     *
     *  - [[resourceStatesByEffectiveHeat]] collection has not been corrupted (it is in load order).
     *  - Invariants for [[ResourceState]] entries (see
     *    [[ResourceState.forTest.checkInvariants()]]).
     *  - [[MutableSliceAssignment]] instances in [[mutableSliceAssignments]] have the expected
     *    links.
     *  - [[mutableSliceAssignments]] is complete and disjoint.
     */
    def checkInvariants(): Unit = {
      if (resourceStatesByEffectiveHeat.nonEmpty) {
        // Verify that `resourceStatesByEffectiveHeat` is in increasing load order with the resource
        // used to break ties, and check local invariants for each element.
        var previousResourceState: ResourceState = resourceStatesByEffectiveHeat.head
        previousResourceState.forTest.checkInvariants()
        for (resourceState: ResourceState <- resourceStatesByEffectiveHeat.tail) {
          resourceState.forTest.checkInvariants()
          iassert(
            (previousResourceState.effectiveHeatInternal, previousResourceState.resource)
            <= ((resourceState.effectiveHeatInternal, resourceState.resource))
          )
          previousResourceState = resourceState
        }
      }

      // Verify that the number of replicas of each slice assignment is correct.
      for (sliceAssignment: MutableSliceAssignment <- sliceAssignmentsIterator) {
        iassert(
          sliceAssignment.currentNumReplicas ==
          sliceAssignment.currentNumUnallocatedReplicas +
          sliceAssignment.allocatedReplicasByResource.size
        )
      }

      // Verify that the number of total replicas of the mutable assignment is correct.
      iassert(
        mutableSliceAssignments.values
          .map((_: MutableSliceAssignment).currentNumReplicas)
          .sum == currentNumTotalSliceReplicas
      )
      val expectedTotalTargetSize: Double = mutableSliceAssignments.values.map {
        sliceAssignment: MutableSliceAssignment =>
          sliceAssignment.currentNumReplicas * sliceAssignment.rawSize
      }.sum
      // Sizes may be large (e.g. bytes), so compare with a relative tolerance.
      iassert(
        Math.abs(expectedTotalTargetSize - currentTotalTargetSize) <
        1e-5 * expectedTotalTargetSize.max(1.0),
        s"$expectedTotalTargetSize != $currentTotalTargetSize"
      )

      // Validate that `mutableSliceAssignments` is complete and disjoint.
      toSliceAssignments
    }
  }

  /**
   * The abstraction tracking the states associated with an allocation of a slice replica on a
   * resource.
   *
   * @param churnPenaltyRatio The churn penalty ratio associated with this allocation of the slice
   *                          replica. It is calculated based on how long the slice has been
   *                          continuously assigned to the resource, and any re-assignment will
   *                          cause the maximum churn penalty.
   * @param resourceState     The state of the resource that the slice replica is assigned to.
   */
  class AllocatedReplica(val churnPenaltyRatio: Double, val resourceState: ResourceState)

  /**
   * PRECONDITION: `numReplicas >= 1`, `allocatedReplicasByResource.size <= numReplicas`.
   *
   * State maintained for each Slice in the parent [[MutableAssignment]].
   *
   * It represents a slice containing one or multiple "slice replicas", and each of those slice
   * replicas may or may not be assigned to a [[ResourceState]] at any time point. Callers may use
   * [[allocateResource]] or [[deallocateResource]] to manipulate the allocation relationship
   * between slice replicas and resources.
   *
   * The total number of the slice replicas is indicated by [[numReplicas]], and importantly, this
   * value does not change as slice replicas are allocated to or de-allocated from
   * resources: [[numReplicas]] represents an internal property, the number of replicas of the
   * `slice`, which is unrelated with whether the replicas are assigned on any resources or not, and
   * can only be changed when the user calls [[adjustReplicas]].
   *
   * Among all replicas of the slice, the replicas currently allocated on a resource are tracked
   * in [[allocatedReplicasByResource]], so we can know the resource they are assigned on and the
   * churn penalty associated with this allocation. The size of [[allocatedReplicasByResource]] can
   * not exceed [[numReplicas]]. When [[adjustReplicas]] is called to scale down the replicas, it
   * may automatically shrink the [[allocatedReplicasByResource]] map and de-allocate resources to
   * fit the new [[numReplicas]] bound.
   *
   * The number of unallocated replicas can be accessed via [[currentNumUnallocatedReplicas]], and
   * there is no separate data structure to track the unallocated replicas themselves, as they
   * don't contain any interesting information.
   *
   * Each replica of the slice is considered to have evenly distributed equal raw load (see
   * [[rawLoadPerReplica]]). The per-replica raw load is calculated as `rawLoad / numReplicas`.
   *
   * IMPORTANT: We use this approach to model the mutable slice assignment, because in this way the
   * [[rawLoadPerReplica]] won't be changed as replicas are allocated to or de-allocated from
   * resources. The [[rawLoadPerReplica]] is used in the policy and allocation phases of the
   * Algorithm for various decisions, and the number of *allocated* replicas may change during those
   * phases. It is important that we have a stable [[rawLoadPerReplica]] value that accurately
   * reflects the objective per-replica load, i.e. `rawLoad / numReplicas`, where `numReplicas`
   * should be the total number of both allocated and unallocated replicas.
   *
   * The back links, loads, and positions in [[resourceStatesByEffectiveHeat]] for the resources
   * inside [[allocatedReplicasByResource]] will be automatically updated, upon construction of this
   * class or any calling of its public methods.
   *
   * INVARIANT: [[ResourceState.getAssignedSlices]] contains `this` for each resource in
   *            [[allocatedReplicasByResource]].
   *
   * @param rawLoad                     The total raw load on the `slice` without churn adjustment.
   *                                    Despite the name "raw", in the Algorithm implementation it
   *                                    is actually the load containing the reservation adjustment (
   *                                    see `ReservationHintP`).
   * @param rawSize                     The size of the `slice`, borne in full by each replica (size
   *                                    is not divided among replicas the way load is).
   * @param numReplicas                 The number of replicas this `slice` currently has. This
   *                                    number will take both allocated and unallocated slice
   *                                    replicas into account. The per-replica load calculation is
   *                                    based on this number.
   * @param allocatedReplicasByResource Map from the resources (represented by [[Squid]]s) that are
   *                                    currently allocated to the `slice`, to the
   *                                    [[AllocatedReplica]] states associated to the allocated
   *                                    resource. Note that despite the allocated replicas, the
   *                                    MutableSliceAssignment might also have some unallocated
   *                                    replicas (see [[currentNumUnallocatedReplicas]]). The
   *                                    unallocated replicas are not tracked in any separate data
   *                                    structures though, as they don't contain any interesting
   *                                    information (except the number of unallocated slices
   *                                    themselves, which is accessible from
   *                                    [[currentNumUnallocatedReplicas]]).
   */
  class MutableSliceAssignment private (
      val slice: Slice,
      val rawLoad: Double,
      val rawSize: Double,
      private var numReplicas: Int,
      private[MutableAssignment] val allocatedReplicasByResource: mutable.Map[
        Squid,
        AllocatedReplica]) {

    iassert(numReplicas >= 1)
    iassert(allocatedReplicasByResource.size <= numReplicas)

    for (allocatedReplica: AllocatedReplica <- allocatedReplicasByResource.values) {
      allocatedReplica.resourceState.addSlice(this)
    }

    /*
     * Implementation note:
     *
     * When allocating a resource to a replica, we always follow this order:
     * 1. Add resource to the MutableSliceAssignment in `allocatedReplicasByResource`.
     * 2. Add slice to the ResourceState.
     *
     * When de-allocating a resource from a replica, we do it in reverse order:
     * 1. Remove slice from the ResourceState.
     * 2. Remove resource from the MutableSliceAssignment's `allocatedReplicasByResource`.
     *
     * This is because removing a slice from a resource requires the resource to update its
     * effective load, which requires looking itself up in the slice.
     */

    /**
     * PRECONDITION: `this` must be contained in the outer MutableAssignment.
     * PRECONDITION: `resourceState` is not currently assigned to this `slice`, i.e.
     *               `resourceState.isAssigned(this)` returns false.
     * PRECONDITION: `currentNumUnallocatedReplicas` > 0. See the main class doc for why this
     *                precondition is required.
     *
     * Allocates the resource represented by `resourceState` to this `slice`.
     *
     * Note the number of replicas of this `slice` is not changed by this method.
     */
    def allocateResource(resourceState: ResourceState): Unit = {
      assertAttachedToOuterAssignment()
      iassert(
        !isAllocatedToResource(resourceState.resource),
        s"Trying to allocate ${resourceState.resource} to $slice where it is already assigned."
      )
      iassert(
        currentNumUnallocatedReplicas > 0,
        s"Trying to allocate ${resourceState.resource} to $slice, but all of its replicas are " +
        s"already allocated."
      )
      // Newly allocated Slice replicas have the maximum churn penalty.
      val newAllocatedReplica =
        new AllocatedReplica(churnPenaltyRatio = churnConfig.maxPenaltyRatio, resourceState)
      allocatedReplicasByResource(resourceState.resource) = newAllocatedReplica
      resourceState.addSlice(this)
    }

    /**
     * PRECONDITION: `this` must be contained in the outer MutableAssignment.
     * PRECONDITION: `resourceState` is currently assigned to this `slice`, i.e.
     *               `resourceState.isAssigned(this)` returns true.
     *
     * Deallocate the resource represented by `resourceState` to this `slice`.
     *
     * Note the number of replicas of this `slice` is not changed by this method.
     */
    def deallocateResource(resourceState: ResourceState): Unit = {
      assertAttachedToOuterAssignment()
      iassert(
        isAllocatedToResource(resourceState.resource),
        s"Trying to deallocate ${resourceState.resource} from $slice where it is not assigned."
      )
      val allocatedReplicaToRemove: AllocatedReplica = allocatedReplicasByResource(
        resourceState.resource
      )
      allocatedReplicaToRemove.resourceState.removeSlice(this)
      allocatedReplicasByResource.remove(resourceState.resource)
    }

    /**
     * PRECONDITION: `resource` is currently assigned to this `slice`.
     *
     * Returns the current effective load (or churn adjusted load), which takes the churn penalty
     * into account, for the slice replica that is assigned on `resource`.
     */
    def effectiveLoadOnReplica(resource: Squid): Double = {
      iassert(
        isAllocatedToResource(resource),
        s"Trying to get effective load of $slice on $resource where it is not assigned."
      )
      rawLoadPerReplica * (1.0 + allocatedReplicasByResource(resource).churnPenaltyRatio)
    }

    /**
     * Returns the effective load that would be imposed by the current [[slice]] on a newly assigned
     * resource (predicts the value of [[effectiveLoadOnReplica]] for a new resource after
     * [[allocateResource]]). Used in the greedy load balancing algorithm to determine whether
     * reassigning the Slice might be beneficial.
     */
    def reassignmentLoadPerReplica: Double = {
      rawLoadPerReplica * (1.0 + churnConfig.maxPenaltyRatio)
    }

    /**
     * Returns the raw load (reservation adjusted load, see remarks for [[rawLoad]]) of one single
     * slice replica of this `slice`, assuming the total slice load is evenly distributed among the
     * replicas.
     */
    def rawLoadPerReplica: Double = {
      rawLoad / numReplicas
    }

    /**
     * Returns the raw heat per replica of this `slice`: the heat (see [[MutableAssignment.heatOf]])
     * of [[rawLoadPerReplica]] and [[rawSize]]. Ignores churn penalties. Equal to
     * [[rawLoadPerReplica]] until size limits are enabled.
     */
    @throws[IllegalStateException]("if replica counts have not been locked")
    def rawHeatPerReplica: Double = heatOf(rawLoadPerReplica, rawSize)

    /**
     * Returns the metric that dominates [[rawHeatPerReplica]]: [[MutableAssignment.Metric.Size]]
     * if the normalized size of this `slice` exceeds its raw load per replica, and
     * [[MutableAssignment.Metric.Load]] otherwise.
     */
    @throws[IllegalStateException]("if replica counts have not been locked")
    def dominantMetric: MutableAssignment.Metric = {
      assertReplicaCountsLocked()
      // Warning: normalize size with `SizeLimit.normalize`, as in `heatOfInternal`. A
      // precomputed `maxDesiredLoad / maxDesiredSize` factor can be infinity (see there).
      sizeLimitOpt match {
        case Some(sizeLimit: MutableAssignment.SizeLimit)
            if sizeLimit.normalize(rawSize) > rawLoadPerReplica =>
          MutableAssignment.Metric.Size
        case _ =>
          MutableAssignment.Metric.Load
      }
    }

    /**
     * Returns the current number of replicas for this `slice` (containing both allocated and
     * unallocated replicas).
     */
    def currentNumReplicas: Int = {
      numReplicas
    }

    /** Returns the current number of unallocated replicas for this `slice`. */
    def currentNumUnallocatedReplicas: Int = {
      numReplicas - allocatedReplicasByResource.size
    }

    /**
     * PRECONDITION: `this` must be attached to the outer MutableAssignment.
     *
     * Attempts to split this Slice into two halves with equal values of `metric`, using the map
     * for `metric`. The other metric is apportioned to the halves using its own map.
     *
     * When successful, the two split subslices will contain the same number of replicas and
     * assigned resources as before, and the higher level [[MutableAssignment]]'s data structures
     * will be maintained (i.e. removing this slice from the assignment and adding two subslices in
     * its place, which are returned as a tuple).
     *
     * When unsuccessful, returns None. The Slice is unsplittable if it includes only a single key
     * or if it has no `metric`.
     */
    def split(metric: MutableAssignment.Metric)
        : Option[(MutableSliceAssignment, MutableSliceAssignment)] = {
      assertAttachedToOuterAssignment()
      val existingLoad: Double = adjustedLoadMap.getLoad(slice)
      val existingSize: Double = sizeOf(slice)
      val split: LoadMap.Split = metric match {
        case MutableAssignment.Metric.Load => adjustedLoadMap.getSplit(slice, existingLoad / 2)
        case MutableAssignment.Metric.Size =>
          sizeMapOpt match {
            case Some(sizeMap: SizeMap) => sizeMap.getSplit(slice, existingSize / 2)
            case None => return None // No sizes, so nothing to split by.
          }
      }
      if (slice.lowInclusive < split.splitKey && split.splitKey < slice.highExclusive) {
        iassert(
          split.splitKey.isFinite,
          "`splitKey` is strictly less than `slice.highExclusive` and cannot be infinity"
        )
        val finiteSplitKey: SliceKey = split.splitKey.asFinite
        val slice1 = Slice(slice.lowInclusive, finiteSplitKey)
        val slice2 = Slice(finiteSplitKey, slice.highExclusive)
        val (primaryRateLoadPrefix, sizePrefix): (Double, Double) = metric match {
          case MutableAssignment.Metric.Load => (split.prefixApportionedValue, sizeOf(slice1))
          case MutableAssignment.Metric.Size =>
            (adjustedLoadMap.getLoad(slice1), split.prefixApportionedValue)
        }
        // Handle floating point rounding, as in `MetricMap.Builder.putEntryWithKeyValues`.
        val primaryRateLoadSuffix: Double = (existingLoad - primaryRateLoadPrefix).max(0.0)
        val sizeSuffix: Double = (existingSize - sizePrefix).max(0.0)

        // Remove the existing slice and maintains all data structures associated with it.
        this.removeFromAllResources()
        removeMutableSliceAssignment(this)

        // Add the subslices and maintain all data structures associated with them. Note that
        // the ResourceStates will be updated in the constructor of MutableSliceAssignment.
        val sliceAssignment1 = new MutableSliceAssignment(
          slice1,
          primaryRateLoadPrefix,
          sizePrefix,
          // The subslices have the same number of replicas and currently assigned resources as
          // before.
          this.numReplicas,
          allocatedReplicasByResource.clone()
        )
        addMutableSliceAssignment(sliceAssignment1)
        val sliceAssignment2 = new MutableSliceAssignment(
          slice2,
          primaryRateLoadSuffix,
          sizeSuffix,
          this.numReplicas,
          allocatedReplicasByResource.clone()
        )
        addMutableSliceAssignment(sliceAssignment2)
        Some((sliceAssignment1, sliceAssignment2))
      } else {
        // A split is not possible.
        None
      }
    }

    /**
     * PRECONDITION: `this` must be attached to the outer MutableAssignment.
     * PRECONDITION: `this` is not the last Slice in the assignment and `this` is contained in the
     * assignment.
     *
     * Merges this Slice with its successor and returns the merged Slice. The merged Slice:
     *
     *  - Covers the same range of keys as this Slice and its successor.
     *
     *  - Has the given number of replicas `numReplicas`.
     *
     *  - The resources after merging are chosen in a way that maximizes the part of the load that
     *    won't be "moved" before and after merging, i.e. minimizing the churn. This is done by
     *    taking the resources that shares the maximum load from the previous slices (see example
     *    below). Also, unhealthy resources will be excluded from consideration.
     *
     *  - If a resource that is assigned the merged slice was previously assigned both halves before
     *    the merge, then the churn penalty for the merged slice is chosen to be the max of the
     *    churn penalties of the two slices before the merge. Otherwise, the merged slice is given
     *    the max churn penalty. See example below.
     *
     * For example, if we want to merge the slices below into 3 replicas:
     *
     *                    [a, b)                          [b, c)               Total Effective Load
     *   pod-0  rawLoad=2.0, churnPenalty=0.1   rawLoad=3.0, churnPenalty=0.2        1000.0
     *   pod-1  rawLoad=2.0, churnPenalty=0.1                                        500.0
     *   pod-2                                  rawLoad=3.0, churnPenalty=0.1        400.0
     *   pod-3  rawLoad=2.0, churnPenalty=0.1                                        300.0
     *
     * The slice after merging will be:
     *
     *                     [a, c)
     *   pod-0       churnPenalty=0.2   (5.0 previous common load, max churn from previous)
     *   pod-2       churnPenalty=0.25  (3.0 previous common load, max configured churn 0.25)
     *   pod-3       churnPenalty=0.25  (3.0 previous common load, max configured churn 0.25)
     *
     * Note pod-3 is preferred over pod-1 since pod-3 has less total load than pod-1, despite that
     * they have the same previous common load.
     */
    @throws[IllegalStateException](
      "if replica counts are locked and `this`, its successor, and `numReplicas` differ"
    )
    def mergeWithSuccessor(numReplicas: Int): MutableSliceAssignment = {
      assertAttachedToOuterAssignment()
      iassert(
        slice.highExclusive.isFinite,
        s"last Slice in assignment cannot be merged with non-existent successor: $this"
      )
      val successorOpt: Option[MutableSliceAssignment] =
        mutableSliceAssignments.get(slice.highExclusive.asFinite)
      iassert(successorOpt.isDefined, "non-existent successor")
      val successor: MutableSliceAssignment = successorOpt.get
      if (replicaCountsLocked &&
        (this.numReplicas != numReplicas || successor.numReplicas != numReplicas)) {
        throw new IllegalStateException(
          s"Replica counts are locked: cannot merge $this and $successor into " +
          s"$numReplicas replicas."
        )
      }

      // Choosing the resources assigned to the slice after merging, using the strategy described
      // in the docs of this method.
      val thisAllocatedResources: Set[ResourceState] = this.allocatedResources()
      val successorAllocatedResources: Set[ResourceState] = successor.allocatedResources()
      val resourcesAfterMerge: Vector[ResourceState] =
        (thisAllocatedResources ++ successorAllocatedResources).toVector
          .filter { resource: ResourceState =>
            // Not considering unhealthy resources.
            !unhealthyResourceStates.contains(resource)
          }
          .sortBy { resource: ResourceState =>
            // Calculate the load on `resource` that has been previously assigned on `this.slice` or
            // `successor.slice`. This amount of load is considered "not being moved" after merging.
            var existingRawLoad: Double = 0
            if (thisAllocatedResources.contains(resource)) {
              existingRawLoad += this.rawLoadPerReplica
            }
            if (successorAllocatedResources.contains(resource)) {
              existingRawLoad += successor.rawLoadPerReplica
            }
            // If some resources have the same amount of unmoved load, prefer the ones with lower
            // effective heat.
            (-existingRawLoad, resource.effectiveHeatInternal)
          }
          .take(numReplicas)

      // Calculate the churn penalties for the resources, using the approach in the method comment,
      // and construct a sequence of resources and allocated replicas which can be converted to
      // a map later.
      val allocatedReplicasAfterMerging: Seq[(Squid, AllocatedReplica)] = resourcesAfterMerge.map {
        resourceState: ResourceState =>
          val resource: Squid = resourceState.resource
          val churnPenaltyRatio: Double =
            if (isAllocatedToResource(resource) &&
              successor.allocatedReplicasByResource
                .contains(resource)) {
              this
                .allocatedReplicasByResource(resource)
                .churnPenaltyRatio
                .max(successor.allocatedReplicasByResource(resource).churnPenaltyRatio)
            } else {
              churnConfig.maxPenaltyRatio
            }
          resource -> new AllocatedReplica(churnPenaltyRatio, resourceState)
      }

      // Construct the new mutable slice assignment after merging.
      val sliceAssignment = new MutableSliceAssignment(
        slice = Slice(this.slice.lowInclusive, successor.slice.highExclusive),
        rawLoad = this.rawLoad + successor.rawLoad,
        rawSize = this.rawSize + successor.rawSize,
        numReplicas = numReplicas,
        mutable.Map[Squid, AllocatedReplica](allocatedReplicasAfterMerging: _*)
      )

      // Remove the two slices being merged from the `mutableSliceAssignment` and maintain all the
      // data structures associated with them.
      this.removeFromAllResources()
      successor.removeFromAllResources()
      removeMutableSliceAssignment(this)
      removeMutableSliceAssignment(successor)

      addMutableSliceAssignment(sliceAssignment)
      sliceAssignment
    }

    /**
     * PRECONDITION: `this` must be attached to the outer MutableAssignment.
     * PRECONDITION: `newNumReplicas` must be positive.
     *
     * Adjusts the number of replicas of the current `slice` to `newNumReplicas`. If
     * `newNumReplicas` is less than the current number of replicas, some currently assigned
     * resources will be de-allocated to fit the new replica number. The resources with larger churn
     * penalty ratios will be de-allocated first. See the main class doc for why the eviction of
     * allocated resources is needed.
     *
     * Changing the number of replicas will change the per-replica load of the slice, and thus
     * change the load on its assigned resources, which will be automatically maintained by this
     * method.
     */
    @throws[IllegalStateException]("if replica counts are locked and `newNumReplicas` differs")
    def adjustReplicas(newNumReplicas: Int): Unit = {
      assertAttachedToOuterAssignment()
      iassert(newNumReplicas > 0, "newNumReplicas must be positive.")
      if (newNumReplicas == numReplicas) {
        return
      }
      if (replicaCountsLocked) {
        throw new IllegalStateException(
          s"Replica counts are locked: cannot adjust $this to $newNumReplicas replicas."
        )
      }

      // Maintain the change of load values on the assigned resources caused by the change of
      // replica number. This is done by removing the current slices from its assigned resources,
      // change the number of replicas, and adding the current slice back to the assigned
      // resources.
      //
      // In addition, in order to maintain the constraint that `allocatedReplicasByResource.size <=
      // numReplicas`, we remove the allocated replicas from `allocatedReplicasByResource`, some of
      // which will be added back later if we decide to maintain them.

      // Keeping track of the existing AllocatedReplicas, so we can add them back when needed. Note
      // that we need to keep the AllocatedReplicas rather than only the ResourceStates, as we want
      // to keep their churn penalty ratios unchanged.
      val existingAllocatedReplicas: Vector[AllocatedReplica] =
        allocatedReplicasByResource.values.toVector

      for (allocatedReplica: AllocatedReplica <- existingAllocatedReplicas) {
        // The old effective per-replica load from this slice will be removed from
        // `resourceState`.
        allocatedReplica.resourceState.removeSlice(this)
        allocatedReplicasByResource.remove(allocatedReplica.resourceState.resource)
      }

      val resourcesToMaintain: Vector[AllocatedReplica] = {
        if (newNumReplicas >= numReplicas) {
          existingAllocatedReplicas
        } else {
          existingAllocatedReplicas
            .sortBy { allocatedReplica: AllocatedReplica =>
              // We prefer to maintain resources with the least remaining churn penalties
              // (conversely, we prefer to de-allocate from resources which the highest remaining
              // churn penalties, which maximally reduces churn costs). For those with same churn
              // penalty ratios, we maintain the ones with less total effective load (conversely,
              // prefer to de-allocated from the hottest resources).
              (
                allocatedReplica.churnPenaltyRatio,
                // Note the current effective loads on the resources doesn't take `this` slice into
                // account, but that is fine as these effective load are only used to compare
                // resources with the same churn penalty ratios, so `this` slice should yield the
                // same amount of effective load on these resources.
                allocatedReplica.resourceState.getEffectiveLoad
              )
            }
            .take(newNumReplicas)
        }
      }

      MutableAssignment.this.numTotalSliceReplicas -= numReplicas
      MutableAssignment.this.numTotalSliceReplicas += newNumReplicas
      MutableAssignment.this.totalTargetSize += (newNumReplicas - numReplicas) * rawSize
      numReplicas = newNumReplicas

      // Add the resources to maintain back, and update them with the new load.
      for (allocatedReplica: AllocatedReplica <- resourcesToMaintain) {
        allocatedReplicasByResource(allocatedReplica.resourceState.resource) = allocatedReplica
        // The new effective per-replica load from this slice after updating the replica number
        // will be added to `resourceState`.
        allocatedReplica.resourceState.addSlice(this)
      }
    }

    /** Returns whether this slice is assigned to the given resource. */
    def isAllocatedToResource(resource: Squid): Boolean = {
      allocatedReplicasByResource.contains(resource)
    }

    override def toString: String = {
      s"MutableSliceAssignment(slice=$slice, numReplicas=$currentNumReplicas, " +
      s"allocatedResources=${allocatedReplicasByResource.size})"
    }

    /** Returns the set of [[ResourceState]]s currently assigned with this `slice`. */
    private def allocatedResources(): Set[ResourceState] =
      allocatedReplicasByResource.values.map((_: AllocatedReplica).resourceState).toSet

    /**
     * Removing the MutableSliceAssignment itself from its assigned [[ResourceState]]s and
     * maintains the updated loads.
     */
    private def removeFromAllResources(): Unit = {
      for (allocatedReplica: AllocatedReplica <- allocatedReplicasByResource.values) {
        allocatedReplica.resourceState.removeSlice(this)
      }
    }

    /**
     * Verifies the precondition that the current MutableSliceAssignment is attached to its outer
     * MutableAssignment instance. Used as safety guard when any API that will modify state is
     * called. E.g. this.adjustReplicas() cannot be called after a successful this.split() call
     * which removes the original MutableSliceAssignment from the MutableAssignment. When the
     * MutableSliceAssignment is not contained in the MutableAssignment (but still has back-refs to
     * the MutableAssignment and ResourceState), calling an API that mutates state can break
     * MutableAssignment's invariants.
     */
    private def assertAttachedToOuterAssignment(): Unit = {
      iassert(
        MutableAssignment.this.mutableSliceAssignments.get(slice.lowInclusive).contains(this),
        s"MutableSliceAssignment for slice $slice is removed from outer MutableAssignment. " +
        s"Its mutation APIs must not be called."
      )
    }
  }

  object MutableSliceAssignment {

    /**
     * Creates a new [[MutableSliceAssignment]] from an `existingSliceAssignment`, using the
     * ResourceStates from `resourceStatesBuilder`, or creating a new ResourceState and putting it
     * into the builder if any ResourceState for resources assigned on `existingSliceAssignment` is
     * not presented in the builder.
     */
    def createFromExisting(
        existingSliceAssignment: SliceAssignment,
        resourceStatesBuilder: mutable.Map[Squid, ResourceState]): MutableSliceAssignment = {
      val allocatedReplicasByResource = mutable.Map[Squid, AllocatedReplica]()
      for (resource: Squid <- existingSliceAssignment.resourcesSet) {
        val resourceState: ResourceState =
          resourceStatesBuilder.getOrElseUpdate(resource, { new ResourceState(resource) })
        val churnPenaltyRatio: Double =
          churnConfig.getPenaltyRatioForExistingAssignment(
            instant,
            existingSliceAssignment,
            resource
          )
        val allocatedReplica = new AllocatedReplica(churnPenaltyRatio, resourceState)
        allocatedReplicasByResource(resource) = allocatedReplica
      }
      val adjustedRawLoad: Double = adjustedLoadMap.getLoad(existingSliceAssignment.slice)
      val rawSize: Double = sizeOf(existingSliceAssignment.slice)
      new MutableSliceAssignment(
        existingSliceAssignment.slice,
        adjustedRawLoad,
        rawSize,
        numReplicas = allocatedReplicasByResource.size,
        allocatedReplicasByResource
      )
    }
  }

  /**
   * State maintained for each resource in the parent [[MutableSliceAssignment]].
   *
   * INVARIANTS:
   *
   * Load invariants, which are preserved by calling [[updateLoadAndSizeBy()]] whenever assigned
   * Slices are modified.
   *
   *  - The value of [[getEffectiveLoad]] must be equal to the sum of the loads returned by
   *    [[MutableSliceAssignment.effectiveLoadOnReplica]] for all Slices in [[getAssignedSlices]].
   *    Because of floating point arithmetic anomalies, this invariant is soft (and checked only in
   *    tests).
   *  - The value of [[getSize]] must be equal to the sum of [[MutableSliceAssignment.rawSize]] for
   *    all Slices in [[getAssignedSlices]] (also soft).
   *
   *  - If a Slice is in [[getAssignedSlices]], then its
   *    [[MutableSliceAssignment.allocatedReplicasByResource]] must contain this [[ResourceState]].
   *
   * Slice assignment invariants, which are preserved in [[MutableSliceAssignment]] by calling
   * [[addSlice()]] or [[removeSlice()]] when [[MutableSliceAssignment.allocateResource]]
   * [[MutableSliceAssignment.deallocateResource]] or [[MutableSliceAssignment.adjustReplicas]] is
   * called.
   */
  class ResourceState(val resource: Squid) {

    /** All Slices assigned to the current resource. */
    private val assignedSlices = mutable.HashSet.empty[MutableSliceAssignment]

    /**
     * Total effective load for the resource across all assigned Slices. Must be updated using
     * [[updateLoadAndSizeBy()]] whenever [[assignedSlices]] is modified.
     */
    private var effectiveLoad: Double = 0

    /**
     * Total size for the resource across all assigned Slices (each assigned replica contributes the
     * full size of its Slice). Must be updated using [[updateLoadAndSizeBy()]] whenever
     * [[assignedSlices]] is modified. Churn penalties do not apply to size.
     */
    private var size: Double = 0

    /**
     * Whether this resource was added to the current assignment (relative to the
     * [[baseAssignmentSliceMap]]).
     */
    val isNew: Boolean = !baseAssignmentAssignedResources.contains(resource)

    /** Returns the total effective load for the resource across all assigned Slices. */
    def getEffectiveLoad: Double = effectiveLoad

    /** Returns the total size for the resource across all assigned Slices. */
    def getSize: Double = size

    /**
     * Returns the effective heat of the resource: the heat (see [[MutableAssignment.heatOf]]) of
     * its effective load (see [[getEffectiveLoad]]) and its size (see [[getSize]]). This is
     * generally not the sum of the heats of the assigned Slice replicas.
     */
    @throws[IllegalStateException]("if replica counts have not been locked")
    def getEffectiveHeat: Double = heatOf(effectiveLoad, size)

    /**
     * PRECONDITION: `slice` is assigned to this resource.
     *
     * Returns the effective heat (see [[getEffectiveHeat]]) this resource would have if `slice`
     * were deallocated from it.
     */
    @throws[IllegalStateException]("if replica counts have not been locked")
    def effectiveHeatAfterRemoving(slice: MutableSliceAssignment): Double = {
      heatOf(effectiveLoad - slice.effectiveLoadOnReplica(resource), size - slice.rawSize)
    }

    /**
     * Returns the effective heat (see [[getEffectiveHeat]]) this resource would have if `slice`
     * were newly allocated to it (bearing [[MutableSliceAssignment.reassignmentLoadPerReplica]]).
     */
    @throws[IllegalStateException]("if replica counts have not been locked")
    def effectiveHeatAfterAdding(slice: MutableSliceAssignment): Double = {
      heatOf(effectiveLoad + slice.reassignmentLoadPerReplica, size + slice.rawSize)
    }

    /**
     * Gets all Slices assigned to the current resource.
     *
     * Note the returned iterator will be invalidated when the assigned slices of the resource
     * change.
     */
    def getAssignedSlices: Iterable[MutableSliceAssignment] = assignedSlices

    /**
     * Excludes this resource from consideration in load balancing so that it is no longer returned
     * by [[hottestResourceState]] or [[coldestResourceState]]. A resource should be excluded when
     * it should no longer be cooled or heated because:
     *
     *  - It is an overheated resource with only a single remaining Slice, and assigning that Slice
     *    to a different resource will only hurt load balancing since the target resource would then
     *    be at least as hot as the current resource, and there would be unnecessary load churn.
     *  - The more general case of the above: migrating _any_ Slice from the current overheated
     *    resource to the coldest resource would result in worse load balancing.
     *  - No resources in the assignment can/should be cooled further, and the current resource is
     *    already hot enough.
     */
    def exclude(): Unit = {
      resourceStatesByEffectiveHeat.remove(this)
    }

    /** Returns whether `slice` is assigned on this resource. */
    def isAssigned(slice: MutableSliceAssignment): Boolean = {
      assignedSlices.contains(slice)
    }

    override def toString: String = {
      s"ResourceState(resource=$resource, effectiveLoad=$effectiveLoad, size=$size, " +
      s"numAssignedSlices=${assignedSlices.size})"
    }

    /** Like [[getEffectiveHeat]], but available in both stages (heat is load in the load stage). */
    private[MutableAssignment] def effectiveHeatInternal: Double =
      heatOfInternal(effectiveLoad, size)

    /**
     * PRECONDITION: `this` is currently already tracked in the `sliceState`.
     *
     * Adds `sliceState` to [[assignedSlices]] and updates resource load and size.
     */
    private[MutableAssignment] def addSlice(sliceState: MutableSliceAssignment): Unit = {
      assignedSlices.add(sliceState)
      updateLoadAndSizeBy(sliceState.effectiveLoadOnReplica(resource), sliceState.rawSize)
    }

    /**
     * PRECONDITION: `this` is currently assigned to the `sliceState`.
     *
     * Removes `sliceState` from [[assignedSlices]] and updates resource load.
     */
    private[MutableAssignment] def removeSlice(sliceState: MutableSliceAssignment): Unit = {
      assignedSlices.remove(sliceState)
      updateLoadAndSizeBy(-sliceState.effectiveLoadOnReplica(resource), -sliceState.rawSize)
    }

    /**
     * Increments [[effectiveLoad]] by `loadDelta` and [[size]] by `sizeDelta`, and updates the
     * position of this resource in the (sorted by effective heat) [[resourceStatesByEffectiveHeat]]
     * set if the resource is tracked there.
     */
    private def updateLoadAndSizeBy(loadDelta: Double, sizeDelta: Double): Unit = {
      // Remove the resource from `resourceStatesByEffectiveHeat` before modifying load or size
      // (we'll add it back afterwards if it was there before).
      val isInResourceStates: Boolean = resourceStatesByEffectiveHeat.remove(this)

      // Ensure that the updated load value is non-negative. Even though Slices have non-negative
      // load, floating point arithmetic can result in negative values (e.g., you can construct an
      // example where x + y - x != y).
      effectiveLoad = (effectiveLoad + loadDelta).max(0.0)
      size = (size + sizeDelta).max(0.0)
      if (assignedSlices.isEmpty) {
        effectiveLoad = 0.0
        size = 0.0
      }
      if (isInResourceStates) {
        // If `this` was in `resourceStatesByEffectiveHeat`, add it back with the updated heat.
        resourceStatesByEffectiveHeat.add(this)
      }
    }

    object forTest {

      /**
       * Checks local invariants for this [[ResourceState]]. See class docs for a description of
       * these invariants.
       */
      def checkInvariants(): Unit = {
        // Note that invariants relating to `resourceStatesByEffectiveHeat` are checked in
        // `MutableAssignment.forTest.checkInvariants()`.

        // Check that `effectiveLoad` is equal to the sum of the loads for all Slices in
        // `assignedSlices`.
        var expectedEffectiveLoad: Double = 0
        var expectedSize: Double = 0
        for (sliceState: MutableSliceAssignment <- assignedSlices) {
          expectedSize += sliceState.rawSize
          iassert(
            sliceState.allocatedReplicasByResource(resource).resourceState ==
            ResourceState.this
          )
          expectedEffectiveLoad += sliceState.effectiveLoadOnReplica(resource)
        }
        iassert(
          // Tolerate a small float point error when comparing the effective loads.
          Math.abs(expectedEffectiveLoad - getEffectiveLoad) < 1e-5,
          s"$expectedEffectiveLoad != $getEffectiveLoad"
        )
        iassert(
          Math.abs(expectedSize - getSize) < 1e-5 * expectedSize.max(1.0),
          s"$expectedSize != $getSize"
        )
      }
    }
  }
}

private[assigner] object MutableAssignment {

  /** A metric by which a Slice can be split (see [[MutableSliceAssignment.split]]). */
  sealed trait Metric

  object Metric {

    /** The primary rate metric, measured by the load map. */
    case object Load extends Metric

    /** The primary gauge metric, measured by the size map. */
    case object Size extends Metric
  }

  /**
   * The limits used to normalize size when computing heat (see [[MutableAssignment.heatOf]]).
   * Normalizing converts size into load units, so that holding the maximum desired size counts as
   * just as full as carrying the maximum desired load.
   *
   * @param maxDesiredLoad the maximum desired load per resource. Positive.
   * @param maxDesiredSize the maximum desired size per resource. Positive.
   */
  private case class SizeLimit(maxDesiredLoad: Double, maxDesiredSize: Double) {
    // Both limits are kept, rather than their ratio, because the ratio can be too large for a
    // Double (see `normalize`).

    /**
     * Returns `size` in load units: `size` divided by `maxDesiredSize`, times `maxDesiredLoad`.
     * For example, with a maximum desired load of 40 QPS and a maximum desired size of 100 GB, a
     * size of 100 GB is load 40, and a size of 50 GB is load 20.
     */
    def normalize(size: Double): Double = {
      // Divide before multiplying. Computing `maxDesiredLoad / maxDesiredSize` first can overflow.
      // For example, with a maximum desired load of 1e200 and a maximum desired size of 1e-200,
      // that ratio is 1e400, which is too large for a Double and becomes infinity. Every non-zero
      // size would then normalize to infinity, and a zero size to NaN (zero times infinity).
      // Dividing first, a size of 1e-200 gives 1e-200 / 1e-200 = 1, and then 1 * 1e200 = 1e200.
      size / maxDesiredSize * maxDesiredLoad
    }
  }
}
