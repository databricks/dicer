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
import com.databricks.dicer.assigner.AssignerMembershipStateMachine.{
  Action,
  Event,
  MembershipObservation,
  MembershipReadState,
  SelfRowState
}
import com.databricks.dicer.assigner.EtcdAssignerMembershipStore.AssignerMembershipSnapshot
import com.databricks.dicer.common.Incarnation

/**
 * The state machine responsible for scheduling membership writes for `selfAssignerInfo`, choosing
 * versions and reconciling OCC responses. It also schedules reads of the membership namespace.
 *
 * Writes are scheduled at intervals of `writeInterval`, and the next write is due `writeInterval`
 * after the preceding result. There is at most one write in flight. Failures inform subsequent
 * scheduled writes; they never cause an immediate retry.
 *
 * Reads start immediately, with subsequent reads due `readInterval` after the preceding result.
 * There is at most one read in flight, independent of writes. The first successful read publishes
 * the membership identities. Later reads publish only when a newer revision changes that set.
 * Snapshot revisions must belong to the same store history.
 *
 * Versions use `storeIncarnation` and timestamp-like low bits. A newer observed incarnation
 * stops any future writes from succeeding.
 *
 * A termination notice stops all future writes. A write in flight when the notice arrives still
 * completes, but no other write follows it.
 *
 * @throws IllegalArgumentException if any interval is not positive.
 */
