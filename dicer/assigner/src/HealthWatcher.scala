package com.databricks.dicer.assigner

import java.time.Instant
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.duration._
import com.databricks.caching.util.AsciiTable.Header
import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.caching.util.{
  AsciiTable,
  CachingErrorCode,
  IntrusiveMinHeap,
  IntrusiveMinHeapElement,
  PrefixLogger,
  StateMachine,
  StateMachineOutput,
  TickerTime
}
import com.databricks.dicer.assigner.HealthWatcher.Event.AssignmentSyncObserved
import com.databricks.dicer.assigner.HealthWatcher.Event.AssignmentSyncObserved.{
  AssignmentObserved,
  GenerationObserved
}
import com.databricks.dicer.assigner.HealthWatcher.{
  DriverAction,
  Event,
  HealthSignal,
  HealthStatus,
  ResourceHealth,
  State,
  StaticConfig,
  isReliableSource
}
import com.databricks.dicer.assigner.config.InternalTargetConfig.HealthWatcherTargetConfig
import com.databricks.dicer.assigner.TargetMetrics.AssignmentDistributionSource
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.databricks.dicer.assigner.conf.HealthConf
import com.databricks.dicer.common.{Assignment, Generation, SliceletState}
import com.databricks.dicer.external.Target
import com.databricks.dicer.friend.Squid

/**
 * The health watcher is a state machine which tracks the health status of resources based on
 * various environmental signals and informs the caller of the current set of healthy resources
 * whenever they change.
 *
 * Upon being supplied with an event or advancement, the health watcher will inform the caller about
 * a health report (see [[DriverAction]]) of currently tracked resources if there's any change
 * (resource status transition, resource removed, resource added) caused by the event. The caller
 * will also be told the next time when there will be a change of resource status, and the caller is
 * expected to query the health watcher again no later than that time so it can promptly observe any
 * resource status change. The HealthWatcher is implemented as a state machine so that it can easily
 * compose with its parent state machine, AssignmentGenerator, and is effectively driven by the
 * AssignmentGeneratorDriver. See [[StateMachine]] documentation for additional background on the
 * driver/state machine pattern.
 *
 * Initial health delay: Typically when the health watcher is informed about a resource in Running
 * state (by [[Event.SliceletStateFromSlicelet]]), the resource will be incorporated in the health
 * report immediately. However during an initial delay of
 * [[HealthWatcher.StaticConfig.initialHealthReportDelayPeriod]] after the health watcher is
 * started, it will just silently track the resources without generating any health report. A health
 * report containing all resources tracked during this time will be generated upon the initial
 * health delay period is passed. This is because in practice when an assigner has just started, we
 * would like to collect a sufficient set of resources before generating the first assignment.
 *
 * Health bootstrap: Since the initial health delay introduces a period of unavailability for
 * generating new assignments, the delay can be short circuited by bootstrapping health information
 * from recent assignments, which works as follows: The health watcher should be kept informed about
 * the assignment sync events, and it will keep track of the highest assignment it learns as a
 * potential candidate whose assigned resources can be used to bootstrap health information. In
 * order to decide whether the assignments are fresh enough (i.e. do not contain resources no longer
 * living), the health watcher also observes and tracks the highest assignment generation sync-ed
 * from "reliable" sources during the initial health delay. If it finds the latest assignment's
 * generation is no older than the highest generation sync-ed from reliable sources, the health
 * delay will be immediately bypassed, and the resources assigned in the latest assignment will be
 * incorporated into the first health report (of course, among with other resources observed by
 * [[Event.SliceletStateFromSlicelet]]). Here "reliable" means that we believe the source is highly
 * likely to know an assignment fresh enough such that it doesn't contain any dead resources, so
 * that the initial health report (and initial assignment) will not be polluted by the stale
 * resources. Intuitively, if we know an assignment generation from a reliable source, we can safely
 * assume assignments with even higher generations are also reliable and fresh (or even fresher), so
 * the health watcher will actually incorporate the assigned resources with the highest generation
 * it observes when bootstrapping the health.
 *
 * Currently we only consider slicelets as reliable sources of assignment, as slicelets are
 * frequently synchronizing assignments with both clerks and assigners so there's a high chance that
 * they know assignments fresh enough. Other sources, e.g. assignments from an in-memory store, are
 * not always a reliable source. For example, when a preferred assigner using in-memory store
 * becomes a stand-by assigner, the assignment in its in-memory store will remain. And if this
 * assigner becomes preferred again after a long time, the assignment from its in-memory store can
 * be rather stale.
 *
 * TODO(<internal bug>): Distinguish [[AssignmentDistributionSource.Store]] with in-memory store and etcd
 *                  store, and mark assignments from etcd store as "reliable". Or we can completely
 *                  delete initial health delay process after etcd store is living everywhere.
 *
 * Not thread-safe. In practice, access is protected by the [[AssignmentGeneratorDriver]]'s sec.
 */
object HealthWatcher {

