package com.databricks.dicer.assigner

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.collection.SortedMap
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt

import com.databricks.caching.util.{
  EtcdClient,
  EtcdTestEnvironment,
  FakeSequentialExecutionContext,
  InterposingJetcdWrapper,
  TestUtils
}
import com.databricks.caching.util.EtcdClient.{
  DeleteResponse,
  KeyNamespace,
  Version,
  VersionedValue,
  WriteResponse
}
import com.databricks.caching.util.EtcdClient.WriteResponse.KeyState
import com.google.protobuf.ByteString
import com.databricks.dicer.assigner.EtcdAssignerMembershipStore.AssignerMembershipSnapshot
import com.databricks.testing.DatabricksTest
import io.grpc.{Status, StatusException}

/** Tests membership writes, namespace snapshots, and conditional deletions against real etcd. */
class EtcdAssignerMembershipStoreSuite extends DatabricksTest {

  /** Assigner identity whose membership row is created and updated. */
  private val ASSIGNER_INFO: AssignerInfo = AssignerInfo(
    UUID.fromString("abcdef01-1234-5678-9abc-0123456789ab"),
    new URI("https://assigner.example.com:1234")
  )

  /** Expected logical key for ASSIGNER_INFO. */
  private val ASSIGNER_KEY: String =
    "abcdef01-1234-5678-9abc-0123456789ab/https://assigner.example.com:1234"

  /** Second assigner identity used to verify independent membership rows. */
  private val OTHER_ASSIGNER_INFO: AssignerInfo = AssignerInfo(
    UUID.fromString("fedcba98-7654-3210-fedc-ba9876543210"),
    new URI("https://other-assigner.example.com:5678")
  )

  /** Expected logical key for OTHER_ASSIGNER_INFO. */
  private val OTHER_ASSIGNER_KEY: String =
    "fedcba98-7654-3210-fedc-ba9876543210/https://other-assigner.example.com:5678"

  /** Namespace used by all stores in this suite. */
  private val NAMESPACE: KeyNamespace = KeyNamespace("test-assigner-membership")

  /** Initial row version used by tests in incarnation zero. */
  private val INITIAL_VERSION: Version = Version(0, 1000L)

  /** Supplies the fake clock for clients with interposed transactions. */
  private val sec: FakeSequentialExecutionContext =
    FakeSequentialExecutionContext.create("membership-store-test")

  /** Real etcd environment, cleared before each test and closed after the suite. */
  private val etcd: EtcdTestEnvironment = EtcdTestEnvironment.create()

  override def beforeEach(): Unit = etcd.deleteAll()
  override def afterAll(): Unit = etcd.close()

  /**
   * Creates a client for NAMESPACE after initializing its store's version high watermark to
   * Version.MIN, with both high and low bits set to zero.
   */
  private def createClient(): EtcdClient =
    etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

  /** Commits a creation and returns the namespace watermark reported by the client. */
  private def createRow(store: EtcdAssignerMembershipStore, version: Version): Version = {
    TestUtils.awaitResult(
      store.write(ASSIGNER_INFO, version, previousVersionOpt = None),
      10.seconds
    ) match {
      case WriteResponse.Committed(Some(watermark)) => watermark
      case result => fail(s"Expected committed creation with a watermark, got $result")
    }
  }

  /** Checks the persisted membership row independently of the store's decoding. */
  private def assertRow(client: EtcdClient, key: String, expectedVersion: Version): Unit = {
    val rows = TestUtils.awaitResult(client.readNamespace(), 10.seconds).values
    assertResult(Seq(VersionedValue(expectedVersion, ByteString.EMPTY)))(rows(key))
  }

  test("Store uses AssignerInfo keys with empty values and caller-supplied versions") {
    // Test plan: Create a row with an explicit version, then read its expected logical key
    // independently to verify the persisted version and empty value.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    createRow(store, version = INITIAL_VERSION)
    assertRow(client, ASSIGNER_KEY, INITIAL_VERSION)
  }