class AssignerMembershipStateMachine @throws[IllegalArgumentException]()(
    selfAssignerInfo: AssignerInfo,
    storeIncarnation: Incarnation,
    writeInterval: FiniteDuration,
    readInterval: FiniteDuration)
    extends StateMachine[Event, Action] {
  require(writeInterval > Duration.Zero, "Membership write interval must be positive")
  require(readInterval > Duration.Zero, "Membership read interval must be positive")

  /** Logs storage errors and conditions that stop membership writes. */
  private val logger = PrefixLogger.create(getClass, "dicer-assigner-membership")

  /**
   * Local row knowledge used as the predecessor for writes. This may be updated either from
   * successful writes or reads.
   */
  private var selfRowState: SelfRowState = SelfRowState.Unknown

  /**
   * Highest observed value among membership row versions and the membership namespace's
   * watermark. The watermark is shared across assigners and can exceed every row version.
   * Bounds creations and incarnation checks.
   */
  private var highestObservedVersion: Version = Version.MIN

  /**
   * The revision number and map of assigner identities to their versions from the last read.
   * We also record the first observation time for each assigner's given version. None until
   * the first successful read.
   */
  private var membershipReadStateOpt: Option[MembershipReadState] = None

  /** Next write deadline; MAX means the last issued write is awaiting its response. */
  private var nextWriteTime: TickerTime = TickerTime.MIN

  /** Next read deadline; MAX means the last issued read is awaiting its response. */
  private var nextReadTime: TickerTime = TickerTime.MIN

  /** Whether the assigner has received a termination notice, after which it issues no writes. */
  private var isTerminating: Boolean = false

  override def onAdvance(tickerTime: TickerTime, instant: Instant): StateMachineOutput[Action] = {
    onAdvanceInternal(tickerTime, instant, new StateMachineOutput.Builder[Action])
  }

  override def onEvent(
      tickerTime: TickerTime,
      instant: Instant,
      event: Event): StateMachineOutput[Action] = {
    val output = new StateMachineOutput.Builder[Action]
    event match {
      case Event.WriteResponse(version: Version, result: Try[EtcdWriteResponse]) =>
        // We've received a response to the previous write. Update the next write time and handle
        // the response.
        nextWriteTime = tickerTime + writeInterval
        handleWriteResponse(version, result)
      case Event.ReadResponse(result: Try[AssignerMembershipSnapshot]) =>
        // We've received a response to the previous read. Update the next read time and handle
        // the response.
        nextReadTime = tickerTime + readInterval
        handleReadResponse(instant, result, output)
      case Event.TerminationNoticeReceived =>
        // No write wakeup is requested, so the driver cancels any pending write wakeup.
        if (!isTerminating) {
          logger.info("Termination notice received; stopping membership writes.")
          isTerminating = true
        }
    }
    onAdvanceInternal(tickerTime, instant, output)
  }

  /** Appends any due membership writes and reads and requests the next eligible wakeup. */
  private def onAdvanceInternal(
      tickerTime: TickerTime,
      instant: Instant,
      output: StateMachineOutput.Builder[Action]): StateMachineOutput[Action] = {
    // Check if it is time to write the membership for this assigner.
    maybeHeartbeat(tickerTime, instant, output)
    if (mayWrite()) {
      output.ensureAdvanceBy(nextWriteTime)
    }

    // Initiate a read if it is time.
    if (tickerTime >= nextReadTime) {
      nextReadTime = TickerTime.MAX
      output.appendAction(Action.Read)
    } else {
      output.ensureAdvanceBy(nextReadTime)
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
  private def maybeHeartbeat(
      tickerTime: TickerTime,
      instant: Instant,
      output: StateMachineOutput.Builder[Action]): Unit = {
    if (mayWrite() && tickerTime >= nextWriteTime) {
      val previousVersionOpt: Option[Version] = selfRowState.previousVersionOpt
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
      case Success(EtcdWriteResponse.Committed(watermarkOpt: Option[Version])) =>
        // We successfully wrote the membership for this assigner. We now know exactly what the
        // previous version was. In the case of successful key creations, we also know the
        // watermark.
        recordSelfRowVersion(version)
        recordObservedVersion(version)
        watermarkOpt.foreach(recordObservedVersion)
      case Success(EtcdWriteResponse.OccFailure(state: KeyState)) =>
        state match {
          case KeyState.Present(currentVersion: Version, watermark: Version) =>
            // An OCC failure with KeyState.Present indicates that the key was present in the
            // store, but the version we wrote was incorrect. We previously created or updated the
            // row, but lost the response, as each key is only written to by the assigner that owns
            // it. Our next write should retry with better knowledge of this version and watermark.
            recordSelfRowVersion(currentVersion)
            recordObservedVersion(watermark)
          case KeyState.Absent(watermark: Version) =>
            // The row has been deleted. We need to request a creation on our next write.
            recordSelfRowAbsence(watermark)
            recordObservedVersion(watermark)
        }
      case Failure(exception: Throwable) =>
        // The write may or may not have committed. We retain the predecessor and do not update
        // any internal state, instead waiting for future successful store operations to do so.
        val status: Status = StatusUtils.convertExceptionToStatus(exception)
        logger.warn(status, every = 10.seconds)
    }
  }

  /** Retains observations at newer revisions and publishes changes to the set of identities. */
  private def handleReadResponse(
      instant: Instant,
      result: Try[AssignerMembershipSnapshot],
      output: StateMachineOutput.Builder[Action]): Unit = {
    result match {
      case Success(snapshot: AssignerMembershipSnapshot) =>
        // etcd revisions start at 1, so the first successful read always advances past 0.
        val previousRevision: Long =
          membershipReadStateOpt.map((_: MembershipReadState).revision).getOrElse(0L)
        if (snapshot.revision > previousRevision) {
          val previousMemberships: Map[AssignerInfo, MembershipObservation] =
            membershipReadStateOpt.map((_: MembershipReadState).memberships).getOrElse(Map.empty)
          // Repeated observations of an unchanged version must not reset its age. Rebuilding the
          // map also discards observations for rows that have disappeared from the namespace.
          val memberships: Map[AssignerInfo, MembershipObservation] = snapshot.memberships.map {
            entry: (AssignerInfo, Version) =>
              val (assignerInfo, version): (AssignerInfo, Version) = entry
              val observation: MembershipObservation = previousMemberships.get(assignerInfo) match {
                case Some(previous: MembershipObservation) if previous.version == version =>
                  previous
                case _ => MembershipObservation(version, instant)
              }
              assignerInfo -> observation
          }

          // Publish the first successful read, even if the namespace is currently empty.
          val assigners: Set[AssignerInfo] = snapshot.memberships.keySet
          if (membershipReadStateOpt.isEmpty || previousMemberships.keySet != assigners) {
            output.appendAction(Action.PublishMembership(assigners))
          }

          // Update our internal state with the results from the new read.
          membershipReadStateOpt = Some(MembershipReadState(snapshot.revision, memberships))
          snapshot.memberships.get(selfAssignerInfo).foreach(recordSelfRowVersion)
          snapshot.memberships.values.foreach(recordObservedVersion)
        }
      case Failure(exception: Throwable) =>
        val status: Status = StatusUtils.convertExceptionToStatus(exception)
        logger.warn(status, every = 10.seconds)
    }
  }

  /**
   * Records the version of our row as the next write's predecessor only if it exceeds any
   * previously observed versions or absence watermarks.
   */
  private def recordSelfRowVersion(version: Version): Unit = {
    val acceptVersion: Boolean = selfRowState match {
      case SelfRowState.Unknown => true
      case SelfRowState.Present(previousVersion: Version) => version > previousVersion
      case SelfRowState.Absent(watermark: Version) => version > watermark
    }
    if (acceptVersion) {
      selfRowState = SelfRowState.Present(version)
    }
  }

  /**
   * Our row has been deleted at the given watermark. Record it if this watermark is newer than
   * previously observed versions or watermarks.
   */
  private def recordSelfRowAbsence(watermark: Version): Unit = {
    val acceptAbsence: Boolean = selfRowState match {
      case SelfRowState.Unknown => true
      case SelfRowState.Present(version: Version) => version <= watermark
      case SelfRowState.Absent(previousWatermark: Version) => previousWatermark < watermark
    }
    if (acceptAbsence) {
      selfRowState = SelfRowState.Absent(watermark)
    }
  }

  /** Retains the highest observed version for creation bounds and incarnation checks. */
  private def recordObservedVersion(version: Version): Unit = {
    if (version.highBits > highestObservedVersion.highBits) {
      // The first time we observe a newer incarnation, we log it.
      logger.warn(s"Newer membership store incarnation observed: ${version.highBits}")
    }
    highestObservedVersion = Ordering.ordered[Version].max(highestObservedVersion, version)
  }
}

/** Events and effects for periodic membership reads and writes. */
object AssignerMembershipStateMachine {

  /** A row's version and the local time when that version was first read. */
  private case class MembershipObservation(version: Version, firstObservedAt: Instant)

  /**
   * A read's etcd revisions and the assigner rows observed at that revision. Each row
   * contains its assigner info, version, and the first time we observed that version.
   */
  private case class MembershipReadState(
      revision: Long,
      memberships: Map[AssignerInfo, MembershipObservation])

  /** Knowledge used to choose the local row's next write predecessor. */
  private sealed trait SelfRowState {

    /** Expected predecessor of the local assigner row; None requests creation. */
    def previousVersionOpt: Option[Version]
  }

  private object SelfRowState {

    /** No row state has been established; the next write attempts creation. */
    case object Unknown extends SelfRowState {
      override def previousVersionOpt: Option[Version] = None
    }

    /** The next write conditions on this known row version. */
    case class Present(version: Version) extends SelfRowState {
      override def previousVersionOpt: Option[Version] = Some(version)
    }

    /**
     * The next write attempts creation; any updates to the self row state must exceed this
     * watermark.
     */
    case class Absent(watermark: Version) extends SelfRowState {
      override def previousVersionOpt: Option[Version] = None
    }
  }

  /** Storage outcomes and termination notices delivered by the driver. */
  sealed trait Event
  object Event {

    /** Completes the outstanding write attempt identified by `version`. */
    case class WriteResponse(version: Version, result: Try[EtcdWriteResponse]) extends Event

    /** Completes the outstanding namespace read, including decoding failures. */
    case class ReadResponse(result: Try[AssignerMembershipSnapshot]) extends Event

    /** This assigner's pod has received a termination notice; no further writes are issued. */
    case object TerminationNoticeReceived extends Event
  }

  /** Effects performed by the driver. */
  sealed trait Action
  object Action {

    /** Publishes the membership identities from an accepted read to the driver's watch cell. */
    case class PublishMembership(assigners: Set[AssignerInfo]) extends Action

    /** Reads the whole membership namespace and delivers its outcome as Event.ReadResponse. */
    case object Read extends Action

    /** Performs exactly one store write and delivers its outcome as Event.WriteResponse. */
    case class Write(
        assignerInfo: AssignerInfo,
        version: Version,
        previousVersionOpt: Option[Version])
        extends Action
  }
}
