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
  EtcdClient,
  EtcdTestEnvironment,
  FakeSequentialExecutionContext,
  InterposingJetcdWrapper,
  MetricUtils,
  TestUtils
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

  /** Isolates driver membership rows from other etcd test data. */
  private val NAMESPACE: KeyNamespace = KeyNamespace("test-membership-driver")

  /** Incarnation shared by the driver's writes and expected row versions. */
  private val STORE_INCARNATION: Incarnation = Incarnation(2)

  /** Delay between a write response and the next scheduled attempt. */
  private val WRITE_INTERVAL: FiniteDuration = 10.seconds

  /** Real etcd environment used to verify persistence and failure recovery. */
  private val etcd: EtcdTestEnvironment = EtcdTestEnvironment.create()

  override def beforeEach(): Unit = etcd.deleteAll()
  override def afterAll(): Unit = etcd.close()

  /** Creates an independent clock and context for each publisher. */
  private def createContext(): FakeSequentialExecutionContext = {
    val sec: FakeSequentialExecutionContext =
      FakeSequentialExecutionContext.create("membership-driver-test")
    sec.advanceBySync(1.second)
    sec
  }

  /** Starts the driver with a real stateless store. */
  private def startDriver(
      client: EtcdClient,
      sec: FakeSequentialExecutionContext): AssignerMembershipDriver =
    AssignerMembershipDriver.createAndStart(
      ASSIGNER_INFO,
      STORE_INCARNATION,
      WRITE_INTERVAL,
      EtcdAssignerMembershipStore.create(client),
      sec
    )

  /** Counts completed writes in this namespace, including conflicts and failures. */
  private def getCompletedWriteCount(): Int =
    MetricUtils.getHistogramCount(
      CollectorRegistry.defaultRegistry,
      "dicer_etcd_client_op_latency",
      Map("keyNamespace" -> NAMESPACE.value)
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

  test("The driver creates membership and updates it only at the scheduled interval") {
    // Test plan: Start the driver against real etcd and inspect the created identity and empty
    // value. Verify no extra writes complete while time is stationary or before the deadline.
    // Then reach the deadline and require exactly one timestamped update.
    val sec: FakeSequentialExecutionContext = createContext()
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val initial: Version = currentVersion(sec)
    val completedWrites = ChangeTracker(() => getCompletedWriteCount())
    startDriver(client, sec)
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
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    // Have the other assigner write a row to the namespace. This will advance the watermark.
    val otherAssigner: AssignerInfo = ASSIGNER_INFO.copy(uuid = UUID.randomUUID())
    val watermark: Version = TestUtils.awaitResult(
      EtcdAssignerMembershipStore
        .create(client)
        .write(otherAssigner, currentVersion(sec), previousVersionOpt = None),
      10.seconds
    ) match {
      case WriteResponse.Committed(Some(version)) => version
      case other => fail(s"Expected a committed creation with a watermark, got $other")
    }

    // Start the driver and verify that its first write fails.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount())
    startDriver(client, sec)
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
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(NAMESPACE))
    TestUtils.awaitResult(client.initializeVersionHighWatermarkUnsafe(Version.MIN), 10.seconds)

    // Start the driver and verify that the transport failure prevents creation.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount())
    jetcdWrapper.startFailingCommits(Status.UNAVAILABLE.asException())
    try {
      startDriver(client, sec)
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
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val initial: Version = currentVersion(sec)

    // Start the driver and verify that its first write succeeds.
    val completedWrites = ChangeTracker(() => getCompletedWriteCount())
    startDriver(client, sec)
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
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val completedWrites = ChangeTracker(() => getCompletedWriteCount())
    val driver: AssignerMembershipDriver = startDriver(client, sec)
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
