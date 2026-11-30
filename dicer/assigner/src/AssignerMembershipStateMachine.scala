package com.databricks.dicer.assigner

import java.time.Instant

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}

import io.grpc.Status

import com.databricks.caching.util.EtcdClient.{Version, WriteResponse => EtcdWriteResponse}
import com.databricks.caching.util.EtcdClient.WriteResponse.KeyState
import com.databricks.caching.util.{
  CachingErrorCode,
  PrefixLogger,
  Severity,
  StateMachine,
  StateMachineOutput,
  StatusUtils,
  TickerTime
}
import com.databricks.dicer.assigner.AssignerMembershipStateMachine.{Action, Event}
import com.databricks.dicer.common.Incarnation

/**
 * The state machine responsible for scheduling membership writes for `selfAssignerInfo`, choosing
 * versions and reconciling OCC responses.
 *
 * Writes are scheduled at intervals of `writeInterval`, and the next write is due `writeInterval`
 * after the preceding result. There is at most one write in flight. Failures inform subsequent
 * scheduled writes; they never cause an immediate retry.
 *
 * Versions use `storeIncarnation` and timestamp-like low bits. A newer observed incarnation
 * stops any future writes from succeeding.
 *
 * A termination notice stops all future writes. A write in flight when the notice arrives still
 * completes, but no other write follows it.
 *
 * @throws IllegalArgumentException if `writeInterval` is not positive.
 */
