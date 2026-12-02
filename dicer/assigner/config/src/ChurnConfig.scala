package com.databricks.dicer.assigner.config

import java.time.Instant

import scala.concurrent.duration._

import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.dicer.common.{SliceAssignment, SubsliceAnnotation}
import com.databricks.dicer.external.HighSliceKey
import com.databricks.dicer.friend.Squid

/**
 * When a resource has been recently assigned to a Slice, the load balancing algorithm uses an
 * inflated load value for the Slice, which we refer to as the "effective" load, to reflect that
 * reassignments are not free. The effective load is equal to the actual load plus a churn penalty
 * that ramps linearly from [[maxPenaltyRatio]] to zero between the reassignment time and the
 * reassignment time plus [[duration]]. For example, if [[maxPenaltyRatio]] is 0.5 and
 * [[duration]] is 10 minutes, then the effective load is equal to the actual load plus 50%
 * at the time of the reassignment, dropping to the actual load +25% after 5 minutes, and the
 * actual load +0% after 10 minutes.
 *
 * The churn penalty heuristics serves two primary purposes:
 *
 *  - The inflated load accounts for some of the costs of loading state for a resource. The load
 *    balancing algorithm will be less likely to assign too many new keys or Slices to any one
 *    resource. For example, a resource that can in steady state handle 1000 QPS may struggle to
 *    serve that QPS while warming up state for all of those requests. With a 25% churn penalty,
 *    the load balancer will treat 800 "new" QPS as equivalent to 1000 "steady state" QPS.
 *  - By making keys more expensive to reassign, the churn penalty discourages constant
 *    refinements (and potential oscillations) of the assignment. For example, a given Slice is
 *    less likely to bounce between resources if there are small changes in relative load over
 *    time, because small improvements in load balancing are offset by the overhead imposed by the
 *    penalty.
 *
 * Because the churn penalty applies over a duration rather than just at the moment of
 * reassignment, the load balancing algorithm can account for increased load on a resource while
 * it is loading state for a newly assigned Slice. As a result, the load balancer will be less
 * likely to revise its decisions when called in rapid succession, e.g., in response to health
 * events in a rolling restart of the sharded service. It is important for this penalty to drop
 * over time however, as the penalty is also in some sense modeling future costs of loading state
 * for reassigned keys.
 *
 * @param maxPenaltyRatio Maximum churn penalty ratio that is applied at the moment a Slice is
 *                        reassigned.
 * @param duration        Duration over which the churn penalty is applied, and over which the
 *                        penalty ramps linearly to zero.
 * @throws IllegalArgumentException If `duration` is not positive.
 * @throws IllegalArgumentException If `maxPenaltyRatio` is negative.
 */
case class ChurnConfig @throws[IllegalArgumentException]()(
    maxPenaltyRatio: Double,
    duration: FiniteDuration) {

  require(duration > Duration.Zero, s"duration must be positive: $duration")
  require(maxPenaltyRatio >= 0.0, s"maxPenaltyRatio must be non-negative: $maxPenaltyRatio")

  /**
   * Gets the churn penalty to apply to an existing assigned Slice (which drops to zero after the
   * Slice has been assigned for [[duration]]). The churn penalty will be between 0 and
   * `maxPenaltyRatio`, inclusive.
   */
  def getPenaltyRatioForExistingAssignment(
      instant: Instant,
      sliceAssignment: SliceAssignment,
      resource: Squid): Double = {
    // Different subslices of the same Slice may have been assigned at different times. For
    // simplicity, we determine the maximum reassignment time of any subslice rather than trying
    // to guess at prorated penalties for each subslice. The penalty is thus the largest penalty
    // for any subslice.
    val maxReassignmentTime: Instant =
      ChurnConfig.getMaxReassignmentTime(sliceAssignment, resource)
    val timeSinceReassignment: FiniteDuration =
      (instant.toEpochMilli - maxReassignmentTime.toEpochMilli).millis
    if (timeSinceReassignment <= Duration.Zero) {
      // At the moment of the reassignment (or "before", because of clock disagreement), the
      // maximum penalty is used.
      maxPenaltyRatio
    } else if (timeSinceReassignment >= duration) {
      // After the ramp duration, there is no penalty.
      0.0
    } else {
      // After reassignment, the penalty ramps from [[maxPenaltyRatio]] to 0 over [[duration]].
      maxPenaltyRatio * (1.0 - (timeSinceReassignment.toNanos.toDouble / duration.toNanos))
    }
  }
}

object ChurnConfig {

  /** Default churn configuration. */
  val DEFAULT: ChurnConfig = ChurnConfig(maxPenaltyRatio = 0.25, duration = 2.minutes)

  /**
   * PRECONDITION: `sliceAssignment.resourcesSet` contains `resource`.
   *
   * Finds the maximum reassignment time for any subslice of the given Slice assignment. This is
   * used to determine the effective load for the Slice, since a churn penalty applies to recently
   * reassigned subslices.
   */
  @SuppressWarnings(
    Array("NonLocalReturn", "reason: TODO(<internal bug>): fix and remove suppression")
  )
  private[assigner] def getMaxReassignmentTime(
      sliceAssignment: SliceAssignment,
      resource: Squid): Instant = {
    iassert(sliceAssignment.resourcesSet.contains(resource))

    // Find the maximum reassignment time across the Slice assignment.
    var maxReassignmentTimeOpt: Option[Instant] = None
    var previousKey: HighSliceKey = sliceAssignment.slice.lowInclusive
    for (annotation: SubsliceAnnotation <- sliceAssignment.subsliceAnnotationsByResource
        .getOrElse(resource, Vector.empty)) {
      if (previousKey < annotation.subslice.lowInclusive) {
        // `SubsliceAnnotations` may not cover the full assignment. If there is a gap, the
        // reassignment time is derived from the generation of the Slice assignment, which must be
        // no earlier than the generation of any continuous subslice (see `SliceAssignment`
        // invariants).
        return sliceAssignment.generation.toTime
      }
      val reassignmentTime: Instant = annotation.generationToTime
      if (maxReassignmentTimeOpt.isEmpty
        || maxReassignmentTimeOpt.get.isBefore(reassignmentTime)) {
        maxReassignmentTimeOpt = Some(reassignmentTime)
      }
      previousKey = annotation.subslice.highExclusive
    }
    if (previousKey < sliceAssignment.slice.highExclusive) {
      // There's a gap at the end. See remarks above to understand why we return the Slice
      // generation in this case.
      return sliceAssignment.generation.toTime
    }
    iassert(
      maxReassignmentTimeOpt.isDefined,
      "Slice is not empty and there are no gaps so a reassignment time must exist."
    )
    maxReassignmentTimeOpt.get
  }
}
