package com.databricks.dicer.assigner

import java.net.URI
import java.util.UUID

import scala.concurrent.duration.{DurationInt, FiniteDuration}

import io.grpc.Status
import io.prometheus.client.CollectorRegistry

import com.databricks.caching.util.EtcdClient.{KeyNamespace, ReadResponse, Version, WriteResponse}
import com.databricks.caching.util.MetricUtils.ChangeTracker
import com.databricks.caching.util.{
  AssertionWaiter,
  Cancellable,
  EtcdClient,
  EtcdTestEnvironment,
  FakeSequentialExecutionContext,
  InterposingJetcdWrapper,
  MetricUtils,
  TestUtils,
  TickerTime,
  ValueStreamCallback,
  WatchValueCell
}
import com.google.protobuf.ByteString
import com.databricks.dicer.common.Incarnation
import com.databricks.testing.DatabricksTest

/** Verifies that scheduled state machine actions persist through the real membership store. */
class AssignerMembershipDriverSuite extends DatabricksTest {

  /** Local assigner identity used to verify the driver's membership writes. */
  private val ASSIGNER_INFO: AssignerInfo = AssignerInfo(
    UUID.fromString("abcdef01-1234-5678-9abc-0123456789ab"),
    new URI("https://assigner.example.com:1234")
  )

  /** Logical etcd key used to read back the local assigner's row. */
  private val ASSIGNER_KEY: String =
    "abcdef01-1234-5678-9abc-0123456789ab/https://assigner.example.com:1234"

  /** Incarnation shared by the driver's writes and expected row versions. */
  private val STORE_INCARNATION: Incarnation = Incarnation(2)

  /** Delay between a write response and the next scheduled attempt. */
  private val WRITE_INTERVAL: FiniteDuration = 10.seconds

  /** Delay between namespace read results and subsequent read attempts. */
  private val READ_INTERVAL: FiniteDuration = 1.second

  /** Real etcd environment used to verify persistence and failure recovery. */
  private val etcd: EtcdTestEnvironment = EtcdTestEnvironment.create()

  override def afterAll(): Unit = etcd.close()

  /** Creates an independent clock and context for each publisher. */
  private def createContext(): FakeSequentialExecutionContext = {
    val sec: FakeSequentialExecutionContext =
      FakeSequentialExecutionContext.create("membership-driver-test")
    sec.advanceBySync(1.second)
    sec
  }

  /** Starts the driver with periodic membership reads and writes. */
  private def startDriver(
      client: EtcdClient,
      sec: FakeSequentialExecutionContext,
      readInterval: FiniteDuration = READ_INTERVAL,
      writeInterval: FiniteDuration = WRITE_INTERVAL): AssignerMembershipDriver =
    AssignerMembershipDriver.createAndStart(
      ASSIGNER_INFO,
      STORE_INCARNATION,
      writeInterval,
      readInterval,
      EtcdAssignerMembershipStore.create(client),
      sec
    )

  /** Reads and writes share a timer, so this wait requires only one of them to repeat. */
  private def awaitNextAttempt(sec: FakeSequentialExecutionContext): Unit = {
    AssertionWaiter("Driver scheduled the next attempt", ecOpt = Some(sec)).await {
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
  }

  /** Counts completed writes in `namespace`, including conflicts and failures. */
  private def getCompletedWriteCount(namespace: KeyNamespace): Int =
    MetricUtils.getHistogramCount(
      CollectorRegistry.defaultRegistry,
      "dicer_etcd_client_op_latency",
      Map("keyNamespace" -> namespace.value)
    )

  /** Reads the local row through the client, including its persisted version and empty value. */
  private def assertRow(client: EtcdClient, expectedVersion: Version): Unit = {
    val read: ReadResponse = TestUtils.awaitResult(client.read(ASSIGNER_KEY), 10.seconds)
    assertResult(Seq(expectedVersion))(read.values.map(_.version))
    assertResult(Seq(ByteString.EMPTY))(read.values.map(_.value))
  }

  /** Returns the timestamp version expected at the current fake time. */
  private def currentVersion(sec: FakeSequentialExecutionContext): Version =
    Version(STORE_INCARNATION.value, sec.getClock.instant().toEpochMilli)

  test("An empty membership is successfully published") {
    // Test plan: Hold the driver's first commit so the initial read sees an empty namespace.
    // Verify that the driver publishes that empty set to a subscriber.
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-blocked-write")
    etcd.initializeStore(namespace)
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(namespace))

    // Accessed only on sec.
    var notifications = Vector.empty[Set[AssignerInfo]]
    val callback = new ValueStreamCallback[Set[AssignerInfo]](sec) {
      override protected def onSuccess(assigners: Set[AssignerInfo]): Unit = {
        notifications :+= assigners
      }
    }
    jetcdWrapper.setBlockCommits(true)
    val subscription: Cancellable = startDriver(client, sec).getMembershipWatchCell.watch(callback)
    try {
      AssertionWaiter("Subscriber receives the empty membership", ecOpt = Some(sec)).await {
        assertResult(Vector(Set.empty[AssignerInfo]))(notifications)
      }
    } finally {
      subscription.cancel(Status.CANCELLED)
      jetcdWrapper.setBlockCommits(false)
    }
  }

