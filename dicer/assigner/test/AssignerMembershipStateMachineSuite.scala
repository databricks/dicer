package com.databricks.dicer.assigner

import java.net.URI
import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}

import io.grpc.Status

import com.databricks.caching.util.EtcdClient.{Version, WriteResponse}
import com.databricks.caching.util.EtcdClient.WriteResponse.KeyState
import com.databricks.caching.util.MetricUtils.ChangeTracker
import com.databricks.caching.util.{
  CachingErrorCode,
  MetricUtils,
  Severity,
  StateMachineOutput,
  TickerTime
}
import com.databricks.dicer.assigner.AssignerMembershipStateMachine.{Action, Event}
import com.databricks.dicer.common.Incarnation
import com.databricks.testing.DatabricksTest

/** Exercises write scheduling and storage-outcome handling without executing driver effects. */
class AssignerMembershipStateMachineSuite extends DatabricksTest {

  /** Local assigner identity whose membership row the state machine maintains. */
  private val ASSIGNER_INFO: AssignerInfo = AssignerInfo(
    UUID.fromString("11111111-1234-5678-abcd-68454e98b111"),
    new URI("https://assigner.example.com:1234")
  )

  /** Delay between a write response and the next scheduled attempt. */
  private val WRITE_INTERVAL: FiniteDuration = 10.seconds

  /** Namespace watermark returned by simulated creation and OCC responses. */
  private val WATERMARK: Version = Version(2, 100000L)

  /** Drives the real state machine with independently controllable wall and monotonic clocks. */
  private class Harness {

    /** State machine whose output determines which writes the driver would perform. */
    val machine = new AssignerMembershipStateMachine(ASSIGNER_INFO, Incarnation(2), WRITE_INTERVAL)

    /** Monotonic time used to determine write deadlines. */
    var tickerTime: TickerTime = TickerTime.ofNanos(0L)

    /** Wall clock used to propose timestamp versions. */
    var instant: Instant = Instant.ofEpochMilli(1000L)

    /** Advances both clocks without implicitly delivering a wakeup. */
    def elapse(duration: FiniteDuration): Unit = {
      tickerTime += duration
      instant = instant.plusNanos(duration.toNanos)
    }

    /** Delivers a wakeup at the current time. */
    def advance(): StateMachineOutput[Action] = machine.onAdvance(tickerTime, instant)

    /** Delivers an outcome for a previously emitted write. */
    def respond(write: Action.Write, result: Try[WriteResponse]): StateMachineOutput[Action] =
      machine.onEvent(tickerTime, instant, Event.WriteResponse(write.version, result))

    /** Delivers a termination notice at the current time. */
    def terminate(): StateMachineOutput[Action] =
      machine.onEvent(tickerTime, instant, Event.TerminationNoticeReceived)
  }

  /** Requires exactly one write action and no timer while that write is outstanding. */
  private def expectWriteAction(output: StateMachineOutput[Action]): Action.Write = {
    assertResult(TickerTime.MAX)(output.nextTickerTime)
    assertResult(1)(output.actions.size)
    val write: Action.Write = output.actions.head match {
      case action: Action.Write => action
      case other => fail(s"Expected a write action, got $other")
    }
    assertResult(ASSIGNER_INFO)(write.assignerInfo)
    write
  }

  /** Requires no action and exactly the requested next wakeup. */
  private def expectIdle(output: StateMachineOutput[Action], deadline: TickerTime): Unit = {
    assertResult(StateMachineOutput(deadline, Seq.empty[Action]))(output)
  }