  /**
   * REQUIRES: `initialHealthReportDelayPeriod` is positive
   * REQUIRES: `unhealthyTimeoutPeriod` is positive
   * REQUIRES: `terminatingTimeoutPeriod` is positive
   * REQUIRES: `notReadyTimeoutPeriod` is positive
   *
   * Static configuration (i.e., based on DbConf; does not vary per target) for the HealthWatcher.
   * Per-target configuration is in [[HealthWatcherTargetConfig]].
   *
   * @param initialHealthReportDelayPeriod the delay before the first health report is emitted.
   *                                       Note that in the absence of observing an initial set
   *                                       of assigned resources with which to bootstrap health
   *                                       status, this delay is used to ensure the watcher has
   *                                       collected sufficient signals before emitting its first
   *                                       health report.
   *                                       TODO(<internal bug>): When Dicer has an authoritative
   *                                       assignment store, this timer-based initial delay period
   *                                       can be removed, since the watcher can always learn a
   *                                       recent assignment state (at least no staler than its
   *                                       start time), most importantly including the case of "no
   *                                       assignment". Without an authoritative store, the initial
   *                                       delay must be preserved, since the watcher cannot
   *                                       distinguish between "no assignment" and "no assignment
   *                                       yet observed".
   * @param unhealthyTimeoutPeriod   when a heartbeat is not received from a resource within this
   *                                 period, it is assumed to be unhealthy.
   * @param terminatingTimeoutPeriod we remove the HealthStatus for a pod in Terminating state after
   *                                 this period, since the pod is no longer active. See the
   *                                 documentation [[HealthConf.terminatingTimeoutPeriod]] for more
   *                                 details.
   * @param notReadyTimeoutPeriod    flapping protection timeout for the NotReady state. A resource
   *                                 in NotReady will not be allowed to transition to Running until
   *                                 it has not received a NotReady heartbeat for at least this
   *                                 duration; each NOT_READY heartbeat while in NotReady status
   *                                 resets this timer.
   */
  case class StaticConfig(
      initialHealthReportDelayPeriod: FiniteDuration,
      unhealthyTimeoutPeriod: FiniteDuration,
      terminatingTimeoutPeriod: FiniteDuration,
      notReadyTimeoutPeriod: FiniteDuration) {
    require(initialHealthReportDelayPeriod > Duration.Zero)
    require(unhealthyTimeoutPeriod > Duration.Zero)
    require(terminatingTimeoutPeriod > Duration.Zero)
    require(notReadyTimeoutPeriod > Duration.Zero)
  }

  /** Input events to the health watcher state machine. */
  sealed trait Event
  object Event {

    /**
     * Informs the health watcher of a state update from a Slicelet. Slicelet state updates include
     * the Slicelet's full Squid.
     */
    case class SliceletStateFromSlicelet(resource: Squid, sliceletState: SliceletState)
        extends Event

    /**
     * Informs the health watcher of the full set of resource UUIDs that the cluster manager
     * (Kubernetes) reports as terminating. Each event replaces the set from the previous event.
     */
    case class InformClusterManagerResources(terminatingUuids: Set[UUID]) extends Event

    /**
     * Informs the health watcher that we've observed an assignment synchronization. The
     * synchronization may or may not contain a newer assignment than the assigner's knowledge
     * (see [[AssignmentObserved]], see [[GenerationObserved]]), but the health watcher should be
     * always informed about the event.
     */
    sealed trait AssignmentSyncObserved extends Event {

      /** Source of the assignment synchronization. */
      def source: AssignmentDistributionSource

      /** Generation known by the assignment synchronization. */
      def generation: Generation
    }

    object AssignmentSyncObserved {

      /**
       * Informs the health watcher about an observed assignment synchronization, where we don't
       * recover a newer assignment but only know that `generation` is known by `source`.
       */
      case class GenerationObserved(
          override val source: AssignmentDistributionSource,
          override val generation: Generation)
          extends AssignmentSyncObserved

      /** Informs the health watcher that an `assignment` is synchronized from `source`. */
      case class AssignmentObserved(
          override val source: AssignmentDistributionSource,
          assignment: Assignment)
          extends AssignmentSyncObserved {
        override def generation: Generation = assignment.generation
      }
    }
  }

  /**
   * Actions the health watcher state machine requests from the driver in response to incoming
   * signals or the passage of time.
   */
  sealed trait DriverAction
  object DriverAction {

    /**
     * Informs the driver of the current set of assignable resources and the number of resources
     * that have crashed since the last report.
     *
     * Because health reports may be delayed or dropped, consumers of health reports cannot
     * reliably compute [[newlyCrashedCount]] by diffing consecutive health reports. Thus we
     * compute the number of crashed resources in the [[HealthWatcher]].
     *
     * @param healthy       the current set of [[Squid]]s with health status computed as `Running`,
     *                      eligible for assignment.
     * @param newlyCrashedCount the number of [[Squid]]s that were healthy in the previous report
     *                          but whose heartbeat has since expired.
     */
    case class HealthReportReady(healthy: Set[Squid], newlyCrashedCount: Int) extends DriverAction
  }

  /** Factory methods for [[StaticConfig]]. */
  object StaticConfig {

    /** Creates a [[StaticConfig]] derived from [[HealthConf]]. */
    def fromConf(conf: HealthConf): StaticConfig = {
      StaticConfig(
        conf.initialHealthReportDelayPeriod,
        conf.unhealthyTimeoutPeriod,
        conf.terminatingTimeoutPeriod,
        conf.notReadyTimeoutPeriod
      )
    }
  }

  /**
   * An input health signal about a resource.
   */
  private sealed trait HealthSignal
  private object HealthSignal {

    /** Indicates that the resource incarnation is in `sliceletState`. */
    case class ResourceIncarnationState(sliceletState: SliceletState) extends HealthSignal

    /** Indicates that the entire resource is being deleted, including all of its incarnations. */
    case object ResourceTerminating extends HealthSignal
  }

  /**
   * The health status of a resource, as computed by the [[HealthWatcher]].
   *
   * [[NotReady]] embeds the flapping-protection timeout; all other states are singletons.
   */
  private sealed trait HealthStatus {

    /** Canonical name used for metrics labels and logging. */
    def statusName: String

    /** Returns true if the status kinds match, ignoring [[NotReady.lastReportTime]]. */
    final def sameKind(other: HealthStatus): Boolean = (this, other) match {
      case (_: HealthStatus.NotReady, _: HealthStatus.NotReady) => true
      case _ => this == other
    }

  }

  private object HealthStatus {

    /**
     * Assigner-computed state for a brand-new resource whose first heartbeat was NOT_READY.
     * Unlike [[NotReady]], Starting carries no flapping protection timer: a RUNNING heartbeat
     * from a Starting resource transitions it immediately to Running.
     */
    case object Starting extends HealthStatus {
      override def statusName: String = "Starting"
    }