  test("The membership watch retains the last successful read across failures") {
    // Test plan: Fail the first read, recover and read a peer, then fail the following read.
    // The watch should stay unset until recovery and retain the peer through the later failure.
    val sec: FakeSequentialExecutionContext = createContext()
    val config = EtcdClient.Config(KeyNamespace("membership-read-recovery"))
    val writer: EtcdAssignerMembershipStore =
      EtcdAssignerMembershipStore.create(etcd.createEtcdClientAndInitializeStore(config))
    val peer: AssignerInfo = ASSIGNER_INFO.copy(uuid = UUID.randomUUID())
    assert(
      TestUtils
        .awaitResult(writer.write(peer, currentVersion(sec), None), 10.seconds)
        .isInstanceOf[WriteResponse.Committed]
    )
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, config)
    jetcdWrapper.startFailingGets(Status.UNAVAILABLE.asException())
    // The initial creation conflicts with the peer's watermark. Only reads retry in this test.
    val driver: AssignerMembershipDriver =
      startDriver(client, sec, writeInterval = TickerTime.MAX_FINITE_DURATION)
    val membershipCell: WatchValueCell.Consumer[Set[AssignerInfo]] = driver.getMembershipWatchCell
    awaitNextAttempt(sec)
    assertResult(None)(membershipCell.getLatestValueOpt)

    jetcdWrapper.stopFailingGets()
    sec.advanceBySync(READ_INTERVAL)
    AssertionWaiter("Recovered read publishes the peer").await {
      assertResult(Some(Set(peer)))(membershipCell.getLatestValueOpt)
    }