  test("Writes create immediately and update periodically without overlapping attempts") {
    // Test plan: Create the local row, suppress wakeups while the creation is in flight, and
    // update at the next interval. The update follows the clock, below the creation watermark.
    val harness = new Harness

    // The first wakeup should create the row with a timestamp version.
    val creation: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 1000L))(creation.version)
    assertResult(None)(creation.previousVersionOpt)

    // No further writes should be requested while creation is in flight, even if it surpasses the
    // next write interval.
    harness.elapse(20.seconds)
    expectIdle(harness.advance(), TickerTime.MAX)

    // A successful response should schedule the next write a full interval later.
    val deadline: TickerTime = harness.tickerTime + WRITE_INTERVAL
    expectIdle(
      harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK)))),
      deadline
    )

    // Verify no write is requested before the deadline.
    harness.elapse(9.seconds)
    expectIdle(harness.advance(), deadline)

    // Reaching the deadline should update the row with a timestamp version.
    harness.elapse(1.second)
    val update: Action.Write = expectWriteAction(harness.advance())
    assertResult(Some(creation.version))(update.previousVersionOpt)
    assertResult(Version(2, 31000L))(update.version)
  }

  test("Versions follow an advancing clock and remain increasing when the clock moves backwards") {
    // Test plan: Commit a creation and an update after advancing both clocks. Move only the wall
    // clock backwards before the next deadline and require a version above the last update.
    val harness = new Harness

    // Successful writes should follow the advancing wall clock.
    val creation: Action.Write = expectWriteAction(harness.advance())
    harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK))))
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 11000L))(update.version)
    harness.respond(update, Success(WriteResponse.Committed(None)))

    // Moving the wall clock backwards should still produce a version above the committed one.
    harness.elapse(WRITE_INTERVAL)
    harness.instant = Instant.ofEpochMilli(500L)
    val next: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 11001L))(next.version)
    assertResult(Some(update.version))(next.previousVersionOpt)
  }

  test("Creation watermark conflicts inform later scheduled writes without immediate retries") {
    // Test plan: Reject two creations with successively higher watermarks. Each response must
    // delay the next attempt by an interval and advance its version past the newly learned bound.
    val harness = new Harness

    // The first creation should conflict without requesting an immediate retry.
    val first: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(first, Success(WriteResponse.OccFailure(KeyState.Absent(WATERMARK)))),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The next interval should request creation above the returned watermark.
    harness.elapse(WRITE_INTERVAL)
    val second: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 100001L))(second.version)
    assertResult(None)(second.previousVersionOpt)

    // Another conflict should replace the lower bound used by the following attempt.
    val higherWatermark: Version = Version(2, 200000L)
    expectIdle(
      harness.respond(second, Success(WriteResponse.OccFailure(KeyState.Absent(higherWatermark)))),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The following interval should request creation above the newer watermark.
    harness.elapse(WRITE_INTERVAL)
    val third: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 200001L))(third.version)
  }

  test("A present-row conflict supplies the predecessor for the next scheduled update") {
    // Test plan: Discover an existing local row through OCC. The next write must expect that
    // version and exceed it, without unnecessarily exceeding the namespace watermark.
    val harness = new Harness

    // Reject creation because the local row already exists.
    val creation: Action.Write = expectWriteAction(harness.advance())
    val existing: Version = Version(2, 50000L)
    expectIdle(
      harness.respond(
        creation,
        Success(WriteResponse.OccFailure(KeyState.Present(existing, WATERMARK)))
      ),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The next interval should update the existing row with the learned predecessor.
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())
    assertResult(Some(existing))(update.previousVersionOpt)
    assertResult(Version(2, 50001L))(update.version)
  }

  test("An absent-row conflict permits recreation at a later interval") {
    // Test plan: Commit a row, then discover through an update's OCC response that it was
    // removed. The next scheduled write must create above the learned namespace bound.
    val harness = new Harness

    // Create the row and request its first scheduled update.
    val creation: Action.Write = expectWriteAction(harness.advance())
    harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK))))
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())

    // Reject the update because the row has been removed.
    expectIdle(
      harness.respond(update, Success(WriteResponse.OccFailure(KeyState.Absent(WATERMARK)))),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The following interval should recreate the row above the returned watermark.
    harness.elapse(WRITE_INTERVAL)
    val recreation: Action.Write = expectWriteAction(harness.advance())
    assertResult(None)(recreation.previousVersionOpt)
    assertResult(Version(2, 100001L))(recreation.version)
  }

  test("An internal error delays the next write and retains the expected predecessor") {
    // Test plan: Fail an update as EtcdClient does after advancing its watermark. Verify that the
    // next attempt waits until the following interval and retains the same predecessor.
    val harness = new Harness

    // Create the row and request its first scheduled update.
    val creation: Action.Write = expectWriteAction(harness.advance())
    harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK))))
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())

    // A failed update should defer the next attempt without changing the predecessor.
    expectIdle(
      harness.respond(update, Failure(Status.INTERNAL.asException())),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The following interval should retry the update with the same predecessor.
    harness.elapse(WRITE_INTERVAL)
    val next: Action.Write = expectWriteAction(harness.advance())
    assertResult(update.previousVersionOpt)(next.previousVersionOpt)
  }

  test("An uncertain creation is reconciled through OCC before updating its committed version") {
    // Test plan: Lose a creation's success response and verify the next attempt keeps the same
    // predecessor. An OCC response then reveals the committed row for the following update.
    val harness = new Harness

    // Lose the creation's response so its commit outcome remains unknown.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(creation, Failure(Status.UNAVAILABLE.asException())),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The next interval should retry creation with the same predecessor.
    harness.elapse(WRITE_INTERVAL)
    val reconciliation: Action.Write = expectWriteAction(harness.advance())
    assertResult(creation.previousVersionOpt)(reconciliation.previousVersionOpt)

    // The conflict should reveal that the first creation committed.
    expectIdle(
      harness.respond(
        reconciliation,
        Success(WriteResponse.OccFailure(KeyState.Present(creation.version, WATERMARK)))
      ),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The following interval should update that row using its committed predecessor.
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())
    assertResult(Some(creation.version))(update.previousVersionOpt)
    assert(update.version > reconciliation.version)
  }

  test("A newer incarnation observed only in the watermark stops writes") {
    // Test plan: Reject a creation with an absent row and a newer watermark incarnation.
    // Require no further writes or wakeups.
    val harness = new Harness

    // Reject creation with a watermark from a newer incarnation.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(
        creation,
        Success(WriteResponse.OccFailure(KeyState.Absent(Version(3, 1L))))
      ),
      TickerTime.MAX
    )

    // Another interval passing should not request any writes.
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }

  test("A newer row incarnation stops writes") {
    // Test plan: Discover an existing row from a newer incarnation through OCC and verify that
    // the state machine will not adopt it as a predecessor for a lower-incarnation update.
    val harness = new Harness

    // Reject creation because a row from a newer incarnation already exists.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(
        creation,
        Success(WriteResponse.OccFailure(KeyState.Present(Version(3, 1L), Version(3, 1000L))))
      ),
      TickerTime.MAX
    )

    // Another interval passing should not request an update to that row.
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }

  test("A newer watermark fences updates even when the row remains in our incarnation") {
    // Test plan: Commit a row, then observe another same-incarnation version and a newer
    // watermark through OCC. Suppress further updates despite the row's older incarnation.
    val harness = new Harness

    // Create the row and request its first scheduled update.
    val creation: Action.Write = expectWriteAction(harness.advance())
    harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK))))
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())

    // Reject the update with a newer watermark while the row stays in our incarnation.
    expectIdle(
      harness.respond(
        update,
        Success(WriteResponse.OccFailure(KeyState.Present(Version(2, 15000L), Version(3, 1L))))
      ),
      TickerTime.MAX
    )

    // The newer watermark should prevent writes at the following interval.
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }

  test("Missing watermark metadata does not stop scheduled writes") {
    // Test plan: Fail a creation with DATA_LOSS. Wait a full interval before
    // attempting another creation, allowing recovery once the namespace metadata is repaired.
    val harness = new Harness

    // Missing watermark metadata should fail creation and defer the next attempt.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(creation, Failure(Status.DATA_LOSS.asException())),
      harness.tickerTime + WRITE_INTERVAL
    )
    expectIdle(harness.advance(), harness.tickerTime + WRITE_INTERVAL)

    // The next interval should permit another creation with a newer timestamp version.
    harness.elapse(WRITE_INTERVAL)
    val next: Action.Write = expectWriteAction(harness.advance())
    assertResult(None)(next.previousVersionOpt)
    assert(next.version > creation.version)
  }

  test("Incarnation upgrades disregard older row and watermark low bits") {
    // Test plan: Learn an exhausted watermark and then a row from an older incarnation.
    // Both subsequent attempts must follow the current wall clock in the configured incarnation.
    val harness = new Harness

    // Reject creation with an exhausted watermark from an older incarnation.
    val first: Action.Write = expectWriteAction(harness.advance())
    harness.respond(
      first,
      Success(WriteResponse.OccFailure(KeyState.Absent(Version(1, Long.MaxValue))))
    )

    // The next creation should follow our wall clock despite the older watermark's low bits.
    harness.elapse(WRITE_INTERVAL)
    val creation: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 11000L))(creation.version)

    // Discover an existing row from the older incarnation with exhausted low bits.
    val olderVersion: Version = Version(1, Long.MaxValue)
    harness.respond(
      creation,
      Success(WriteResponse.OccFailure(KeyState.Present(olderVersion, olderVersion)))
    )

    // The next update should follow our wall clock and use the older row as its predecessor.
    harness.elapse(WRITE_INTERVAL)
    val update: Action.Write = expectWriteAction(harness.advance())
    assertResult(Version(2, 21000L))(update.version)
    assertResult(Some(olderVersion))(update.previousVersionOpt)
  }

  test("Version exhaustion prevents writes without wrapping versions") {
    // Test plan: Learn the maximum low bits for this incarnation from an OCC response.
    // Require no writes, a critical alert, and a new deadline at each subsequent interval.
    val exhaustionAlerts = ChangeTracker(
      () =>
        MetricUtils.getPrefixLoggerErrorCount(
          Severity.CRITICAL,
          CachingErrorCode.ASSIGNER_MEMBERSHIP_VERSIONS_EXHAUSTED,
          "dicer-assigner-membership"
        )
    )
    val harness = new Harness

    // Reject creation with the maximum version in our incarnation.
    val creation: Action.Write = expectWriteAction(harness.advance())
    harness.respond(
      creation,
      Success(WriteResponse.OccFailure(KeyState.Absent(Version(2, Long.MaxValue))))
    )

    // Each following interval should remain idle and alert without wrapping the version.
    harness.elapse(WRITE_INTERVAL)
    expectIdle(
      harness.advance(),
      harness.tickerTime + WRITE_INTERVAL
    )
    harness.elapse(WRITE_INTERVAL)
    expectIdle(
      harness.advance(),
      harness.tickerTime + WRITE_INTERVAL
    )
    assertResult(2)(exhaustionAlerts.totalChange())
  }

  test("No writes follow a termination notice") {
    // Test plan: Verify that a termination notice stops scheduled writes. Verify this by
    // committing a creation, delivering the notice, and requiring no writes or wakeups over
    // several later intervals.
    val harness = new Harness

    // Create the row so that the next update is scheduled.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(
      harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK)))),
      harness.tickerTime + WRITE_INTERVAL
    )

    // The notice should cancel the scheduled update.
    expectIdle(harness.terminate(), TickerTime.MAX)

    // Later intervals should not request any writes.
    for (_ <- 0 until 3) {
      harness.elapse(WRITE_INTERVAL)
      expectIdle(harness.advance(), TickerTime.MAX)
    }
  }

  test("A write in flight at a termination notice completes without scheduling another") {
    // Test plan: Verify that a write in flight when the notice arrives completes but does not
    // lead to another write. Verify this by delivering the notice during a creation, then
    // delivering its response, and requiring no writes or wakeups afterwards.
    val harness = new Harness

    // Deliver the notice while the creation is in flight.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(harness.terminate(), TickerTime.MAX)

    // The creation's response should not schedule an update.
    expectIdle(
      harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK)))),
      TickerTime.MAX
    )

    // The following interval should not request any writes.
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }

  test("A termination notice before the first write prevents all writes") {
    // Test plan: Verify that the assigner never writes if the notice arrives before the first
    // write. Verify this by delivering the notice before any wakeup, then requiring no writes or
    // wakeups at the first wakeup and at a later interval.
    val harness = new Harness

    // Deliver the notice before the first wakeup.
    expectIdle(harness.terminate(), TickerTime.MAX)

    // Neither the first wakeup nor a later interval should request a write.
    expectIdle(harness.advance(), TickerTime.MAX)
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }

  test("A repeated termination notice changes nothing") {
    // Test plan: Verify that the termination notice is idempotent. Verify this by delivering it
    // twice while a creation is in flight, then requiring that the creation's response and later
    // intervals produce no writes or wakeups.
    val harness = new Harness

    // Deliver the notice twice while the creation is in flight.
    val creation: Action.Write = expectWriteAction(harness.advance())
    expectIdle(harness.terminate(), TickerTime.MAX)
    expectIdle(harness.terminate(), TickerTime.MAX)

    // The creation's response and the following interval should not request any writes.
    expectIdle(
      harness.respond(creation, Success(WriteResponse.Committed(Some(WATERMARK)))),
      TickerTime.MAX
    )
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)

    // A notice after the response should also change nothing.
    expectIdle(harness.terminate(), TickerTime.MAX)
    harness.elapse(WRITE_INTERVAL)
    expectIdle(harness.advance(), TickerTime.MAX)
  }
}