  test("Store rejects zero-version creations and accepts a positive version") {
    // Test plan: Attempt creation at Version.MIN and verify that its future fails without changing
    // etcd. Then create the row at the smallest positive version and read it back.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    val before: SortedMap[String, String] = etcd.getAll()

    // Invalid versions must fail without creating the row or advancing the namespace watermark.
    val invalidCreation: Future[WriteResponse] =
      store.write(ASSIGNER_INFO, Version.MIN, previousVersionOpt = None)
    intercept[IllegalArgumentException] { TestUtils.awaitResult(invalidCreation, 10.seconds) }
    assertResult(before)(etcd.getAll())

    // A positive version should still create the row successfully.
    val firstVersion: Version = Version(0, 1L)
    createRow(store, version = firstVersion)
    assertRow(client, ASSIGNER_KEY, firstVersion)
  }

  test("Store rejects non-increasing update versions and accepts a higher update version") {
    // Test plan: Create a row and try updates with its correct predecessor. Lower and equal
    // versions must fail through the returned futures without changing the row; a higher version
    // must persist.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    createRow(store, version = INITIAL_VERSION)

    // Lower and equal versions fail and leave the original version intact.
    val lowerUpdate: Future[WriteResponse] =
      store.write(ASSIGNER_INFO, Version(0, 999L), Some(INITIAL_VERSION))
    intercept[IllegalArgumentException] { TestUtils.awaitResult(lowerUpdate, 10.seconds) }
    val equalUpdate: Future[WriteResponse] =
      store.write(ASSIGNER_INFO, INITIAL_VERSION, Some(INITIAL_VERSION))
    intercept[IllegalArgumentException] { TestUtils.awaitResult(equalUpdate, 10.seconds) }
    assertRow(client, ASSIGNER_KEY, INITIAL_VERSION)

    // A higher version commits against the same predecessor.
    val higherVersion: Version = Version(0, 2000L)
    assertResult(WriteResponse.Committed(None))(
      TestUtils
        .awaitResult(store.write(ASSIGNER_INFO, higherVersion, Some(INITIAL_VERSION)), 10.seconds)
    )
    assertRow(client, ASSIGNER_KEY, higherVersion)
  }

