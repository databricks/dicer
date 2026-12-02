package com.databricks.dicer.assigner

import javax.annotation.concurrent.ThreadSafe

import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import com.databricks.caching.util.EtcdClient.{Version, WriteResponse}
import com.databricks.caching.util.{
  AlertOwnerTeam,
  SequentialExecutionContext,
  StateMachineDriver,
  WatchValueCell
}
import com.databricks.dicer.assigner.AssignerMembershipStateMachine.{Action, Event}
import com.databricks.dicer.assigner.EtcdAssignerMembershipStore.AssignerMembershipSnapshot
import com.databricks.dicer.common.Incarnation

/**
 * The state machine driver responsible for executing the corresponding assigner membership state
 * machine's actions against `store`. All actions and callbacks run on `sec`.
 */
@ThreadSafe
class AssignerMembershipDriver private (
    selfAssignerInfo: AssignerInfo,
    storeIncarnation: Incarnation,
    writeInterval: FiniteDuration,
    readInterval: FiniteDuration,
    store: EtcdAssignerMembershipStore,
    sec: SequentialExecutionContext) {

  /** Latest observed assigner membership identities, unset until the first successful read. */
  private val membershipCell = new WatchValueCell[Set[AssignerInfo]]

  /**
   * Generic driver implementation that drives the [[AssignerMembershipStateMachine]] state
   * machine.
   */
  private val baseDriver = new StateMachineDriver[Event, Action, AssignerMembershipStateMachine](
    sec,
    new AssignerMembershipStateMachine(
      selfAssignerInfo,
      storeIncarnation,
      writeInterval,
      readInterval
    ),
    performAction,
    AlertOwnerTeam.CACHING_TEAM_NAME
  )

  /** Forwards a termination notice to the state machine, which then stops membership writes. */
  def sendTerminationNotice(): Unit = sec.run {
    baseDriver.handleEvent(Event.TerminationNoticeReceived)
  }

  /**
   * Returns a thread-safe watch of the assigner identities in the latest accepted membership
   * read. The cell has no value before the first successful read and retains its last value while
   * reads are failing. Subsequent reads notify watchers only when the set of identities changes.
   */
  def getMembershipWatchCell: WatchValueCell.Consumer[Set[AssignerInfo]] = membershipCell

  /** Starts the driver. */
  @throws[AssertionError]("if not called on sec")
  private def start(): Unit = {
    sec.assertCurrentContext()
    baseDriver.start()
  }

  /** Performs an action requested of this driver by the assigner membership state machine. */
  @throws[AssertionError]("if not called on sec")
  private def performAction(action: Action): Unit = {
    sec.assertCurrentContext()
    action match {
      case Action.PublishMembership(assigners: Set[AssignerInfo]) =>
        membershipCell.setValue(assigners)
      case Action.Read =>
        store
          .readMemberships()
          .onComplete { result: Try[AssignerMembershipSnapshot] =>
            baseDriver.handleEvent(Event.ReadResponse(result))
          }(sec)
      case Action.Write(
          assignerInfo: AssignerInfo,
          version: Version,
          previousVersionOpt: Option[Version]
          ) =>
        store
          .write(assignerInfo, version, previousVersionOpt)
          .onComplete { result: Try[WriteResponse] =>
            baseDriver.handleEvent(Event.WriteResponse(version, result))
          }(sec)
    }
  }
}

object AssignerMembershipDriver {

  /**
   * Creates and starts an [[AssignerMembershipDriver]] for `selfAssignerInfo`.
   *
   * @param selfAssignerInfo Identifies the local assigner whose membership row this driver writes.
   * @param storeIncarnation The incarnation to use to write to the assigner membership store.
   * @param writeInterval The interval at which to update the self assigner's membership.
   * @param readInterval The interval between a membership read result and the next read.
   * @param store The store to use for reading and writing assigner memberships.
   * @param sec The [[SequentialExecutionContext]] on which the driver will run.
   *
   * @throws IllegalArgumentException if any interval is not positive.
   */
  @throws[IllegalArgumentException]("if any interval is not positive")
  def createAndStart(
      selfAssignerInfo: AssignerInfo,
      storeIncarnation: Incarnation,
      writeInterval: FiniteDuration,
      readInterval: FiniteDuration,
      store: EtcdAssignerMembershipStore,
      sec: SequentialExecutionContext): AssignerMembershipDriver = {
    val driver = new AssignerMembershipDriver(
      selfAssignerInfo,
      storeIncarnation,
      writeInterval,
      readInterval,
      store,
      sec
    )
    sec.run { driver.start() }
    driver
  }
}