    jetcdWrapper.startFailingGets(Status.UNAVAILABLE.asException())
    sec.advanceBySync(READ_INTERVAL)
    awaitNextAttempt(sec)
    assertResult(Some(Set(peer)))(membershipCell.getLatestValueOpt)
  }

  test("The driver creates membership and updates it only at the scheduled interval") {
    // Test plan: Start the driver against real etcd and inspect the created identity and empty
    // value. Verify no extra writes complete while time is stationary or before the deadline.
    // Then reach the deadline and require exactly one timestamped update.
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-scheduled-update")
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace))
    val initial: Version = currentVersion(sec)
    val completedWrites = ChangeTracker(() => getCompletedWriteCount(namespace))
    startDriver(client, sec, readInterval = TickerTime.MAX_FINITE_DURATION)
    // The write metric precedes the driver's callback; wait for it to schedule the next attempt.
    AssertionWaiter("Initial membership write completes").await {
      assertResult(1)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, initial)

    // Verify no extra writes complete before the deadline.
    sec.advanceBySync(9.seconds)
    assertResult(1)(completedWrites.totalChange())

    // Verify the write completes at the deadline with a timestamp version.
    sec.advanceBySync(1.second)
    AssertionWaiter("Scheduled membership update completes").await {
      assertResult(2)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, currentVersion(sec))
  }

  test("Creation conflicts teach the driver the watermark for its next scheduled write") {
    // Test plan: Seed another identity to advance the namespace watermark. The driver's first
    // creation must conflict without an immediate retry. The next interval must create above the
    // returned watermark.
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-create-conflict")
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace))
    // Have the other assigner write a row to the namespace. This will advance the watermark.
    val otherAssigner: AssignerInfo = ASSIGNER_INFO.copy(uuid = UUID.randomUUID())
    val watermark: Version = TestUtils.awaitResult(
      EtcdAssignerMembershipStore
        .create(client)
        .write(otherAssigner, currentVersion(sec), previousVersionOpt = None),
      10.seconds
    ) match {
      case WriteResponse.Committed(Some(version: Version)) => version
      case other: WriteResponse =>
        fail(s"Expected a committed creation with a watermark, got $other")
    }

    // Start the driver and verify that its first write fails.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount(namespace))
    startDriver(client, sec, readInterval = TickerTime.MAX_FINITE_DURATION)
    AssertionWaiter("Conflicting membership creation completes").await {
      assertResult(1)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assert(TestUtils.awaitResult(client.read(ASSIGNER_KEY), 10.seconds).values.isEmpty)

    // Another write interval passing should help it complete successfully.
    sec.advanceBySync(WRITE_INTERVAL)
    AssertionWaiter("Membership creation above the watermark completes").await {
      assertResult(2)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, Version(STORE_INCARNATION.value, watermark.lowBits.value + 1))
  }

  test("A failed store future reaches the state machine and defers work until the next interval") {
    // Test plan: Fail the initial creation through the real client's transport. Clear the error
    // after the result is handled and verify creation waits until the next scheduled interval.
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-create-retry")
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(namespace))
    TestUtils.awaitResult(client.initializeVersionHighWatermarkUnsafe(Version.MIN), 10.seconds)

    // Start the driver and verify that the transport failure prevents creation.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount(namespace))
    jetcdWrapper.startFailingCommits(Status.UNAVAILABLE.asException())
    try {
      startDriver(client, sec, readInterval = TickerTime.MAX_FINITE_DURATION)
      AssertionWaiter("Failed membership creation completes").await {
        assertResult(1)(completedWrites.totalChange())
        assertResult(1)(sec.pendingScheduledCount("advance"))
      }
    } finally {
      jetcdWrapper.stopFailingCommits()
    }
    assert(TestUtils.awaitResult(client.read(ASSIGNER_KEY), 10.seconds).values.isEmpty)

    // Verify no retry completes before the deadline after the transport recovers.
    sec.advanceBySync(9.seconds)
    assertResult(1)(completedWrites.totalChange())

    // Reaching the deadline should create the row with a timestamp version.
    sec.advanceBySync(1.second)
    AssertionWaiter("Membership creation recovers at the scheduled interval").await {
      assertResult(2)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, currentVersion(sec))
  }

  test("A watermark-advancing update failure is recovered at the following interval") {
    // Test plan: Move the clock beyond the namespace watermark after a successful creation.
    // EtcdClient advances the watermark and fails the update with INTERNAL. The next attempt
    // should succeed with its new timestamp version, since EtcdClient advances the watermark
    // by an additional hour (well past our write interval).
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-watermark-update")
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace))
    val initial: Version = currentVersion(sec)

    // Start the driver and verify that its first write succeeds.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount(namespace))
    startDriver(client, sec, readInterval = TickerTime.MAX_FINITE_DURATION)
    AssertionWaiter("Initial membership write completes").await {
      assertResult(1)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, initial)

    // Move beyond the watermark so the update advances it and fails without changing the row.
    sec.advanceBySync(2.hours)
    AssertionWaiter("Watermark-advancing update failure completes").await {
      assertResult(2)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, initial)

    // The following interval should update the row with a timestamp version.
    sec.advanceBySync(WRITE_INTERVAL)
    AssertionWaiter("Membership update recovers at the following interval").await {
      assertResult(3)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    assertRow(client, currentVersion(sec))
  }

  test("The row's version stops advancing after a termination notice") {
    // Test plan: Verify that sendTerminationNotice stops membership writes. Verify this by
    // waiting for a creation and one scheduled update, sending the notice, and requiring that
    // the pending wakeup is cancelled. Several later intervals must complete no writes and must
    // leave the row's version unchanged.
    val sec: FakeSequentialExecutionContext = createContext()
    val namespace = KeyNamespace("membership-termination")
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace))
    val completedWrites = ChangeTracker(() => getCompletedWriteCount(namespace))
    val driver: AssignerMembershipDriver =
      startDriver(client, sec, readInterval = TickerTime.MAX_FINITE_DURATION)
    AssertionWaiter("Initial membership write completes").await {
      assertResult(1)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }

    // Verify the version advances at the next interval.
    sec.advanceBySync(WRITE_INTERVAL)
    AssertionWaiter("Scheduled membership update completes").await {
      assertResult(2)(completedWrites.totalChange())
      assertResult(1)(sec.pendingScheduledCount("advance"))
    }
    val lastVersion: Version = currentVersion(sec)
    assertRow(client, lastVersion)

    // The notice should cancel the pending wakeup for the next update.
    driver.sendTerminationNotice()
    AssertionWaiter("Termination notice cancels the next update").await {
      assertResult(0)(sec.pendingScheduledCount("advance"))
    }

    // Later intervals should not write, so the row keeps its last version.
    for (_ <- 0 until 3) {
      sec.advanceBySync(WRITE_INTERVAL)
    }
    assertResult(2)(completedWrites.totalChange())
    assertResult(0)(sec.pendingScheduledCount("advance"))
    assertRow(client, lastVersion)
  }
}