    /**
     * NotReady status, with flapping protection timeout. Use [[sameKind]] to compare statuses
     * while ignoring `lastReportTime`.
     *
     * @param lastReportTime The time at which the resource last reported a NotReady heartbeat.
     */
    case class NotReady(lastReportTime: TickerTime) extends HealthStatus {
      override def statusName: String = "NotReady"
    }

    /** The resource is up and capable of doing work. */
    case object Running extends HealthStatus {
      override def statusName: String = "Running"
    }

    /**
     * The current resource incarnation is shutting down. Considered unhealthy, but the same
     * resource may become healthy again later with a new incarnation.
     */
    case object ResourceIncarnationTerminating extends HealthStatus {
      override def statusName: String = "ResourceIncarnationTerminating"
    }

    /**
     * The whole resource is shutting down. In our model, a resource isn't capable of restarting
     * like an incarnation: resources are only added and removed. Thus, unlike
     * [[ResourceIncarnationTerminating]], this is considered a terminal state for the resource.
     */
    case object ResourceTerminating extends HealthStatus {
      override def statusName: String = "ResourceTerminating"
    }

    /** Representative instances used only to enumerate metric status names. */
    val values: Set[HealthStatus] =
      Set(
        Starting,
        new NotReady(TickerTime.ofNanos(0)),
        Running,
        ResourceIncarnationTerminating,
        ResourceTerminating
      )

  }

  /** Canonical names of all [[HealthStatus]] variants, used for metric label enumeration. */
  val ALL_STATUS_NAMES: Seq[String] = HealthStatus.values.toSeq.map(_.statusName)

  /**
   * Factory for [[HealthWatcher]]s. Used to do dependency injection of a health watcher in tests
   * (e.g. to create a health watcher that bypasses the startup phase).
   */
  trait Factory {
    def create(
        target: Target,
        config: HealthWatcher.StaticConfig,
        healthWatcherTargetConfig: HealthWatcherTargetConfig,
        ownerTeamName: String): HealthWatcher
  }

  object DefaultFactory extends Factory {

    override def create(
        target: Target,
        config: HealthWatcher.StaticConfig,
        healthWatcherTargetConfig: HealthWatcherTargetConfig,
        ownerTeamName: String): HealthWatcher = {
      new HealthWatcher(target, config, healthWatcherTargetConfig, ownerTeamName)
    }
  }

  /** High-level state for the watcher. */
  private sealed trait State
  private object State {

    /** Initial state. */
    case object Init extends State

    /**
     * Starting: we're waiting out the unhealthy timeout period to get either a set of assigned
     * resources or sufficient signals before emitting the first health report.
     *
     * @param startTime The time we entered this state.
     */
    case class Starting(startTime: TickerTime) extends State

    /** Started: first health report emitted. */
    case object Started extends State
  }