class AssignerMembershipStateMachine @throws[IllegalArgumentException]()(
    selfAssignerInfo: AssignerInfo,
    storeIncarnation: Incarnation,
    writeInterval: FiniteDuration)
    extends StateMachine[Event, Action] {
  require(writeInterval > Duration.Zero, "Membership write interval must be positive")

  /** Logs storage errors and conditions that stop membership writes. */
  private val logger = PrefixLogger.create(getClass, "dicer-assigner-membership")

  /** Expected predecessor of the local assigner row; None requests creation. */
  private var previousVersionOpt: Option[Version] = None

  /**
   * Highest observed value among this assigner's row versions and the membership namespace's
   * watermark. The watermark is shared across assigners and can exceed every row version.
   * Bounds creations and incarnation checks.
   */
  private var highestObservedVersion: Version = Version.MIN

  /** Next write deadline; MAX means the last issued write is awaiting its response. */
  private var nextWriteTime: TickerTime = TickerTime.MIN

  /** Whether the assigner has received a termination notice, after which it issues no writes. */
  private var isTerminating: Boolean = false

  override def onAdvance(tickerTime: TickerTime, instant: Instant): StateMachineOutput[Action] = {
    val output = new StateMachineOutput.Builder[Action]

    // Check if it is time to write the membership for this assigner.
    attemptWrite(tickerTime, instant, output)

    // Build the output and return it.
    output.build()
  }

  override def onEvent(
      tickerTime: TickerTime,
      instant: Instant,
      event: Event): StateMachineOutput[Action] = {
    val output = new StateMachineOutput.Builder[Action]
    event match {
      case Event.WriteResponse(version, result) =>
        // We've received a response to the previous write. Update the next write time and handle
        // the response.
        nextWriteTime = tickerTime + writeInterval
        handleWriteResponse(version, result)
        if (mayWrite()) {
          // We check for this after handling the response, since the response may have updated the
          // highest observed version.
          output.ensureAdvanceBy(nextWriteTime)
        }

      case Event.TerminationNoticeReceived =>
        // No wakeup is requested, so the driver cancels any pending one.
        if (!isTerminating) {
          logger.info("Termination notice received; stopping membership writes.")
          isTerminating = true
        }
    }
    output.build()
  }

  /**
   * Attempts to write the membership for this assigner. Write attempts are not initiated when:
   * - The assigner has received a termination notice.
   * - The store's highest observed incarnation is greater than the local assigner's.
   * - The time for the next write is not yet due. If an outstanding write exists, the time for the
   *   next write is `TickerTime.MAX`, so we would never initiate overlapping writes.
   */
  private def attemptWrite(
      tickerTime: TickerTime,
      instant: Instant,
      output: StateMachineOutput.Builder[Action]): Unit = {
    if (mayWrite()) {
      if (tickerTime >= nextWriteTime) {
        // In the case of creations, the lower bound is the highest observed version, which is our
        // best estimate of the watermark, which creation versions need to be higher than. In the
        // case of updates, the lower bound is the previous version of the row. Note that this
        // lower bound is exclusive -- any version that we write must be strictly greater than this
        // value.
        val lowerBound: Version = previousVersionOpt.getOrElse(highestObservedVersion)
        // When writing at a higher incarnation, the exclusive lower bound becomes
        // Version(storeIncarnation.value, 0L): the old incarnation's low bits do not constrain us.
        // The write version below still prefers timestamp-like low bits.
        val lowBits: Long =
          if (lowerBound.highBits == storeIncarnation.value) lowerBound.lowBits.value else 0L
        if (lowBits == Long.MaxValue) {
          // All versions at the current incarnation have been exhausted. We should not let
          // lowBits overflow, so we log this error and alert on it.
          nextWriteTime = tickerTime + writeInterval
          logger.alert(
            Severity.CRITICAL,
            CachingErrorCode.ASSIGNER_MEMBERSHIP_VERSIONS_EXHAUSTED,
            "Membership versions exhausted; cannot write in the current store incarnation"
          )
        } else {
          // We have a valid version to write. We prefer a loosely timestamped version for
          // debugging purposes, but we ensure that it is strictly greater than the lower bound.
          val version: Version =
            Version(storeIncarnation.value, math.max(instant.toEpochMilli, lowBits + 1))

          // Set TickerTime.MAX to indicate that we have an outstanding write and invoke the Write
          // action.
          nextWriteTime = TickerTime.MAX
          output.appendAction(Action.Write(selfAssignerInfo, version, previousVersionOpt))
        }
      }
      output.ensureAdvanceBy(nextWriteTime)
    }
  }

  /**
   * Returns whether future writes are allowed: the assigner has not received a termination notice,
   * and no newer store incarnation has been observed.
   */
  private def mayWrite(): Boolean =
    !isTerminating && highestObservedVersion.highBits <= storeIncarnation.value

  /**
   * Incorporates committed or observed row state into the state machine, so that future store
   * operations use this information.
   */
  private def handleWriteResponse(version: Version, result: Try[EtcdWriteResponse]): Unit = {
    result match {
      case Success(EtcdWriteResponse.Committed(watermarkOpt)) =>
        // We successfully wrote the membership for this assigner. We now know exactly what the
        // previous version was. In the case of successful key creations, we also know the
        // watermark.
        previousVersionOpt = Some(version)
        recordObservedVersions(version)
        watermarkOpt.foreach(recordObservedVersions)
      case Success(EtcdWriteResponse.OccFailure(state)) =>
        state match {
          case KeyState.Present(currentVersion, watermark) =>
            // An OCC failure with KeyState.Present indicates that the key was present in the
            // store, but the version we wrote was incorrect. We previously created or updated the
            // row, but lost the response, as each key is only written to by the assigner that owns
            // it. Our next write should retry with better knowledge of this version and watermark.
            previousVersionOpt = Some(currentVersion)
            recordObservedVersions(watermark)
          case KeyState.Absent(watermark) =>
            // The row has been deleted. We need to request a creation on our next write.
            previousVersionOpt = None
            recordObservedVersions(watermark)
        }
      case Failure(exception) =>
        // The write may or may not have committed. We retain the predecessor and do not update
        // any internal state, instead waiting for future successful store operations to do so.
        val status: Status = StatusUtils.convertExceptionToStatus(exception)
        logger.warn(status, every = 10.seconds)
    }
  }

  /** Retains the highest observed version for creation bounds and incarnation checks. */
  private def recordObservedVersions(version: Version): Unit = {
    if (version.highBits > highestObservedVersion.highBits) {
      // The first time we observe a newer incarnation, we log it.
      logger.warn(s"Newer membership store incarnation observed: ${version.highBits}")
    }
    highestObservedVersion = Ordering.ordered[Version].max(highestObservedVersion, version)
  }
}

/** Events and effects for periodic membership writes. */
object AssignerMembershipStateMachine {

  /** Storage outcomes and termination notices delivered by the driver. */
  sealed trait Event
  object Event {

    /** Completes the outstanding write attempt identified by `version`. */
    case class WriteResponse(version: Version, result: Try[EtcdWriteResponse]) extends Event

    /** This assigner's pod has received a termination notice; no further writes are issued. */
    case object TerminationNoticeReceived extends Event
  }

  /** Effects performed by the driver. */
  sealed trait Action
  object Action {

    /** Performs exactly one store write and delivers its outcome as Event.WriteResponse. */
    case class Write(
        assignerInfo: AssignerInfo,
        version: Version,
        previousVersionOpt: Option[Version])
        extends Action
  }
}