  test("Two stores write independent assigner rows in the same namespace") {
    // Test plan: Use separate clients and stores sharing one etcd namespace to create two
    // assigner rows. Update A first, then B with a version above its own predecessor but below A's
    // version. Read both rows after creation and updates to verify independent versions and empty
    // values.
    val clientA: EtcdClient = createClient()
    val clientB: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val storeA: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientA)
    val storeB: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientB)
    val watermark: Version = createRow(storeA, version = INITIAL_VERSION)
    val otherVersion: Version = Version(watermark.highBits, watermark.lowBits.value + 1)

    // B's creation must exceed the namespace watermark returned by A's creation.
    TestUtils.awaitResult(
      storeB.write(OTHER_ASSIGNER_INFO, otherVersion, previousVersionOpt = None),
      10.seconds
    ) match {
      case WriteResponse.Committed(Some(_)) => ()
      case result => fail(s"Expected committed creation with a watermark, got $result")
    }

    // Read through the opposite clients to verify that both identities have distinct stored rows.
    assertRow(clientB, ASSIGNER_KEY, INITIAL_VERSION)
    assertRow(clientA, OTHER_ASSIGNER_KEY, otherVersion)

    // Updates are ordered per row: commit A first, then B at a version below A's committed version.
    val updatedVersionA: Version = Version(otherVersion.highBits, otherVersion.lowBits.value + 2)
    val updatedVersionB: Version = Version(otherVersion.highBits, otherVersion.lowBits.value + 1)
    assertResult(WriteResponse.Committed(None))(
      TestUtils.awaitResult(
        storeA.write(ASSIGNER_INFO, updatedVersionA, Some(INITIAL_VERSION)),
        10.seconds
      )
    )
    assertResult(WriteResponse.Committed(None))(
      TestUtils.awaitResult(
        storeB.write(OTHER_ASSIGNER_INFO, updatedVersionB, Some(otherVersion)),
        10.seconds
      )
    )

    // Each row must retain its own updated version and empty value after both updates commit.
    assertRow(clientB, ASSIGNER_KEY, updatedVersionA)
    assertRow(clientA, OTHER_ASSIGNER_KEY, updatedVersionB)
  }

  test("A higher incarnation commits and rejects lower-incarnation creations and updates") {
    // Test plan: Commit a row in a higher incarnation, then use another store to attempt a
    // lower-incarnation creation and updates with current and stale predecessors. Larger low bits
    // must not let these attempts commit. Verify the persisted row and absent second row.
    val clientA: EtcdClient = createClient()
    val clientB: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val storeA: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientA)
    val storeB: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientB)
    val higherVersion: Version = Version(1, 1L)
    val watermark: Version = createRow(storeA, version = higherVersion)
    val lowerVersion: Version = Version(0, 10000L)

    // B's older incarnation cannot create a row or update A's row with either predecessor.
    assertResult(WriteResponse.OccFailure(KeyState.Absent(watermark)))(
      TestUtils.awaitResult(
        storeB.write(OTHER_ASSIGNER_INFO, lowerVersion, previousVersionOpt = None),
        10.seconds
      )
    )
    intercept[IllegalArgumentException] {
      TestUtils.awaitResult(
        storeB.write(ASSIGNER_INFO, lowerVersion, Some(higherVersion)),
        10.seconds
      )
    }
    assertResult(WriteResponse.OccFailure(KeyState.Present(higherVersion, watermark)))(
      TestUtils.awaitResult(
        storeB.write(ASSIGNER_INFO, lowerVersion, Some(INITIAL_VERSION)),
        10.seconds
      )
    )

    // None of B's attempts may change A's row or create the second row.
    val rows = TestUtils.awaitResult(clientA.readNamespace(), 10.seconds).values
    assertResult(Map(ASSIGNER_KEY -> Seq(VersionedValue(higherVersion, ByteString.EMPTY))))(rows)
  }

  test("Store propagates INTERNAL errors and OCC failures to the caller") {
    // Test plan: Try an update with the wrong predecessor, then one above the namespace watermark.
    // Verify that the full OCC response and INTERNAL failure reach the caller and that neither
    // attempt changes the stored row.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    val watermark: Version = createRow(store, version = INITIAL_VERSION)
    val next: Version = Version(0, 2000L)

    // A mismatched predecessor returns the current row version and watermark.
    assertResult(WriteResponse.OccFailure(KeyState.Present(INITIAL_VERSION, watermark)))(
      TestUtils.awaitResult(store.write(ASSIGNER_INFO, next, Some(Version(0, 999L))), 10.seconds)
    )

    // An update beyond the watermark fails with INTERNAL after EtcdClient advances the watermark.
    val beyondWatermark: Version = Version(watermark.highBits, watermark.lowBits.value + 1)
    val error: StatusException = intercept[StatusException] {
      TestUtils.awaitResult(
        store.write(ASSIGNER_INFO, beyondWatermark, Some(INITIAL_VERSION)),
        10.seconds
      )
    }
    assertResult(Status.Code.INTERNAL)(error.getStatus.getCode)
    assertRow(client, ASSIGNER_KEY, INITIAL_VERSION)
  }

  test("An update fails when the namespace watermark is missing") {
    // Test plan: Create a row, remove its namespace watermark, then update with the correct
    // predecessor. Require DATA_LOSS and unchanged stored data, including the missing watermark.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    createRow(store, version = INITIAL_VERSION)
    etcd.deleteAllWithPrefix(s"${NAMESPACE.value}/__version_high_watermark".getBytes(UTF_8))
    val before: SortedMap[String, String] = etcd.getAll()
    val error: StatusException = intercept[StatusException] {
      TestUtils.awaitResult(
        store.write(ASSIGNER_INFO, Version(0, 2000L), Some(INITIAL_VERSION)),
        10.seconds
      )
    }
    assertResult(Status.Code.DATA_LOSS)(error.getStatus.getCode)
    assertResult(before)(etcd.getAll())
  }

  test("Concurrent updates with the same predecessor commit exactly once") {
    // Test plan: Hold one update while a competing update commits through another client.
    // The held update must report the winner's version and watermark, preserving its empty value.
    val clientA: EtcdClient = createClient()
    val storeA: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientA)
    val watermark: Version = createRow(storeA, version = INITIAL_VERSION)

    // clientB will use an interposing jetcd wrapper, allowing us to block its commits.
    val (clientB, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(NAMESPACE))
    val storeB: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(clientB)
    val winner: Version = Version(0, 2000L)

    // Block B until A's commit succeeds, guaranteeing that A wins and B's predecessor is stale.
    jetcdWrapper.setBlockCommits(blockCommits = true)
    val pendingUpdate: Future[WriteResponse] =
      storeB.write(ASSIGNER_INFO, Version(0, 2001L), Some(INITIAL_VERSION))
    try {
      assertResult(WriteResponse.Committed(None))(
        TestUtils
          .awaitResult(storeA.write(ASSIGNER_INFO, winner, Some(INITIAL_VERSION)), 10.seconds)
      )
      assert(!pendingUpdate.isCompleted)
    } finally {
      jetcdWrapper.setBlockCommits(blockCommits = false)
    }
    assertResult(WriteResponse.OccFailure(KeyState.Present(winner, watermark)))(
      TestUtils.awaitResult(pendingUpdate, 10.seconds)
    )

    // Verify that A's commit succeeded and B's predecessor is stale.
    assertRow(clientA, ASSIGNER_KEY, winner)
  }

  test("Delete removes only the assigner row matching the identity and version") {
    // Test plan: Create two assigners with the same UUID and different URIs. Delete the second
    // with the first row's version, then its own. Check the surviving membership and its snapshot
    // revision against etcd, and repeat the delete to verify that the row is absent.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    val watermark: Version = createRow(store, version = INITIAL_VERSION)
    val otherAssigner: AssignerInfo = ASSIGNER_INFO.copy(uri = OTHER_ASSIGNER_INFO.uri)
    val otherVersion: Version = Version(watermark.highBits, watermark.lowBits.value + 1)
    TestUtils.awaitResult(store.write(otherAssigner, otherVersion, None), 10.seconds)

    assertResult(DeleteResponse.OccFailure(otherVersion))(
      TestUtils.awaitResult(store.delete(otherAssigner, INITIAL_VERSION), 10.seconds)
    )
    assertResult(DeleteResponse.Deleted)(
      TestUtils.awaitResult(store.delete(otherAssigner, otherVersion), 10.seconds)
    )
    val revision: Long = TestUtils.awaitResult(client.readNamespace(), 10.seconds).revision
    assertResult(AssignerMembershipSnapshot(revision, Map(ASSIGNER_INFO -> INITIAL_VERSION)))(
      TestUtils.awaitResult(store.readMemberships(), 10.seconds)
    )
    assertResult(DeleteResponse.AlreadyAbsent)(
      TestUtils.awaitResult(store.delete(otherAssigner, otherVersion), 10.seconds)
    )
  }

  test("Delete reports a synchronous client error through its future") {
    // Test plan: A null version fails during request construction, before etcd sees a transaction.
    // The caller must still receive a future, and the existing row must be unchanged.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    createRow(store, INITIAL_VERSION)

    val deletion: Future[DeleteResponse] = store.delete(ASSIGNER_INFO, expectedVersion = null)
    intercept[NullPointerException] { TestUtils.awaitResult(deletion, 10.seconds) }
    assertRow(client, ASSIGNER_KEY, INITIAL_VERSION)
  }

  test("Read memberships returns an empty snapshot for an empty namespace") {
    // Test plan: Read a namespace whose watermark is initialized but which holds no rows. The
    // snapshot must contain no memberships.
    val store: EtcdAssignerMembershipStore =
      EtcdAssignerMembershipStore.create(createClient())
    assert(TestUtils.awaitResult(store.readMemberships(), 10.seconds).memberships.isEmpty)
  }

  test("Write and read memberships round-trips a row successfully") {
    // Test plan: Create two rows, one whose URI contains path separators, and read them in one
    // snapshot. Each decoded AssignerInfo must map to the version of its own row.
    val store: EtcdAssignerMembershipStore =
      EtcdAssignerMembershipStore.create(createClient())
    val watermark: Version = createRow(store, version = INITIAL_VERSION)
    val otherAssigner: AssignerInfo = AssignerInfo(
      UUID.fromString("12345678-9abc-def0-1234-56789abcdef0"),
      new URI("https://other-assigner.example.com:5678/v1")
    )
    // Creations must exceed the watermark returned by the first creation.
    val otherVersion: Version = Version(watermark.highBits, watermark.lowBits.value + 1)
    assert(
      TestUtils
        .awaitResult(store.write(otherAssigner, otherVersion, None), 10.seconds)
        .isInstanceOf[WriteResponse.Committed]
    )

    assertResult(
      Map(ASSIGNER_INFO -> INITIAL_VERSION, otherAssigner -> otherVersion)
    )(TestUtils.awaitResult(store.readMemberships(), 10.seconds).memberships)
  }

  test("Read memberships returns every row from only the configured namespace") {
    // Test plan: Write multiple rows to each of two namespaces with a shared name prefix.
    // Include the same assigner in both namespaces at different versions and another assigner
    // unique to each namespace. Each read must return exactly its namespace's memberships.
    val storeA: EtcdAssignerMembershipStore =
      EtcdAssignerMembershipStore.create(createClient())
    val storeB: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(
      etcd.createEtcdClientAndInitializeStore(
        EtcdClient.Config(KeyNamespace("test-assigner-membership-other"))
      )
    )
    val initialVersionB: Version = Version(0, 2000L)
    val watermarkA: Version = createRow(storeA, version = INITIAL_VERSION)
    val watermarkB: Version = createRow(storeB, version = initialVersionB)
    val otherVersionA: Version = Version(watermarkA.highBits, watermarkA.lowBits.value + 1)
    val otherVersionB: Version = Version(watermarkB.highBits, watermarkB.lowBits.value + 1)
    val otherAssignerB: AssignerInfo =
      OTHER_ASSIGNER_INFO.copy(uri = new URI("https://namespace-b.example.com:5678"))
    assert(
      TestUtils
        .awaitResult(storeA.write(OTHER_ASSIGNER_INFO, otherVersionA, None), 10.seconds)
        .isInstanceOf[WriteResponse.Committed]
    )
    assert(
      TestUtils
        .awaitResult(storeB.write(otherAssignerB, otherVersionB, None), 10.seconds)
        .isInstanceOf[WriteResponse.Committed]
    )

    assertResult(Map(ASSIGNER_INFO -> INITIAL_VERSION, OTHER_ASSIGNER_INFO -> otherVersionA))(
      TestUtils.awaitResult(storeA.readMemberships(), 10.seconds).memberships
    )
    assertResult(Map(ASSIGNER_INFO -> initialVersionB, otherAssignerB -> otherVersionB))(
      TestUtils.awaitResult(storeB.readMemberships(), 10.seconds).memberships
    )
  }

  test("Read memberships fails with DATA_LOSS for a malformed membership key") {
    // Test plan: Write and read a valid membership row, then add a malformed `uuid/uri` key
    // through the client. Reading both rows must fail with DATA_LOSS rather than returning a
    // partial snapshot containing only the valid membership.
    val client: EtcdClient = createClient()
    val store: EtcdAssignerMembershipStore = EtcdAssignerMembershipStore.create(client)
    val watermark: Version = createRow(store, version = INITIAL_VERSION)
    assertResult(Map(ASSIGNER_INFO -> INITIAL_VERSION))(
      TestUtils.awaitResult(store.readMemberships(), 10.seconds).memberships
    )

    val malformedVersion: Version = Version(watermark.highBits, watermark.lowBits.value + 1)
    assert(
      TestUtils
        .awaitResult(
          client.write(
            "not-a-uuid/https://assigner.example.com",
            malformedVersion,
            ByteString.EMPTY,
            None
          ),
          10.seconds
        )
        .isInstanceOf[WriteResponse.Committed]
    )

    val error: StatusException = intercept[StatusException] {
      TestUtils.awaitResult(store.readMemberships(), 10.seconds)
    }
    assertResult(Status.Code.DATA_LOSS)(error.getStatus.getCode)
  }
}