  /**
   * An object to keep track of health status related information for a resource. `expiryTime` is
   * the time at which the HealthStatus will be removed.
   *
   * Callers should use [[getComputedHealthStatus]] to get the resource's latest [[HealthStatus]].
   * Changes to this status are made through [[update]], which incorporates the latest signals and
   * applies state transition rules to handle reordered messages and prevent flapping. The status
   * derived from the most recent resource incarnation report alone (before those rules are applied)
   * is exposed separately via [[getLastKnownResourceIncarnationStatusForDebug]] for debugging.
   *
   * @param resource                 A SQUID or UUID identifying the resource.
   * @param observeSliceletReadiness whether to use the Slicelet's reported readiness state to set
   *                                 its status in health reports, or mask its reported state to
   *                                 Running from the NOT_READY state. When true, a Running resource
   *                                 that reports NOT_READY moves to NotReady; when false it stays
   *                                 Running (masked).
   * @param config                   static configuration for the HealthWatcher.
   * @param logger                   logger used to record notable lifecycle events for the
   *                                 resource.
   */
  private class ResourceHealth(
      private var resource: Either[Squid, UUID],
      observeSliceletReadiness: Boolean,
      config: StaticConfig,
      logger: PrefixLogger)
      extends IntrusiveMinHeapElement[TickerTime] {

    /**
     * See [[getComputedHealthStatus]]. See [[updateHealthStatus]] for the state transition rules.
     */
    private var computedStatus: HealthStatus = HealthStatus.Starting

    /** See [[getLastKnownResourceIncarnationStatusForDebug]]. */
    private var lastKnownResourceIncarnationStatusForDebug: HealthStatus = HealthStatus.Starting

    /** The first time we learned this resource is terminating from a Slicelet. */
    private var learnedTerminatingFromSliceletTimeOpt: Option[TickerTime] = None

    /** The first time we learned this resource is terminating from Kubernetes. */
    private var learnedTerminatingFromKubernetesTimeOpt: Option[TickerTime] = None

    /** Return SQUID for the resource. */
    def getResourceSquidOpt: Option[Squid] = resource match {
      case Left(squid) => Option(squid)
      case _ => None
    }

    /** Returns resource UUID. */
    def getResourceUuid: UUID = resource match {
      case Right(uuid: UUID) => uuid
      case Left(squid: Squid) => squid.resourceUuid
    }

    /**
     * Update the resource with a potentially new health status derived from `signal`. This method
     * also updates the resource's expiry time.
     *
     * @param now         the current time.
     * @param newResource the SQUID or UUID identifying the resource in this update.
     * @param signal      the health signal observed about the resource.
     * @return true if there is a change in health status of the resource.
     */
    def update(now: TickerTime, newResource: Either[Squid, UUID], signal: HealthSignal): Boolean = {
      val changed: Boolean = (resource, newResource) match {
        case (Left(oldSquid), Left(newSquid)) =>
          // We already have a SQUID, we should only update the health status if the SQUID is the
          // same or more recent. Signals from a SQUID with an older timestamp are from a prior
          // resource incarnation, which should not affect our belief about the current
          // incarnation's health. The basis of this comparison is the Slicelet's wall clock time,
          // which is unideal but should work in practice. Container restarts take so long that
          // newer incarnations should have higher creation times even with a bit of clock skew.
          val cmp: Int = newSquid.creationTime.compareTo(oldSquid.creationTime)
          if (cmp >= 0) {
            resource = Left(newSquid)
            if (cmp > 0) {
              // We've identified a new resource incarnation. Reset our belief about the resource's
              // health to `Starting` to prepare for the incoming signal unless the entire resource
              // is already terminating, which is a terminal status across all incarnations.
              computedStatus match {
                case HealthStatus.ResourceTerminating =>
                  logger.info(s"Ignoring new incarnation for terminating resource $resource")

                case HealthStatus.Starting | HealthStatus.Running | _: HealthStatus.NotReady |
                    HealthStatus.ResourceIncarnationTerminating =>
                  computedStatus = HealthStatus.Starting
                  lastKnownResourceIncarnationStatusForDebug = HealthStatus.Starting
                  learnedTerminatingFromSliceletTimeOpt = None
              }
            }

            // If the SQUID has changed, even if health status has not, we should report change in
            // health.
            updateHealthStatus(signal, now) || newSquid != oldSquid
          } else {
            false
          }

        case (Left(_), Right(_)) =>
          // We already have a SQUID, the new update does not have a SQUID, so the resource remains
          // the same.
          updateHealthStatus(signal, now)

        case (Right(_), Left(squid)) =>
          // The HealthStatus now has a SQUID, we assume the SQUID represents the most recent
          // incarnation of the resource.
          resource = Left(squid)
          updateHealthStatus(signal, now)

          // We unconditionally report a change here, since we have a new SQUID.
          true
        case (Right(_), Right(_)) =>
          // The HealthStatus still does not have a SQUID. The resource remains same.
          updateHealthStatus(signal, now)
      }

      // Record the first time we learn this resource is terminating from either Slicelet or
      // Kubernetes.
      //
      // This runs after the match above so that a new resource incarnation, which resets the
      // resource's health and clears the Slicelet terminating time, does not discard a terminating
      // signal that belongs to the newly-observed incarnation.
      signal match {
        case HealthSignal.ResourceIncarnationState(SliceletState.Terminating) =>
          if (learnedTerminatingFromSliceletTimeOpt.isEmpty) {
            learnedTerminatingFromSliceletTimeOpt = Some(now)
          }
        case HealthSignal.ResourceTerminating =>
          if (learnedTerminatingFromKubernetesTimeOpt.isEmpty) {
            learnedTerminatingFromKubernetesTimeOpt = Some(now)
          }
        case _ => ()
      }

      changed
    }

    /**
     * Returns the [[HealthWatcher]]-computed health status. See class doc for why the computed
     * health status may differ from the Slicelet's reported state.
     */
    def getComputedHealthStatus: HealthStatus = computedStatus

    /**
     * Returns the [[HealthStatus]] derived from the most recent resource incarnation report alone,
     * without applying any state transition rules. This may differ from [[getComputedHealthStatus]]
     * and is intended only for debugging.
     */
    def getLastKnownResourceIncarnationStatusForDebug: HealthStatus =
      lastKnownResourceIncarnationStatusForDebug

    /** Returns the first time we learned this resource is terminating from a Slicelet, if any. */
    def getLearnedTerminatingFromSliceletTimeOpt: Option[TickerTime] =
      learnedTerminatingFromSliceletTimeOpt

    /** Returns the first time we learned this resource is terminating from Kubernetes, if any. */
    def getLearnedTerminatingFromKubernetesTimeOpt: Option[TickerTime] =
      learnedTerminatingFromKubernetesTimeOpt

    def expiryTime: TickerTime = getPriority

    override def toString: String =
      s"$resource => ${computedStatus.statusName}, expiryTime=$expiryTime"

    /**
     * Update the HealthStatus of the resource after being informed of `signal`, and refresh its
     * expiry time. Implements the "state transitions rules" referenced in the class doc.
     *
     * Return true if the computed status has changed.
     */
    private def updateHealthStatus(signal: HealthSignal, now: TickerTime): Boolean = {
      // If this a signal about resource incarnation state, retain it for debugging regardless of
      // the outcome of applying our state transition rules.
      signal match {
        case incarnationState: HealthSignal.ResourceIncarnationState =>
          lastKnownResourceIncarnationStatusForDebug = incarnationState.sliceletState match {
            case SliceletState.NotReady => new HealthStatus.NotReady(now)
            case SliceletState.Running => HealthStatus.Running
            case SliceletState.Terminating => HealthStatus.ResourceIncarnationTerminating
          }

        case HealthSignal.ResourceTerminating =>
        // Not a Slicelet report. Ignore.
      }

      computedStatus match {
        case HealthStatus.Running | HealthStatus.Starting | _: HealthStatus.NotReady =>
          // A terminating signal (incarnation or whole resource) extends the expiry by the (longer)
          // terminating timeout, which is set to more than Kubernetes' default termination grace
          // period (30s) to mask heartbeats that might arrive before it's forcefully terminated.
          // Any other signal uses the unhealthy timeout.
          val expiryTime: TickerTime = signal match {
            case HealthSignal.ResourceTerminating => now + config.terminatingTimeoutPeriod
            case HealthSignal.ResourceIncarnationState(SliceletState.Terminating) =>
              now + config.terminatingTimeoutPeriod
            case _ => now + config.unhealthyTimeoutPeriod
          }
          setPriority(expiryTime)

        // Avoid calling `setPriority` if the resource is already terminating, which would cause the
        // expiry time to go backwards if we got an out-of-order non-terminating signal.
        case HealthStatus.ResourceIncarnationTerminating | HealthStatus.ResourceTerminating =>
      }

      val newComputedStatus: HealthStatus = signal match {
        case HealthSignal.ResourceTerminating =>
          // Resource deletion dominates any prior status and survives new incarnations, so the
          // resulting status is `ResourceTerminating` regardless of the prior status.
          HealthStatus.ResourceTerminating

        case HealthSignal.ResourceIncarnationState(sliceletState: SliceletState) =>
          (computedStatus, sliceletState) match {
            // `Starting` is the initial state for every new resource (and every new resource
            // incarnation). `SliceletState.NotReady` reports keep the resource in
            // `Starting`, so a subsequent `SliceletState.Running` heartbeat transitions immediately
            // to `Running`.
            case (HealthStatus.Starting, SliceletState.NotReady) => HealthStatus.Starting

            case (HealthStatus.Starting, SliceletState.Running) => HealthStatus.Running
            case (HealthStatus.Starting, SliceletState.Terminating) =>
              HealthStatus.ResourceIncarnationTerminating

            case (_: HealthStatus.NotReady, SliceletState.NotReady) =>
              // Heartbeat while in NotReady: extend the flapping protection timeout.
              new HealthStatus.NotReady(now)
            case (notReadyStatus: HealthStatus.NotReady, SliceletState.Running) =>
              // Only allow transition to Running if the NotReady flapping protection period has
              // elapsed. This prevents rapid Running <-> NotReady flapping when the Slicelet's
              // readiness is observed.
              if (now >= notReadyStatus.lastReportTime + config.notReadyTimeoutPeriod) {
                HealthStatus.Running
              } else {
                computedStatus
              }
            case (_: HealthStatus.NotReady, SliceletState.Terminating) =>
              HealthStatus.ResourceIncarnationTerminating

            case (HealthStatus.Running, SliceletState.NotReady) =>
              // Transition to NotReady in response to a NOT_READY report. When the Slicelet's
              // readiness is not observed, this outcome is masked back to Running below.
              new HealthStatus.NotReady(now)
            case (HealthStatus.Running, SliceletState.Running) => HealthStatus.Running
            case (HealthStatus.Running, SliceletState.Terminating) =>
              HealthStatus.ResourceIncarnationTerminating

            // If the resource is already terminating, no signal about the resource incarnation
            // state changes our belief about its status. State changes on new resource incarnations
            // are enacted by [[update]] when it observes a newer SQUID.
            case (HealthStatus.ResourceIncarnationTerminating, _) =>
              HealthStatus.ResourceIncarnationTerminating
            case (HealthStatus.ResourceTerminating, _) => HealthStatus.ResourceTerminating
          }
      }

      // If configured, the HealthWatcher will mask the health status outcome of the state machine
      // with a different status. Namely, a NotReady or Starting outcome from the state machine is
      // masked to Running. This masking can be enabled for targets where the Slicelet readiness
      // probe may be unreliable (e.g., where a Slicelet never transitions out of NotReady). When
      // masking is active, the NotReady flapping protection is a no-op because
      // maskedNewComputedStatus is never NotReady or Starting.
      val maskedNewComputedStatus: HealthStatus = newComputedStatus match {
        case (_: HealthStatus.NotReady) | HealthStatus.Starting if !observeSliceletReadiness =>
          HealthStatus.Running
        case _ =>
          newComputedStatus
      }

      val changed: Boolean = !maskedNewComputedStatus.sameKind(computedStatus)
      computedStatus = maskedNewComputedStatus
      changed
    }

  }

  /**
   * Whether the assigned resources from `source` can be considered reliable enough to bootstrap the
   * HealthWatcher. See "Health bootstrap" section of the main class doc for more information.
   */
  private def isReliableSource(source: AssignmentDistributionSource): Boolean = {
    source == AssignmentDistributionSource.Slicelet
  }
}

// TODO(<internal bug>) revisit observeSliceletReadiness default when readiness API is
// stable.
class HealthWatcher(
    private val target: Target,
    config: StaticConfig,
    healthWatcherTargetConfig: HealthWatcherTargetConfig,
    ownerTeamName: String)
    extends StateMachine[Event, DriverAction] {
  type Output = StateMachineOutput[DriverAction]

  private val logger = PrefixLogger.create(
    this.getClass,
    s"${target.getLoggerPrefix}"
  )

  private val observeSliceletReadiness: Boolean =
    healthWatcherTargetConfig.observeSliceletReadiness

  /** The health status of each resource, keyed by resource. */
  private val healthByUuid = new mutable.HashMap[UUID, ResourceHealth]

  /** The health status of each resource, prioritized by minimum `expiryTime`. */
  private val healthByExpiry = new IntrusiveMinHeap[TickerTime, ResourceHealth]

  /**
   * The highest Generation observed from a reliable source. Used for judging whether an assignment
   * is fresh enough to bootstrap health. If defined, must contain a non-empty Generation because
   * an empty Generation implies the source actually has no knowledge about any assignments and
   * doesn't help in assignment freshness judgement.
   */
  private var highestReliableGenerationOpt: Option[Generation] = None

  /**
   * The latest (in terms of generation) Assignment that the LoadWatcher has seen. Used as a
   * candidate whose assigned resources can be used to bootstrap health.
   */
  private var latestAssignmentObservedOpt: Option[Assignment] = None

  /** High-level state of the watcher (init, starting, started). */
  private var state: State = State.Init

  /** Whether the health watcher is aware of unreported health status changes. */
  private var dirty: Boolean = false

  /** The latest set of resource UUIDs that the cluster manager reports as terminating. */
  private var clusterManagerTerminatingUuids: Set[UUID] = Set.empty

  override def onEvent(tickerTime: TickerTime, instant: Instant, event: Event): Output = {
    event match {
      case Event.SliceletStateFromSlicelet(resource, sliceletState) =>
        informHealthStatus(
          tickerTime,
          Left(resource),
          HealthSignal.ResourceIncarnationState(sliceletState)
        )
      case Event.InformClusterManagerResources(terminatingUuids: Set[UUID]) =>
        // `onAdvance` applies the set to the tracked resources.
        clusterManagerTerminatingUuids = terminatingUuids
      case assignmentSyncObserved: Event.AssignmentSyncObserved =>
        handleAssignmentSyncObserved(assignmentSyncObserved)
    }
    onAdvance(tickerTime, instant)
  }

  override def onAdvance(tickerTime: TickerTime, instant: Instant): Output = {
    // Count Running resources whose heartbeats expired in this round. Reset each call since
    // crashes are consumed in the same onAdvance invocation that detects them.
    var newlyCrashedCount: Int = 0

    // Remove any expired resources from the health map. Note: onAdvance is the only place
    // where resources are expired, by design, so that expiry events are reliably turned into
    // crash events without races with status updates.
    while (healthByExpiry.peek.exists { health: ResourceHealth =>
        health.expiryTime <= tickerTime
      }) {
      dirty = true
      val resourceHealth: ResourceHealth = healthByExpiry.pop()
      healthByUuid.remove(resourceHealth.getResourceUuid)
      // A Running resource whose heartbeat expired is considered crashed (i.e. the last thing we
      // knew about this resource was that it was running, but we haven't received any heartbeats
      // in so long that it is now considered expired). A resource that expires from the NotReady
      // state is not considered crashed: such a resource has already been removed from the
      // assignment and is no longer manipulating keys, so its expiry is unlikely to be caused by
      // a key of death.
      if (resourceHealth.getComputedHealthStatus == HealthStatus.Running) {
        newlyCrashedCount += 1
      }
      TargetMetrics.recordHealthWatcherResourceExpirationStats(
        target,
        resourceHealth.getLearnedTerminatingFromSliceletTimeOpt,
        resourceHealth.getLearnedTerminatingFromKubernetesTimeOpt
      )
      logger.info(s"Removed expired resource: $resourceHealth")
    }

    // Mark every tracked resource in the cluster manager's terminating set as terminating. This
    // runs on every event and before every health report, so no heartbeat or health bootstrap can
    // make such a resource healthy. `ResourceTerminating` is sticky, so a resource that leaves the
    // set stays terminating until it expires. Otherwise, a Running heartbeat could make it healthy
    // again, e.g., when the network drops the Slicelet's TERMINATING heartbeat, or delivers an
    // earlier Running heartbeat after it. Resources without health are not added here: they
    // are tracked from their first heartbeat, and are marked terminating in the same advance.
    for (uuid: UUID <- clusterManagerTerminatingUuids) {
      for (resourceHealth: ResourceHealth <- healthByUuid.get(uuid)) {
        if (resourceHealth.getComputedHealthStatus != HealthStatus.ResourceTerminating) {
          informHealthStatus(tickerTime, Right(uuid), HealthSignal.ResourceTerminating)
        }
      }
    }
    logger.trace(makeHealthSummary(Some(tickerTime)))

    // Log a full summary once every `unhealthyTimeoutPeriod` so that any resource which expires
    // should be included in at least one summary.
    logger.info(makeHealthSummary(Some(tickerTime)), every = config.unhealthyTimeoutPeriod)

    this.state match {
      case State.Init =>
        // Advance high-level `state` and call `onAdvance` again.
        this.state = State.Starting(startTime = tickerTime)
        onAdvance(tickerTime, instant)
      case State.Starting(startTime: TickerTime) =>
        val initialHealthReportDelay: TickerTime =
          startTime + config.initialHealthReportDelayPeriod
        if (tickerTime >= initialHealthReportDelay) {
          // We've waited out the initial health report delay period without learning a set of
          // assigned resources. By this point we've collected sufficient signals anyway to be
          // reasonably confident in a comprehensive health report to emit.
          this.state = State.Started
          onAdvance(tickerTime, instant)
        } else {
          // We are still within the initial health delay. Check whether we satisfy the requirement
          // for health bootstrapping.
          (latestAssignmentObservedOpt, highestReliableGenerationOpt) match {
            case (
                Some(latestAssignment: Assignment),
                Some(highestReliableGeneration: Generation)
                ) if latestAssignment.generation >= highestReliableGeneration =>
              // Bootstraps the HealthWatcher's current set of healthy resources from the resources
              // in a latest known assignment, as we believe that its latest known assignment has a
              // high likelihood of being recent. We determine that an assignment with generation G
              // has a high likelihood of being recent if it knows that G is greater than or equal
              // to the latest assignment generation known by a reliably fresh source (see
              // `isReliableSource`).

              // Bootstrap the health by incorporating assigned resources in the latest assignment
              // into `healthByUuid` and transitioning the State into Started, so the HealthWatcher
              // will start to generate health reports in the following recursive onAdvance() call
              // and the assigned resources can possibly be used in the health report.
              val assignedResources: Set[Squid] = latestAssignment.assignedResources
              val assignedResourcesByUuid: Map[UUID, Squid] = assignedResources
                .groupBy((_: Squid).resourceUuid)
                .map {
                  case (uuid: UUID, squids: Set[Squid]) =>
                    uuid -> squids.maxBy((_: Squid).creationTime)
                }
              logger.expect(
                assignedResourcesByUuid.size == assignedResources.size,
                CachingErrorCode.ASSIGNER_ASSIGNED_SQUIDS_WITH_SAME_UUID,
                "Assigned resources contained multiple Squids with the same UUID. This is " +
                "unexpected as the health watcher monitors resource health by UUID and includes " +
                "only the Squid with the latest creation time per UUID in its health report. " +
                s"Observed assigned resources: $assignedResources"
              )
              // We've learned a set of reliably fresh assigned resources. Any explicit health
              // signals we've received are treated as authoritative, and the rest of the assigned
              // resources are considered last known healthy as of the watcher start time.
              for (entry <- assignedResourcesByUuid) {
                val (uuid, squid): (UUID, Squid) = entry
                if (!healthByUuid.contains(uuid)) {
                  val resourceHealth =
                    new ResourceHealth(
                      Left(squid),
                      observeSliceletReadiness,
                      config,
                      logger
                    )
                  // Treat each bootstrapped assignment resource as a Slicelet reporting Running:
                  // these resources are considered last known healthy as of the watcher start time.
                  resourceHealth.update(
                    startTime,
                    Left(squid),
                    HealthSignal.ResourceIncarnationState(SliceletState.Running)
                  )
                  healthByUuid.put(uuid, resourceHealth)
                  healthByExpiry.push(resourceHealth)
                  dirty = true
                  logger.info(
                    s"Health status for '$squid' bootstrapped to Running, " +
                    s"status expires at: ${resourceHealth.expiryTime}"
                  )
                  logger.debug(makeHealthSummary(Some(tickerTime)))
                }
              }
              this.state = State.Started
              onAdvance(tickerTime, instant)
            case _ =>
              // We don't satisfy the requirement for health bootstrapping and it's too early to
              // emit a report. If we have something we'd like to report, ask for a callback when
              // the first report is due. Otherwise, request a callback never.
              val nextTime = if (dirty) initialHealthReportDelay else TickerTime.MAX
              StateMachineOutput(nextTime, Seq.empty)
          }
        }
      case State.Started =>
        // Whether or not we're emitting a report in this round, we want to be called back the next
        // time a resource expires.
        val nextExpiryTime = healthByExpiry.peek.map(_.expiryTime).getOrElse(TickerTime.MAX)
        if (dirty) {
          dirty = false

          val healthy: Set[Squid] = computeHealthySet()

          StateMachineOutput(
            nextExpiryTime,
            Seq(
              DriverAction
                .HealthReportReady(healthy = healthy, newlyCrashedCount = newlyCrashedCount)
            )
          )
        } else {
          StateMachineOutput(nextExpiryTime, Seq.empty)
        }
    }
  }

  override def toString: String = makeHealthSummary(nowOpt = None)

  /**
   * Iterates over all tracked resources, records per-status metrics, and computes the set of
   * [[Squid]]s that are currently healthy (Running).
   *
   * We expect all [[ResourceHealth]] entries to have a [[Squid]], so entries without one are
   * excluded from the returned set (but still counted in metrics).
   */
  private def computeHealthySet(): Set[Squid] = {
    // Count by status name, so that all NotReady statuses share one count.
    val resourcesPerStatusReported: mutable.Map[String, Int] = mutable.Map.empty
    val resourcesPerStatusComputed: mutable.Map[String, Int] = mutable.Map.empty
    val healthy: mutable.Set[Squid] = mutable.Set.empty
    // Collect the resources whose computed status is different from the reported one.
    val mismatches: mutable.Buffer[(Squid, String, String)] = mutable.Buffer.empty

    for (entry <- healthByUuid) {
      val (_, resourceHealth): (UUID, ResourceHealth) = entry
      val reportedStatus: HealthStatus =
        resourceHealth.getLastKnownResourceIncarnationStatusForDebug
      val computedStatus: HealthStatus = resourceHealth.getComputedHealthStatus

      // Count health statuses reported by Slicelets and HealthWatcher-computed statuses.
      resourcesPerStatusReported(reportedStatus.statusName) =
        resourcesPerStatusReported.getOrElse(reportedStatus.statusName, 0) + 1
      resourcesPerStatusComputed(computedStatus.statusName) =
        resourcesPerStatusComputed.getOrElse(computedStatus.statusName, 0) + 1

      // Record if the unmasked health status reported by Slicelet differs from the computed
      // status.
      // Note: a resource with Starting status will always have a mismatch, since Starting
      // is a HealthWatcher-assigned status with no corresponding SliceletState.
      // Note: a resource without a Squid is skipped, because there is no Slicelet-reported
      // incarnation status to compare against yet.
      if (!reportedStatus.sameKind(computedStatus)) {
        for (squid: Squid <- resourceHealth.getResourceSquidOpt) {
          mismatches += ((squid, reportedStatus.statusName, computedStatus.statusName))
          logger.info(
            s"HealthStatus mask applied: reported ${reportedStatus.statusName}, " +
            s"computed as ${computedStatus.statusName}",
            every = 10.seconds
          )
        }
      }

      for (squid: Squid <- resourceHealth.getResourceSquidOpt) {
        if (computedStatus == HealthStatus.Running) {
          healthy += squid
        }
      }
    }
    val allResources: Iterable[Squid] =
      healthByUuid.values.flatMap((_: ResourceHealth).getResourceSquidOpt)
    TargetMetrics.incrementHealthStatusComputedDiffersFromReported(
      target,
      allResources = allResources,
      mismatches = mismatches
    )

    // Iterate through all HealthStatus instances and report the podset size metrics, so that
    // any HealthStatus not present in a report will be set to 0.
    for (status: HealthStatus <- HealthStatus.values) {
      TargetMetrics.setPodSetSize(
        target,
        statusName = status.statusName,
        reportedCount = resourcesPerStatusReported.getOrElse(status.statusName, 0),
        computedCount = resourcesPerStatusComputed.getOrElse(status.statusName, 0),
        ownerTeamName = ownerTeamName
      )
    }

    healthy.toSet
  }

  /**
   * Maintains `highestReliableGenerationOpt` and `latestAssignmentObservedOpt` based on the new
   * `assignmentSyncObserved` event. If the condition for health bootstrapping is satisfied by the
   * new `assignmentSyncObserved` event, the next onAdvance() call will bootstrap health based on
   * the updated `highestReliableGenerationOpt` and `latestAssignmentObservedOpt`.
   */
  private def handleAssignmentSyncObserved(assignmentSyncObserved: AssignmentSyncObserved): Unit = {
    // The latest reliable generation observed so far.
    val updatedHighestReliableGenerationOpt: Option[Generation] =
      if (isReliableSource(assignmentSyncObserved.source) &&
        // Ignore all empty generations, because an empty Generation implies the source actually has
        // no knowledge about any assignments and doesn't help in assignment freshness judgement.
        assignmentSyncObserved.generation != Generation.EMPTY &&
        highestReliableGenerationOpt
          .forall((_: Generation) < assignmentSyncObserved.generation)) {
        Some(assignmentSyncObserved.generation)
      } else {
        highestReliableGenerationOpt
      }
    // The latest assignment observed so far (from any source).
    val updatedLatestAssignmentOpt: Option[Assignment] = assignmentSyncObserved match {
      case _: GenerationObserved =>
        latestAssignmentObservedOpt
      case AssignmentObserved(_, newAssignment: Assignment) =>
        latestAssignmentObservedOpt match {
          case Some(latestAssignmentBefore: Assignment) =>
            if (newAssignment.generation > latestAssignmentBefore.generation) {
              Some(newAssignment)
            } else {
              Some(latestAssignmentBefore)
            }
          case None => Some(newAssignment)
        }
    }

    highestReliableGenerationOpt = updatedHighestReliableGenerationOpt
    latestAssignmentObservedOpt = updatedLatestAssignmentOpt
  }

  /**
   * Informs the watcher of a health signal about `resource`. Caller should subsequently call
   * `onAdvance` to determine if any action is required.
   *
   * @param now          the current time.
   * @param resource     the SQUID or UUID identifying the resource.
   * @param healthSignal the health signal observed about the resource.
   */
  private def informHealthStatus(
      now: TickerTime,
      resource: Either[Squid, UUID],
      healthSignal: HealthSignal
  ): Unit = {
    val resourceUuid: UUID = resource match {
      case Left(squid: Squid) => squid.resourceUuid
      case Right(uuid: UUID) => uuid
    }

    val existingHealthStatusOpt: Option[ResourceHealth] = healthByUuid.get(resourceUuid)
    logger.info(
      s"Informed of health signal for '$resourceUuid': " +
      s"$healthSignal (existing $existingHealthStatusOpt)",
      30.seconds
    )

    // Determine whether the status has changed for `resource`.
    dirty |= (existingHealthStatusOpt match {
      case Some(existingHealthStatus: ResourceHealth) =>
        val previousStatus: HealthStatus =
          existingHealthStatus.getComputedHealthStatus
        if (existingHealthStatus.update(now, resource, healthSignal)) {
          logger.info(
            s"Health status changed for '$resourceUuid' from ${previousStatus.statusName} to " +
            s"${existingHealthStatus.getComputedHealthStatus.statusName}"
          )
          logger.debug(makeHealthSummary(Some(now)))
          true
        } else {
          false
        }
      case None =>
        val resourceHealth =
          new ResourceHealth(
            resource,
            observeSliceletReadiness,
            config,
            logger
          )
        resourceHealth.update(now, resource, healthSignal)
        healthByUuid.put(resourceUuid, resourceHealth)
        healthByExpiry.push(resourceHealth)
        logger.info(
          s"Health status for '$resourceUuid' initialized to " +
          s"${resourceHealth.getComputedHealthStatus.statusName}"
        )
        logger.debug(makeHealthSummary(Some(now)))
        true
    })
  }

  /**
   * Returns a human-readable summary of the health of each resource known to this watcher.
   *
   * If `nowOpt` is defined, then the summary includes the current time and the relative offset
   * for each expiry time.
   */
  private def makeHealthSummary(nowOpt: Option[TickerTime]): String = {
    val builder: StringBuilder = new StringBuilder
    val nowString: String = nowOpt match {
      case Some(now: TickerTime) => s"(now: $now)"
      case None => ""
    }
    builder.append(s"Health summary $nowString:\n")
    val table = new AsciiTable(Header("Resource"), Header("Health"), Header("Expiry Time"))
    // We expect generally few resources in each managed target and include each one in the
    // summary. If that's no longer true one day, we can reduce the bulk by filtering the table to
    // show only some subset of the resources (perhaps the X most near expiry, and the Y furthest
    // from expiry).
    for (expiryEntry: ResourceHealth <- healthByExpiry.unorderedIterator()) {
      val expiryTime: TickerTime = expiryEntry.expiryTime
      val healthStatus: HealthStatus = expiryEntry.getComputedHealthStatus
      val uuid: UUID = expiryEntry.getResourceUuid
      val formattedOffset: String = nowOpt match {
        case Some(now: TickerTime) =>
          val expiryOffset: FiniteDuration = expiryTime - now
          // Seconds with a single decimal point.
          f"(now + ${expiryOffset.toMillis / 1000.0}%.1f)"
        case None => ""
      }
      table.appendRow(
        uuid.toString,
        healthStatus.statusName,
        s"$expiryTime $formattedOffset"
      )
    }
    table.appendTo(builder)
    builder.toString
  }

  private[assigner] object forTest {

    /** Checks the invariants of HealthWatcher. */
    @throws[AssertionError]("If HealthWatcher has any invariant broken.")
    def checkInvariants(now: TickerTime): Unit = {
      healthByExpiry.forTest.checkInvariants()

      // `healthByUuid` is well-formed.
      var resourceCountInMap: Int = 0
      for (uuidWithHealth <- healthByUuid) {
        val (uuid, resourceHealth): (UUID, ResourceHealth) = uuidWithHealth
        iassert(resourceHealth.getResourceUuid == uuid)
        resourceCountInMap += 1
      }

      // Every tracked resource that the cluster manager reports as terminating is terminating.
      for (uuid: UUID <- clusterManagerTerminatingUuids) {
        for (resourceHealth: ResourceHealth <- healthByUuid.get(uuid)) {
          iassert(
            resourceHealth.getComputedHealthStatus == HealthStatus.ResourceTerminating,
            s"Resource $uuid is terminating in the cluster manager, but has status " +
            resourceHealth.getComputedHealthStatus.statusName
          )
        }
      }

      // `healthByUuid` and `healthByExpiry` are kept in sync.
      iassert(resourceCountInMap == healthByExpiry.size)
      for (resourceHealthInHeap: ResourceHealth <- healthByExpiry.forTest.copyContents()) {
        val resourceHealthInMap: ResourceHealth = healthByUuid(resourceHealthInHeap.getResourceUuid)
        iassert(resourceHealthInHeap.eq(resourceHealthInMap))
        iassert(resourceHealthInHeap.expiryTime > now)
      }

      state match {
        case starting: State.Starting =>
          // Initial health delay not passed.
          iassert(starting.startTime + config.unhealthyTimeoutPeriod > now)
        case _ =>
          ()
      }
    }
  }
}
