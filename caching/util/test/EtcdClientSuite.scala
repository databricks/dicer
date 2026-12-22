package com.databricks.caching.util

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CompletionException
import scala.collection.{SortedMap, mutable}
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import io.grpc.{Status, StatusException, StatusRuntimeException}
import io.prometheus.client.CollectorRegistry
import io.etcd.jetcd
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.api.RangeResponse
import io.etcd.jetcd.kv.GetResponse
import io.grpc.{
  Status => JetcdStatus,
  StatusRuntimeException => JetcdStatusRuntimeException
}
import com.databricks.caching.util.MetricUtils.ChangeTracker
import com.databricks.caching.util.TestUtils.assertThrow
import com.google.protobuf.ByteString
import com.databricks.caching.util.EtcdClient.WriteResponse.KeyState
import com.databricks.caching.util.EtcdClient.{
  DeleteResponse,
  JetcdWrapper,
  JetcdWrapperImpl,
  NamespaceReadResponse,
  Version,
  VersionedValue,
  WatchArgs,
  WatchEvent,
  WriteResponse
}
import com.databricks.rpc.DatabricksServerWrapper
import com.databricks.testing.DatabricksTest

class EtcdClientSuite extends DatabricksTest {
  private val ARBITRARY_NON_NEGATIVE_VALUE: Long = 3

  private val NAMESPACE = EtcdClient.KeyNamespace("test-namespace")

  private val WATCH_ARGS: WatchArgs =
    WatchArgs(key = "key", backupPollingInterval = 30.seconds, watchDuration = Duration.Inf)

  private val etcd = EtcdTestEnvironment.create()

  private val jetcdClient: jetcd.Client =
    EtcdClient.createJetcdClient(Seq(etcd.endpoint), None)

  private val sec = SequentialExecutionContext.createWithDedicatedPool(
    name = "EtcdClientSuite",
    alertOwnerTeam = AlertOwnerTeam.CACHING_TEAM_NAME
  )

  override def beforeEach(): Unit = {
    etcd.deleteAll()
  }

  override def afterAll(): Unit = {
    etcd.close()
  }

  /** Converts the given string to its UTF-8 byte encoding. */
  private def bytes(s: String): ByteString = ByteString.copyFromUtf8(s)

  /** Converts the given string to its UTF-8 ByteSequence encoding. */
  private def byteSequence(s: String): ByteSequence = ByteSequence.from(s, UTF_8)

  /**
   * Awaits `future`, which must fail with a `grpc_shaded` [[StatusRuntimeException]] with the code
   * and description of `expected`.
   */
  private def assertFailsWithStatus(future: Future[_], expected: Status): Unit = {
    val exception: StatusRuntimeException =
      assertThrow[StatusRuntimeException](expected.getDescription) {
        Await.result(future, Duration.Inf)
      }
    assert(exception.getStatus.getCode == expected.getCode)
    assert(exception.getStatus.getDescription == expected.getDescription)
  }

  /** Verifies that a watch reports DATA_LOSS for a malformed key present at startup. */
  private def assertWatchRejectsMalformedInitialKey(malformedKey: String): Unit = {
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    jetcdClient.getKVClient.put(byteSequence(malformedKey), byteSequence("opaque value")).get()

    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the malformed key error").await {
      val log: Vector[StatusOr[WatchEvent]] = callback.getLog
      assert(log.size == 1)
      assert(log.head.status.getCode == Status.DATA_LOSS.getCode)
      assert(log.head.status.getDescription == s"Data corruption: malformed key: $malformedKey")
    }
  }

  /**
   * Calls `client.write(key, version, value, previousVersion)` and awaits successful
   * completion of the write. The write may succeed in one of two ways:
   *  1. Directly! `client.write()` may yield [[WriteResponse.Committed]].
   *  2. The attempt may yield an OCC failure due to internal retries, where the first attempt
   *     actually succeeded but where the jetcd client believes it failed. When jetcd retries the
   *     write, it looks like an OCC failure because the current version of the object in the store
   *     is `version` instead of `previousVersion`. If the test sees
   *     `OccFailure(KeyState.Present(version))`, it verifies by reading directly from etcd that the
   *     write plausibly succeeded by checking that etcd contains the requested version and value.
   */
  private def awaitSuccessfulWrite(
      client: EtcdClient,
      key: String,
      version: Version,
      value: String,
      previousVersionOpt: Option[Version]): Unit = {
    val future: Future[WriteResponse] =
      client.write(key, version, bytes(value), previousVersionOpt)
    val writeResponse: WriteResponse = Await.result(future, Duration.Inf)
    val possibleSpuriousOccFailure: Boolean = writeResponse match {
      case WriteResponse.Committed(_) =>
        false
      case WriteResponse.OccFailure(WriteResponse.KeyState.Present(actualVersion: Version, _))
          if actualVersion == version =>
        // It's likely this is a spurious OCC failure due to a retry after a false error. We will
        // read the affected rows to figure out if the write actually succeeded below.
        logger.info("Encountered spurious OCC failure!")
        true
      case _ =>
        fail(
          s"Unexpected response to " +
          s"write($key, $version, $previousVersionOpt): $writeResponse"
        )
    }

    // Lazily formatted string for debugging including all etcd contents.
    object LazyDebugString {
      override def toString: String = {
        val builder = new StringBuilder
        builder.append(s"etcd contents, ")
        builder.append(s"possibleSpuriousOccFailure=$possibleSpuriousOccFailure):\n")
        for (tuple <- etcd.getAll()) {
          val (key, value): (String, String) = tuple
          builder.append(s"  $key -> $value\n")
        }
        builder.toString()
      }
    }

    // Read directly from etcd to validate that the expected contents were written. We do this
    // even when the client claims the write committed successfully because this code path is
    // extremely unlikely to be hit otherwise (less than 1/1000 writes encounter a spurious
    // OCC failure).
    val rangeReadLowInclusiveVersion = previousVersionOpt match {
      case Some(previousVersion) => previousVersion
      // On creation, check from the start of the key's range for an unexpected older row.
      case _ => Version.MIN
    }
    val rangeReadHighExclusiveVersion = version.copy(lowBits = version.lowBits.value + 1)
    val previousVersionedKey: String =
      getVersionedKey(client.config.keyNamespace, key, rangeReadLowInclusiveVersion)
    val versionedKey: String = getVersionedKey(client.config.keyNamespace, key, version)
    val highExclusiveVersionedKey: String =
      getVersionedKey(client.config.keyNamespace, key, rangeReadHighExclusiveVersion)
    val keyValues: SortedMap[String, String] =
      etcd.getRange(previousVersionedKey, highExclusiveVersionedKey)
    assert(keyValues == Map(versionedKey -> value), LazyDebugString)

  }

  /**
   * Encoded characters to replace reserved characters in etcd keys.
   *
   * [[EtcdClient]] reserves the ':', '/', and '%' characters for internal use. If these characters
   * are present in the etcd key, the test needs to encode them before reading from etcd.
   */
  private val KEY_ENCODING_MAP = Map[Char, String]('/' -> "%2F", ':' -> "%3A", '%' -> "%25")

  /**
   * Encodes the given string to replace reserved characters in etcd keys. This is used when reading
   * from etcd to ensure that etcd keys are correctly encoded.
   */
  private def encodeString(string: String): String = {
    string.flatMap { char =>
      KEY_ENCODING_MAP.getOrElse(char, char.toString)
    }
  }

  private def getVersionedKey(
      namespace: EtcdClient.KeyNamespace,
      key: String,
      version: Version): String = {
    val formattedVersion = f"${version.highBits}%016X/${version.lowBits.value}%016X"
    val encodedKey = encodeString(key)
    val encodedNamespace = encodeString(namespace.value)
    s"$encodedNamespace/$encodedKey/$formattedVersion"
  }

  /** Awaits an OCC failure write response and returns the current key state. */
  private def awaitOccFailure(future: Future[WriteResponse]): KeyState = {
    val writeResponse: WriteResponse = Await.result(future, Duration.Inf)
    writeResponse match {
      case WriteResponse.OccFailure(keyState) => keyState
      case _ => fail(s"Unexpected write response: $writeResponse")
    }
  }

  /** Returns the version from `keyState`. Returns None if the key is absent. */
  private def getVersionFromKeyState(keyState: KeyState): Option[Version] = {
    keyState match {
      case KeyState.Present(version, _) => Some(version)
      case KeyState.Absent(_) => None
    }
  }

  /** Returns the current histogram count recorded in "dicer_etcd_client_op_latency". */
  private def getDicerEtcdClientOpLatencyHistogramCount(
      operation: String,
      keyNamespace: EtcdClient.KeyNamespace,
      status: String,
      operationResult: OperationResult): Int = {
    MetricUtils.getHistogramCount(
      CollectorRegistry.defaultRegistry,
      "dicer_etcd_client_op_latency",
      Map(
        "operation" -> operation,
        "status" -> status,
        "operationResult" -> operationResult.toString,
        "keyNamespace" -> keyNamespace.value
      )
    )
  }

  /** Returns malformed versions for testing metadata and versioned keys. */
  private def generateMalformedVersions(): Seq[ByteSequence] = {
    val validVersionPiece: String = f"$ARBITRARY_NON_NEGATIVE_VALUE%016X"
    val nonUtf8Example =
      Array[Byte](48, -1, -2, -3, -4, -5, -6, -7, -8, -9, -10, -11, -12, -13, -14, -15)
    assert(!ByteString.copyFrom(nonUtf8Example).isValidUtf8)
    Seq(
      // Invalid UTF-8
      ByteSequence.from(s"$validVersionPiece/", UTF_8).concat(ByteSequence.from(nonUtf8Example)),
      // Doesn't match pattern: high bits 1 digit too short
      ByteSequence.from(s"00AB18C82CB0BDE/$validVersionPiece", UTF_8),
      // Doesn't match pattern: high bits 1 digit too long
      ByteSequence.from(s"00AB0018C82CB0BDE/$validVersionPiece", UTF_8),
      // Doesn't match pattern: low bits 1 digit too short
      ByteSequence.from(s"$validVersionPiece/000018C82CB0BDE", UTF_8),
      // Doesn't match pattern: low bits 1 digit too long
      ByteSequence.from(s"$validVersionPiece/00000018C82CB0BDE", UTF_8),
      // Doesn't match pattern: "/" separator between high bits and low bits
      ByteSequence.from(s"$validVersionPiece-$validVersionPiece", UTF_8),
      // Doesn't match pattern: Invalid radix 16 long: high bits invalid radix 16
      ByteSequence.from(s"1BAE018C82CB0BDG/$validVersionPiece", UTF_8),
      // Doesn't match pattern: Invalid radix 16 long: low bits invalid radix 16
      ByteSequence.from(s"$validVersionPiece/0000018C82CB0BDG", UTF_8),
      // Extra path component after a valid version
      ByteSequence.from(s"$validVersionPiece/$validVersionPiece/extra", UTF_8),
      // High bits are invalid (negative)
      ByteSequence.from(s"80AB018C82CB0BDF/$validVersionPiece", UTF_8),
      // Low bits are invalid (negative)
      ByteSequence.from(s"$validVersionPiece/8000018C82CB0BDE", UTF_8)
    )
  }

  /** Returns 0.0 if the watch is not lagging, 1.0 if it is. */
  private def getWatchLaggingGaugeValue(key: String): Double = {
    MetricUtils.getMetricValue(
      CollectorRegistry.defaultRegistry,
      metric = "dicer_etcd_client_watch_lagging",
      Map("key" -> key)
    )
  }

  /**
   * Reads the current value of the version high watermark from `etcd`. Will throw if absent.
   */
  private def readVersionHighWatermark(namespace: EtcdClient.KeyNamespace): String = {
    etcd.getKey(f"${namespace.value}/__version_high_watermark").get
  }

  test("KeyNamespace validation") {
    // Test plan: Verify that the EtcdClient.KeyNamespace constructor throws
    // IllegalArgumentException when given invalid namespace values.
    assertThrow[IllegalArgumentException]("KeyNamespace must be non-empty") {
      EtcdClient.KeyNamespace("")
    }

    assertThrow[IllegalArgumentException]("KeyNamespace __key contains illegal characters") {
      EtcdClient.KeyNamespace("__key")
    }

    EtcdClient.KeyNamespace("valid-namespace")
  }

  test("WatchArgs validation") {
    // Test plan: Verify that the WatchArgs constructor throws an IllegalArgumentException
    // when given a variety of invalid values.

    val validKey: String = "some-key"
    val validBackupPollingInterval: FiniteDuration = 30.seconds
    val validWatchDuration: Duration = Duration.Inf

    for (invalidPageLimit: Int <- Seq(Integer.MIN_VALUE, -2, -1, 0)) {
      assertThrow[IllegalArgumentException]("pageLimit") {
        WatchArgs(
          validKey,
          validBackupPollingInterval,
          validWatchDuration,
          pageLimit = invalidPageLimit
        )
      }
    }

    for (invalidBackupPollingInterval: FiniteDuration <- Seq(
        -1.second,
        0.seconds,
        0.99.seconds
      )) {
      assertThrow[IllegalArgumentException]("Backup polling interval") {
        WatchArgs(
          validKey,
          invalidBackupPollingInterval,
          validWatchDuration
        )
      }
    }

    for (invalidWatchDuration: FiniteDuration <- Seq(
        -1.second,
        1.second,
        14.seconds
      )) {
      assertThrow[IllegalArgumentException]("Watch duration") {
        WatchArgs(validKey, validBackupPollingInterval, invalidWatchDuration)
      }
    }
  }

  test("Write (update) replaces the stored value and advances its version") {
    // Test plan: Inspect the physical rows after updating a key. Both the value and the version
    // metadata must reflect the update, and the old value must be gone.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val first = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1)
    val second = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2)
    awaitSuccessfulWrite(client, "key", first, "value1", None)
    awaitSuccessfulWrite(client, "key", second, "value2", Some(first))
    assert(
      etcd.getPrefix(s"$NAMESPACE/key/") == Map(
        getVersionedKey(NAMESPACE, "key", second) -> "value2",
        s"$NAMESPACE/key/version" -> f"$ARBITRARY_NON_NEGATIVE_VALUE%016X/0000000000000002"
      )
    )
  }

  test("Delete removes only the matching key's value and version marker") {
    // Test plan: Delete an escaped key and compare the physical rows before and after. The
    // namespace watermark, a similarly named key, and the same key in another namespace survive.
    val key = "key/with:escaped%characters"
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val otherClient: EtcdClient = etcd.createEtcdClientAndInitializeStore(
      EtcdClient.Config(EtcdClient.KeyNamespace("other-namespace"))
    )
    val neighbor: String = s"$key-neighbor"
    val version = Version(3, 1)
    awaitSuccessfulWrite(client, neighbor, Version(2, 1), "neighbor", None)
    awaitSuccessfulWrite(client, key, version, "value", None)
    awaitSuccessfulWrite(otherClient, key, version, "other-namespace", None)

    val expectedRemaining: SortedMap[String, String] = etcd.getAll() -- Seq(
        EtcdKeyValueMapper.ForTest.toVersionKeyString(NAMESPACE, key),
        getVersionedKey(NAMESPACE, key, version)
      )
    assertResult(DeleteResponse.Deleted)(Await.result(client.delete(key, version), Duration.Inf))
    assertResult(expectedRemaining)(etcd.getAll())
  }

  test("Delete after an update requires the current version") {
    // Test plan: Try the old version after an update, verify the new value survives, then delete
    // with the current version and verify the key is absent.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val initial = Version(3, 1)
    val updated = Version(3, 2)
    awaitSuccessfulWrite(client, "key", initial, "initial", None)
    awaitSuccessfulWrite(client, "key", updated, "updated", Some(initial))

    assertResult(DeleteResponse.OccFailure(updated))(
      Await.result(client.delete("key", initial), Duration.Inf)
    )
    assertResult(Seq(VersionedValue(updated, bytes("updated"))))(
      Await.result(client.readNamespace(), Duration.Inf).values("key")
    )
    assertResult(DeleteResponse.Deleted)(Await.result(client.delete("key", updated), Duration.Inf))
    assert(!Await.result(client.readNamespace(), Duration.Inf).values.contains("key"))
  }

  test("Delete fails for stale versions and already absent keys") {
    // Test plan: Retry a delete while the key is absent and after the key is recreated. Check
    // that the retries report absence and the new version respectively, and the new value survives.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val initial = Version(3, 1)
    val recreated = Version(4, 1)
    awaitSuccessfulWrite(client, "key", initial, "initial", None)
    assertResult(DeleteResponse.Deleted)(
      Await.result(client.delete("key", initial), Duration.Inf)
    )
    assertResult(DeleteResponse.AlreadyAbsent)(
      Await.result(client.delete("key", initial), Duration.Inf)
    )
    awaitSuccessfulWrite(client, "key", recreated, "recreated", None)
    assertResult(DeleteResponse.OccFailure(recreated))(
      Await.result(client.delete("key", initial), Duration.Inf)
    )
    assertResult(Seq(VersionedValue(recreated, bytes("recreated"))))(
      Await.result(client.readNamespace(), Duration.Inf).values("key")
    )
  }

  test("Delete rejects invalid keys") {
    // Test plan: Delete a key with the reserved double-underscore prefix and verify that the
    // call throws before returning a future.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    assertThrow[IllegalArgumentException]("Key __key contains illegal characters") {
      client.delete("__key", Version(3, 1))
    }
  }

  test("Write (create) checks the version high watermark") {
    // Test plan: Verify that writes for new keys are successful when they have a sufficiently high
    // key version, and fail with an OccFailure reporting a safe key lower bound to use when
    // they don't. Verify that a write using the version lower bound reported by this OccFailure
    // then succeeds.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write an initial key, which should succeed and update the version high watermark.
    awaitSuccessfulWrite(
      client,
      "key1",
      version = Version(4, 1),
      "value1",
      previousVersionOpt = None
    )

    // Verify that creating a second key with the same version does not succeed, and the response
    // reports the new version bound.
    val newKeyVersionLowerBoundExclusive: Version =
      awaitOccFailure(
        client
          .write(
            "key2",
            version = Version(4, 1),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive) => newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail("key2 should not exist in the store")
      }
    assert(
      etcd.getPrefix(f"$NAMESPACE/key2") == Map()
    )

    // Now retry the write with a version higher than the lower bound and verify that it succeeds.
    val safeVersion: Version =
      newKeyVersionLowerBoundExclusive.copy(
        lowBits = newKeyVersionLowerBoundExclusive.lowBits.value + 1
      )
    awaitSuccessfulWrite(
      client,
      "key2",
      version = safeVersion,
      "value1",
      previousVersionOpt = None
    )
  }

  test("Write (create) of existing key fails and returns the current version") {
    // Test plan: Verify that writes for new keys fail if the key already exists in the store and
    // returns an OccFailure reporting the current actual key version in the store.

    val client = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write some initial value to the store so that the key exists.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      "value",
      previousVersionOpt = None
    )

    // Attempt to write (create) the key with `previousVersionOpt = None`.
    val actualVersionOpt: Option[Version] = getVersionFromKeyState(
      awaitOccFailure(
        client
          .write(
            "key",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value"),
            previousVersionOpt = None
          )
      )
    )
    assert(
      actualVersionOpt.contains(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41))
    )
  }

  test("Write (update) checks the previous version") {
    // Test plan: Verify that writes to an existing key update the key when the previous version
    // matches, and fail with an OccFailure reporting the current version when it doesn't.

    val client = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write "key" with version 41 to the store.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      "value1",
      previousVersionOpt = None
    )

    // Update "key" to version 42 based on current version 41.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
      "value2",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41))
    )

    // Attempt to update the key based on stale version 41.
    val actualVersionOpt1: Option[Version] = getVersionFromKeyState(
      awaitOccFailure(
        client
          .write(
            "key",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 43),
            bytes("value3"),
            previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41))
          )
      )
    )
    assert(
      actualVersionOpt1.contains(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
    )

    // Attempt to update the key based on bogus version 43.
    val actualVersionOpt2: Option[Version] = getVersionFromKeyState(
      awaitOccFailure(
        client
          .write(
            "key",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 44),
            bytes("value3"),
            previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 43))
          )
      )
    )
    assert(
      actualVersionOpt2.contains(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
    )
  }

  test("Write (update) to non-existent key returns a safe key version") {
    // Test plan: Verify that attempted writes to an existing key fail when the key doesn't exist
    // and returns an OccFailure reporting a safe version to use to create the key.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write an initial key to the store, which should advance the version high watermark.
    val initialVersion = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41)
    awaitSuccessfulWrite(
      client,
      "key1",
      version = initialVersion,
      "value1",
      previousVersionOpt = None
    )

    // Verify that attempting an update to a key which actually doesn't exist returns an OccFailure,
    // and that the OccFailure reports a safe version lower bound.
    val newKeyVersionLowerBoundExclusive: Version =
      awaitOccFailure(
        client
          .write(
            "key2",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
            bytes("value2"),
            previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0))
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail("key2 should not exist in the store")
      }

    // The exact value of the new watermark/lower bound is an implementation detail, but it must
    // be greater than the version that we wrote.
    assert(newKeyVersionLowerBoundExclusive > initialVersion)
    assert(
      etcd.getPrefix(f"$NAMESPACE/key2") == Map()
    )

    // Now retry the write (this time, a create request no previous version) with higher than the
    // safe version and verify that it succeeds.
    val newVersion = newKeyVersionLowerBoundExclusive.copy(
      lowBits = newKeyVersionLowerBoundExclusive.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      "key2",
      version = newVersion,
      "value1",
      previousVersionOpt = None
    )
  }

  test("Write (update) fails with INTERNAL error when version exceeds watermark") {
    // Test plan: verify that updates fail with an INTERNAL error when the proposed version exceeds
    // the current version high watermark (as opposed to doing an internal retry).
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    awaitSuccessfulWrite(
      client,
      "key1",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
      "value2",
      previousVersionOpt = None
    )

    val newKeyVersionLowerBoundExclusive: Version = EtcdKeyValueMapper.parseVersionValue(
      ByteSequence.from(readVersionHighWatermark(NAMESPACE), UTF_8)
    )
    val proposedVersion: Version =
      newKeyVersionLowerBoundExclusive.copy(
        lowBits = newKeyVersionLowerBoundExclusive.lowBits.value + 1
      )

    val updateFuture: Future[WriteResponse] =
      client.write(
        "key1",
        proposedVersion,
        bytes("value3"),
        previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
      )
    val exception: StatusException =
      assertThrow[StatusException]("previous watermark") {
        Await.result(updateFuture, Duration.Inf)
      }
    assert(exception.getStatus.getCode == Status.INTERNAL.getCode)

    // While the write reports a failure, it should have pushed the watermark forward so that a
    // retry can succeed.
    assert(
      EtcdKeyValueMapper.parseVersionValue(
        ByteSequence.from(readVersionHighWatermark(NAMESPACE), UTF_8)
      ) == proposedVersion.copy(lowBits = proposedVersion.lowBits.value + 1.hour.toMillis)
    )
  }

  test("Write (update) which attempts to increase watermark observes concurrent watermark update") {
    // Test plan: verify that an update which attempts to increase the version high watermark
    // can tolerate an intervening write which updates the watermark first. A store write which
    // also updates the watermark involves two transactions. The test verifies that a concurrent
    // write, which intervenes between these two transactions, is correctly tolerated.
    val (clientUnderTest, interposingWrapperUnderTest): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        RealtimeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    val interveningClient: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write a new key, which will increase the version high watermark beyond the written version.
    val key: String = "key1"
    awaitSuccessfulWrite(
      clientUnderTest,
      key,
      version = Version(4, 1),
      "value1",
      previousVersionOpt = None
    )

    interposingWrapperUnderTest.setBlockCommits(true)
    val writeResponse: Future[WriteResponse] = clientUnderTest.write(
      key,
      Version(6, 2),
      bytes("does-not-matter"),
      previousVersionOpt = Some(Version(4, 1))
    )

    // This should observe that the watermark is too low, and should attempt to update the watermark
    // in a new transaction. Wait on the completion of the first transaction before proceeding.
    val commitFuture: Future[Unit] = interposingWrapperUnderTest.runEarliestBlockedCommit()
    Await.ready(commitFuture, Duration.Inf)

    // Before we allow that to happen, we issue an intervening write to update the watermark through
    // the second client. Note that we use a proposed version so that the new watermark is different
    // than the one that would be produced by `clientUnderTest`.
    val interveningWriteVersion = Version(6, 100)
    val expectedWatermarkVersion: Version = interveningWriteVersion.copy(
      lowBits = interveningWriteVersion.lowBits.value + 1.hour.toMillis
    )
    assertThrow[StatusException](s"Watermark was updated to $expectedWatermarkVersion") {
      Await.result(
        interveningClient.write(
          key,
          interveningWriteVersion,
          ByteString.copyFromUtf8("does-not-matter"),
          previousVersionOpt = Some(Version(4, 1))
        ),
        Duration.Inf
      )
    }
    assert(
      EtcdKeyValueMapper.parseVersionValue(
        ByteSequence.from(readVersionHighWatermark(NAMESPACE), UTF_8)
      ) == expectedWatermarkVersion
    )

    // Now, we allow the first commit to proceed. It should observe the new watermark written by
    // the intervening client, and should not update it again.
    interposingWrapperUnderTest.setBlockCommits(false)
    assertThrow[StatusException](s"Watermark was updated to $expectedWatermarkVersion") {
      Await.result(writeResponse, Duration.Inf)
    }
    assert(
      EtcdKeyValueMapper.parseVersionValue(
        ByteSequence.from(readVersionHighWatermark(NAMESPACE), UTF_8)
      ) == expectedWatermarkVersion
    )
  }

  test("Write and read keys with special characters") {
    // Test plan: Verify that writes succeed when the key contains characters that are reserved for
    // internal use by EtcdClient, and that the key is correctly encoded in the store. Verify this
    // by writing keys with reserved characters '/', ':', and '%' and checking that the store
    // encodes the keys according to percent-encoding.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Contains '/'.
    val key1 = "ke/y"
    awaitSuccessfulWrite(
      client,
      key1,
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      "value1",
      previousVersionOpt = None
    )

    // Contains ':'.
    // First attempt a write to get the new key version lower bound.
    val key2 = "ke:y"
    val newKeyVersionLowerBoundExclusive1: Version =
      awaitOccFailure(
        client
          .write(
            key2,
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail(s"$key2 should not exist in the store")
      }
    val newVersion1: Version = newKeyVersionLowerBoundExclusive1.copy(
      lowBits = newKeyVersionLowerBoundExclusive1.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      key2,
      version = newVersion1,
      "value1",
      previousVersionOpt = None
    )

    // Contains '%'.
    // First attempt a write to get the new key version lower bound.
    val key3 = "ke%y"
    val newKeyVersionLowerBoundExclusive2: Version =
      awaitOccFailure(
        client
          .write(
            key3,
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail(s"$key3 should not exist in the store")
      }
    val newVersion2: Version = newKeyVersionLowerBoundExclusive2.copy(
      lowBits = newKeyVersionLowerBoundExclusive2.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      key3,
      version = newVersion2,
      "value1",
      previousVersionOpt = None
    )

    // Contains '%', '/', and ':'.
    // First attempt a write to get the new key version lower bound.
    val key4 = "ke%y/:"
    val newKeyVersionLowerBoundExclusive3: Version =
      awaitOccFailure(
        client
          .write(
            key4,
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail(s"$key4 should not exist in the store")
      }
    val newVersion3: Version = newKeyVersionLowerBoundExclusive3.copy(
      lowBits = newKeyVersionLowerBoundExclusive3.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      key4,
      version = newVersion3,
      "value1",
      previousVersionOpt = None
    )

    // Entirely EtcdClient reserved characters.
    // First attempt a write to get the new key version lower bound.
    val key5 = "//:%::/%/%%://:"
    val newKeyVersionLowerBoundExclusive4: Version =
      awaitOccFailure(
        client
          .write(
            key5,
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail(s"$key5 should not exist in the store")
      }

    val newVersion4: Version = newKeyVersionLowerBoundExclusive4.copy(
      lowBits = newKeyVersionLowerBoundExclusive4.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      key5,
      version = newVersion4,
      "value1",
      previousVersionOpt = None
    )

    // Contains a reserved character and its encoding.
    // First attempt a write to get the new key version lower bound.
    val key6 = "%2525%%25%2525%%"
    val newKeyVersionLowerBoundExclusive5: Version =
      awaitOccFailure(
        client
          .write(
            key6,
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value2"),
            previousVersionOpt = None
          )
      ) match {
        case KeyState.Absent(newKeyVersionLowerBoundExclusive: Version) =>
          newKeyVersionLowerBoundExclusive
        case KeyState.Present(_, _) => fail(s"$key6 should not exist in the store")
      }

    val newVersion5: Version = newKeyVersionLowerBoundExclusive5.copy(
      lowBits = newKeyVersionLowerBoundExclusive5.lowBits.value + 1
    )
    awaitSuccessfulWrite(
      client,
      key6,
      version = newVersion5,
      "value1",
      previousVersionOpt = None
    )
  }

  test("KeyNamespace values are encoded correctly") {
    // Test plan: Verify that the KeyNamespace values are correctly encoded when used in the store.
    // Verify this by writing keys with KeyNamespace values that contain reserved characters and
    // checking that the store contains the expected contents.

    // Write a key with a KeyNamespace value that contains '/'.
    val namespace1 = EtcdClient.KeyNamespace("some/namespace")
    val client1: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace1))

    awaitSuccessfulWrite(
      client1,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      "value1",
      previousVersionOpt = None
    )

    // Write a key with a KeyNamespace value that contains ':'.
    val namespace2 = EtcdClient.KeyNamespace("some:namespace")
    val client2: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace2))

    awaitSuccessfulWrite(
      client2,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
      "value2",
      previousVersionOpt = None
    )

    // Write a key with a KeyNamespace value that contains '%'.
    val namespace3 = EtcdClient.KeyNamespace("some%namespace")
    val client3: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace3))

    awaitSuccessfulWrite(
      client3,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 43),
      "value3",
      previousVersionOpt = None
    )

    // Write a key with a KeyNamespace value that contains '%', '/', and ':'.
    val namespace4 = EtcdClient.KeyNamespace("some%/:namespace")
    val client4: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace4))

    awaitSuccessfulWrite(
      client4,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 44),
      "value4",
      previousVersionOpt = None
    )
  }

  gridTest("Write (create/update) requires that keys are valid")(
    Seq(
      (Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41)), Version(ARBITRARY_NON_NEGATIVE_VALUE, 42)),
      (None, Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
    )
  ) {
    case (previousVersionOpt: Option[Version], version: Version) =>
      // Test plan: verify that writes fail when the key contains illegal characters.
      val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

      // Starts with '__'.
      assertThrow[IllegalArgumentException]("contains illegal characters") {
        client.write(
          "__key",
          version,
          bytes("value1"),
          previousVersionOpt
        )
      }
  }

  test("Write (update) requires that the version is greater than the previous version") {
    // Test plan: Verify that writes require versions to be increasing.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    assertThrow[IllegalArgumentException]("Versions must increase") {
      client.write(
        "key",
        version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
        bytes("value1"),
        previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
      )
    }
    assertThrow[IllegalArgumentException]("Versions must increase") {
      client.write(
        "key",
        version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
        bytes("value1"),
        previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
      )
    }
    assertThrow[IllegalArgumentException]("Versions must increase") {
      client.write(
        "key",
        version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 0),
        bytes("value1"),
        previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0))
      )
    }
  }

  test("Write (create/update) returns DATA_LOSS if version high watermark doesn't exist") {
    // Test plan: Verify that writes both for new and existing keys return a DATA_LOSS status
    // exception if the version high watermark is missing from the store. Verify this as well for
    // writes which are updates (include a previous version in the write call) but where the key
    // actually doesn't exist, which also reads the version high watermark but through a
    // different code path. Verify this by explicitly deleting the watermark and attempting writes.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Delete the version high watermark.
    jetcdClient.getKVClient
      .delete(
        ByteSequence.from(f"$NAMESPACE/__version_high_watermark", UTF_8)
      )
      .get()

    // Verify that attempting to create a new key, or updating a key which doesn't exist, encounters
    // a DATA_LOSS StatusException with the expected message.
    for (previousVersionOpt <- Seq[Option[Version]](
        None,
        Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41))
      )) {
      val future =
        client
          .write(
            "key",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value"),
            previousVersionOpt
          )
      val statusException = assertThrow[StatusException](
        """Data corruption: VersionHighWatermarkKey(path=[""" +
        NAMESPACE + """, __version_high_watermark], stringRep="""" +
        NAMESPACE + """/__version_high_watermark") is missing""".stripMargin
      ) {
        Await.result(future, Duration.Inf)
      }
      assert(statusException.getStatus.getCode == Status.DATA_LOSS.getCode)
      // Verify nothing was written to the store.
      assert(
        etcd.getPrefix(f"$NAMESPACE/key") == Map()
      )
    }
  }

  test("Write (create/update) returns DATA_LOSS if version high watermark is malformed") {
    // Test plan: Verify that writes for new keys return a DATA_LOSS status exception if the
    // version high watermark is corrupted. Verify this as well for writes which are updates
    // (include a previous version in the write call) but where the key actually doesn't exist,
    // which also reads the version high watermark but through a different code path. Verify this
    // by explicitly overwriting the watermark with an invalid value and attempting writes.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // This is a bit white-boxy:
    // The version high watermark is only parsed in the 'else' clause of the write txns, i.e.
    // if the check fails. Any present version key will cause the check to fail for new keys, while
    // a mismatch between the version in the store and the specified predecessor will cause an
    // update to fail. To simulate these cases then, we can prep the store by writing some version
    // and fail to specify it as the predecessor when testing below.
    jetcdClient.getKVClient
      .put(
        ByteSequence.from(f"$NAMESPACE/key/version", UTF_8),
        ByteSequence.from(f"$ARBITRARY_NON_NEGATIVE_VALUE%016X/00000000000000EF", UTF_8)
      )
      .get()

    for (bogusVersionHighWatermark: ByteSequence <- generateMalformedVersions()) {
      logger.debug(s"$bogusVersionHighWatermark")
      jetcdClient.getKVClient
        .put(
          ByteSequence.from(f"$NAMESPACE/__version_high_watermark", UTF_8),
          bogusVersionHighWatermark
        )
        .get()

      val previousVersionOpts =
        Seq[Option[Version]](Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41)), None)
      for (previousVersionOpt <- previousVersionOpts) {
        val future =
          client
            .write(
              "key",
              version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
              bytes("value"),
              previousVersionOpt
            )
        val statusException = assertThrow[StatusException](
          "Data corruption: malformed version"
        ) {
          Await.result(future, Duration.Inf)
        }
        assert(statusException.getStatus.getCode == Status.DATA_LOSS.getCode)
      }
    }
  }

  test("Write (update) returns DATA_LOSS if version value is malformed") {
    // Test plan: Verify that writes fail when the version is malformed. Verify this by writing
    // malformed versions and attempting writes. Construct a set of malformed versions that exercise
    // different code paths / aspects of the regex pattern (a well-formed version value is a UTF-8
    // string with the format: "{16-digit hex number}/{16-digit hex number}").
    val client = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    for (bogusVersionValue: ByteSequence <- generateMalformedVersions()) {
      logger.debug(s"$bogusVersionValue")
      jetcdClient.getKVClient
        .put(
          ByteSequence.from(f"$NAMESPACE/key1/version", UTF_8),
          bogusVersionValue
        )
        .get()
      val future =
        client
          .write(
            "key1",
            version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
            bytes("value1"),
            previousVersionOpt = None
          )
      val statusException = assertThrow[StatusException](f"Data corruption: malformed version") {
        Await.result(future, Duration.Inf)
      }
      assert(statusException.getStatus.getCode == Status.DATA_LOSS.getCode)
    }
  }

  test("Version must have non-negative high and low bits") {
    // Test plan: Verify that both components of the 128-bit version must be positive when
    // interpreted individually.
    Version(41, 42)
    assertThrow[IllegalArgumentException]("Unix time version must be non-negative") {
      Version(41, -42)
    }
    assertThrow[IllegalArgumentException](
      "Version high and low bits must be non-negative"
    ) {
      Version(-41, 42)
    }
    assertThrow[IllegalArgumentException]("Unix time version must be non-negative") {
      Version(-41, -42)
    }
  }

  test("Namespace read returns no values from an empty namespace") {
    // Test plan: Read before and after watermark initialization to verify that metadata is
    // excluded and initialization is not required for reading.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val before: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(before.values == Map.empty)
    assert(before.revision > 0)

    Await.result(client.initializeVersionHighWatermarkUnsafe(Version.MIN), Duration.Inf)
    val after: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(after.values == Map.empty)
    assert(after.revision > 0)
  }

  test("Namespace read returns all values in one request") {
    // Test plan: Update one of two keys and verify that the snapshot contains each current value.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    awaitSuccessfulWrite(
      client,
      "updated-key",
      Version(3, 1),
      "initial",
      None
    )
    awaitSuccessfulWrite(
      client,
      "updated-key",
      Version(3, 2),
      "update",
      Some(Version(3, 1))
    )
    awaitSuccessfulWrite(client, "other", Version(5, 1), "other value", None)
    assert(
      Await.result(client.readNamespace(), Duration.Inf).values == Map(
        "updated-key" -> Seq(
          VersionedValue(Version(3, 2), bytes("update"))
        ),
        "other" -> Seq(VersionedValue(Version(5, 1), bytes("other value")))
      )
    )
  }

  test("Namespace read returns only keys in the specified namespace") {
    // Test plan: Write one value in each of two neighboring namespaces and verify that reading
    // one namespace returns only its row, with the original key and binary value preserved.
    val namespace = EtcdClient.KeyNamespace("namespace:/%")
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(namespace))
    val key = "key:/%雪"
    val value = ByteString.copyFrom(Array[Byte](0, -1, 42))
    val version = Version(3, 1)
    Await.result(
      client.write(key, version, value, None),
      Duration.Inf
    )
    val neighbor = EtcdClient.KeyNamespace("namespace:/%/child")
    val neighborClient: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(neighbor))
    awaitSuccessfulWrite(neighborClient, key, version, "other", None)
    assert(
      Await.result(client.readNamespace(), Duration.Inf).values ==
      Map(key -> Seq(VersionedValue(version, value)))
    )
  }

  test("Namespace snapshot revisions agree across clients and advance for writes and deletes") {
    // Test plan: Read the same namespace through independent clients and verify equal snapshots.
    // Create, update, and delete keys, and verify that revisions advance with each change.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val otherClient: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val initial: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(Await.result(otherClient.readNamespace(), Duration.Inf) == initial)

    awaitSuccessfulWrite(client, "key", Version(3, 1), "initial", None)
    val created: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(created.revision > initial.revision)
    assert(created.values == Map("key" -> Seq(VersionedValue(Version(3, 1), bytes("initial")))))
    assert(Await.result(otherClient.readNamespace(), Duration.Inf) == created)

    awaitSuccessfulWrite(
      client,
      "key",
      Version(3, 2),
      "updated",
      Some(Version(3, 1))
    )
    val updated: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(updated.revision > created.revision)
    assert(updated.values == Map("key" -> Seq(VersionedValue(Version(3, 2), bytes("updated")))))

    awaitSuccessfulWrite(client, "newer", Version(5, 1), "newer", None)
    val both: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(both.revision > updated.revision)
    assert(
      both.values == updated.values + ("newer" -> Seq(
        VersionedValue(Version(5, 1), bytes("newer"))
      ))
    )

    etcd.deleteAllWithPrefix(byteSequence(s"$NAMESPACE/newer/").getBytes)
    val deleted: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(deleted.revision > both.revision)
    assert(deleted.values == updated.values)
    assert(Await.result(otherClient.readNamespace(), Duration.Inf) == deleted)
  }

  test("Namespace snapshot revision includes unrelated writes without changing values") {
    // Test plan: Write outside the namespace and compare the next snapshot's revision to the
    // write's authoritative etcd revision. Verify that namespace contents stay unchanged.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    awaitSuccessfulWrite(client, "key", Version(3, 1), "value", None)
    val before: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    val unrelatedRevision: Long = jetcdClient.getKVClient
      .put(byteSequence("other-namespace/key"), byteSequence("other value"))
      .get()
      .getHeader
      .getRevision
    val after: NamespaceReadResponse = Await.result(client.readNamespace(), Duration.Inf)
    assert(after.revision == unrelatedRevision)
    assert(after.revision > before.revision)
    assert(after.values == before.values)
  }

  test("Namespace read reports malformed keys as DATA_LOSS") {
    // Test plan: Insert malformed versioned keys, invalid UTF-8, and unknown row shapes one
    // at a time. Verify that namespace reads fail rather than silently omitting corrupt rows.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val malformedKeys: Seq[ByteSequence] =
      Seq("unknown", "key/unknown", "key/1/2/3/4").map { suffix: String =>
        byteSequence(s"$NAMESPACE/$suffix")
      } ++ generateMalformedVersions().map { version =>
        byteSequence(s"$NAMESPACE/key/").concat(version)
      }
    for (key: ByteSequence <- malformedKeys) {
      etcd.deleteAll()
      jetcdClient.getKVClient.put(key, byteSequence("opaque value")).get()
      val exception = assertThrow[StatusException]("Data corruption: malformed key") {
        Await.result(client.readNamespace(), Duration.Inf)
      }
      assert(exception.getStatus.getCode == Status.Code.DATA_LOSS)
    }
  }

  test("Watch watches values") {
    // Test plan: Verify that a watcher sees the current value and then sees subsequent values as
    // they are written. Verify this by writing some values to the store and checking that they are
    // observed.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Overwrite the key before starting the watch so the initial read should see value2.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
      "value1",
      previousVersionOpt = None
    )
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
      "value2",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 1))
    )
    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    val watchHandle = client.watch(WATCH_ARGS, callback)

    // Only the value current at watch startup precedes the causal event.
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(Version(ARBITRARY_NON_NEGATIVE_VALUE, 2), bytes("value2"))
    )
    expectedElements += StatusOr.success(WatchEvent.Causal)
    AssertionWaiter("Wait for value2 and the causal event").await {
      assert(callback.getLog == expectedElements)
    }

    // Write a new value and verify that the watcher sees it.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 3),
      "value3",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 2))
    )
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 3),
        bytes("value3")
      )
    )
    AssertionWaiter("Wait for value3").await {
      assert(callback.getLog == expectedElements)
    }

    // Cancel the watch and verify that the watcher sees the cancellation.
    val cancelStatus = Status.CANCELLED.withDescription("my test")
    watchHandle.cancel(cancelStatus)
    expectedElements += StatusOr.error(cancelStatus)

    AssertionWaiter("Wait for cancellation").await {
      assert(callback.getLog == expectedElements)
    }
  }

  test("Watch with paging of initial read") {
    // Test plan: Verify that a watcher sees all values even when there are enough versions that
    // they cannot be returned in a single page. Verify this by writing enough versions for a key
    // that they cannot be returned in a single page, watching the key, and verifying that all
    // values are returned.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val pageLimit: Int = 10

    for (numVersions <- Seq(
        pageLimit - 1,
        pageLimit,
        pageLimit + 1,
        pageLimit * 2,
        pageLimit * 2 + 1,
        pageLimit * 3 - 1,
        pageLimit * 3
      )) {
      val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
      val key = s"key$numVersions"
      val scopedKey = EtcdClient.ScopedKey(NAMESPACE, key)
      def putVersion(index: Int, value: String): Version = {
        val version = Version(ARBITRARY_NON_NEGATIVE_VALUE, index.toLong)
        val rowKey = EtcdKeyValueMapper.getVersionedKeyKeyBytes(scopedKey, version)
        jetcdClient.getKVClient.put(rowKey, byteSequence(value)).get()
        version
      }
      for (i <- 0 until numVersions) {
        val value = s"value$i"
        val version = putVersion(i, value)
        expectedElements += StatusOr.success(
          WatchEvent.VersionedValue(version, bytes(value))
        )
      }
      // Verify that `watch` sees all initial versions followed by a `Causal` event.
      val callback = new LoggingStreamCallback[WatchEvent](sec)
      val watchHandle = client.watch(WATCH_ARGS.copy(key = key, pageLimit = pageLimit), callback)
      expectedElements += StatusOr.success(WatchEvent.Causal)
      AssertionWaiter("Wait for initial versions").await {
        assert(callback.getLog == expectedElements)
      }

      // Verify that subsequent versions are seen by the watcher as well.
      val values = s"bonus value"
      val version = putVersion(numVersions, values)
      expectedElements += StatusOr.success(
        WatchEvent.VersionedValue(version, bytes(values))
      )
      AssertionWaiter("Wait for subsequent versions").await {
        assert(callback.getLog == expectedElements)
      }
      watchHandle.cancel(Status.CANCELLED)
    }
  }

  test("Watch with empty initial state") {
    // Test plan: Verify that a watcher of a key with no initial state sees a `Causal` event
    // followed by `VersionedValue` events as values are written.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    val watchHandle = client.watch(WATCH_ARGS, callback)
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()

    // Wait for the watcher to see the initial `Causal` event.
    expectedElements += StatusOr.success(WatchEvent.Causal)
    AssertionWaiter("Wait for the initial causal event").await {
      assert(callback.getLog == expectedElements)
    }

    // Write a value and verify that the watcher sees it.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
      "value",
      previousVersionOpt = None
    )
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
        bytes("value")
      )
    )
    AssertionWaiter("Wait for the subsequent event").await {
      assert(callback.getLog == expectedElements)
    }

    // Cancel the watcher and verify that it sees the cancellation.
    watchHandle.cancel(Status.CANCELLED)
    expectedElements += StatusOr.error(Status.CANCELLED)
    AssertionWaiter("Wait for the cancellation").await {
      assert(callback.getLog == expectedElements)
    }
  }

  test("Watch with corrupted initial state") {
    // Test plan: Verify that the watcher sees an error when it encounters an existing corrupted
    // key before the watch begins.

    assertWatchRejectsMalformedInitialKey(
      f"$NAMESPACE/key/$ARBITRARY_NON_NEGATIVE_VALUE%016X/1_not_a_version"
    )
  }

  test("Watch rejects an extra path component in the initial state") {
    // Test plan: Append a path component to a valid versioned key and verify the watch rejects it.
    val versionedKey: String =
      getVersionedKey(NAMESPACE, "key", Version(ARBITRARY_NON_NEGATIVE_VALUE, 1))
    assertWatchRejectsMalformedInitialKey(s"$versionedKey/extra")
  }

  test("Watch with corrupted update") {
    // Test plan: Verify that the watcher sees an error when it encounters a corrupted key
    // written after the watch begins.

    // Start watching.
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the initial causal event").await {
      assert(callback.getLog == Vector(StatusOr.success(WatchEvent.Causal)))
    }

    // Write a row with a bogus versioned key.
    jetcdClient.getKVClient
      .put(
        byteSequence(f"$NAMESPACE/key/$ARBITRARY_NON_NEGATIVE_VALUE%016X/1_not_a_version"),
        byteSequence("opaque value")
      )
      .get()

    // Verify that the watcher sees the error.
    AssertionWaiter("Wait for the subsequent bogus event").await {
      val log: Vector[StatusOr[WatchEvent]] = callback.getLog
      assert(log.size == 2)
      assert(log.last.status.getCode == Status.DATA_LOSS.getCode)
      assert(
        log.last.status.getDescription == "Data corruption: malformed key: " +
        f"$NAMESPACE/key/$ARBITRARY_NON_NEGATIVE_VALUE%016X/1_not_a_version"
      )
    }
  }

  test("Watch with failure during initial read") {
    // Test plan: Verify that failures returned from etcd during the initial read for a watch
    // request surface as a `Status` error, converted from the etcd shaded gRPC library type to the
    // version of `Status` used in the rest of Dicer.
    val fakeClock = new FakeTypedClock

    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        fakeClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(
      client.initializeVersionHighWatermarkUnsafe(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)),
      Duration.Inf
    )
    val error = JetcdStatus.INTERNAL.withDescription("foo")
    jetcdWrapper.startFailingGets(new JetcdStatusRuntimeException(error))

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the injected failure to occur").await {
      val log: Vector[StatusOr[WatchEvent]] = callback.getLog
      assert(log.size == 1)
      assert(log.head.status.getCode == Status.Code.INTERNAL)
      assert(log.head.status.getDescription == "foo")
    }
  }

  test("Watch with failure after successful watch") {
    // Test plan: Verify that failures returned from etcd after the watch has been successfully
    // established surface as a `Status` error, converted from the etcd shaded gRPC library type to
    // the version of `Status` used in the rest of Dicer.

    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        new FakeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(
      client.initializeVersionHighWatermarkUnsafe(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)
      ),
      Duration.Inf
    )
    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)

    // Wait for causal event
    val expectedLog = mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedLog.append(StatusOr.success(WatchEvent.Causal))
    AssertionWaiter("Wait for watch causal event").await {
      assert(callback.getLog == expectedLog)
    }

    // Perform a write
    val watchValue = "value1"
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      watchValue,
      previousVersionOpt = None
    )

    expectedLog.append(
      StatusOr.success(
        WatchEvent.VersionedValue(Version(ARBITRARY_NON_NEGATIVE_VALUE, 41), bytes(watchValue))
      )
    )
    AssertionWaiter("Wait for watch value event").await {
      assert(callback.getLog == expectedLog)
    }

    // Fail the established watch.
    val error = JetcdStatus.UNAVAILABLE.withDescription("foo")
    jetcdWrapper.failCurrentWatch(new JetcdStatusRuntimeException(error))

    // The watch failure should be visible eventually.
    AssertionWaiter("Wait for watch failure").await {
      assert(callback.getLog.last.status.getCode == Status.UNAVAILABLE.getCode)
      assert(callback.getLog.last.status.getDescription == "foo")
    }
  }

  test("Watch with synchronous throw from jetcd.get during initial read") {
    // Test plan: Verify that a synchronous exception from `jetcd.get(...)` during the initial read
    // (which can happen when the underlying etcd client is closed during pod shutdown) is routed
    // through the watch callback as a `Status` error rather than escaping into the
    // StateMachineDriver and triggering an `UNCAUGHT_STATE_MACHINE_ERROR` alert. Inject the
    // synchronous throw via `InterposingJetcdWrapper`, start a watch, and verify the callback sees
    // the failure with the expected `Status` code and description.

    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        new FakeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(
      client.initializeVersionHighWatermarkUnsafe(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)),
      Duration.Inf
    )
    val error = JetcdStatus.UNAVAILABLE.withDescription("client closed")
    jetcdWrapper.startThrowingFromGets(new JetcdStatusRuntimeException(error))

    // Start watching. The synchronous throw must surface as a normal failure callback.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the synchronous throw to surface as a callback failure").await {
      val log: Vector[StatusOr[WatchEvent]] = callback.getLog
      assert(log.size == 1)
      assert(log.head.status.getCode == Status.Code.UNAVAILABLE)
      assert(log.head.status.getDescription == "client closed")
    }
  }

  test("Watch with synchronous throw from jetcd.watch") {
    // Test plan: Verify that a synchronous exception from `jetcd.watch(...)` (which is the path
    // jetcd takes when the watch client is closed: it throws `ClosedWatchClientException` rather
    // than reporting via `onError`/`onCompleted`) is routed through the watch callback as a
    // `Status` error rather than escaping into the StateMachineDriver and triggering an
    // `UNCAUGHT_STATE_MACHINE_ERROR` alert. Inject the synchronous throw via
    // `InterposingJetcdWrapper` so it triggers only after the initial read succeeds, start a
    // watch, and verify the callback sees the failure with the expected `Status` code and
    // description.

    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        new FakeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(
      client.initializeVersionHighWatermarkUnsafe(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)),
      Duration.Inf
    )
    val error = JetcdStatus.UNAVAILABLE.withDescription("watch client closed")
    jetcdWrapper.startThrowingFromWatches(new JetcdStatusRuntimeException(error))

    // Start watching. The initial read returns no rows, the state machine then attempts to start
    // the underlying etcd watch, and the synchronous throw must surface as a failure callback.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the synchronous throw to surface as a callback failure").await {
      val log: Vector[StatusOr[WatchEvent]] = callback.getLog
      // The state machine emits a `Causal` event after the successful initial read, then attempts
      // to start the watch, which throws and surfaces as a failure.
      assert(log.size == 2)
      assert(log.head == StatusOr.success(WatchEvent.Causal))
      assert(log.last.status.getCode == Status.Code.UNAVAILABLE)
      assert(log.last.status.getDescription == "watch client closed")
    }
  }

  test("Namespace read converts underlying jetcd-shaded errors to grpc-shaded ones") {
    // Test plan: Verify that failures returned from etcd for a read surface as a `Status` error,
    // converted from the etcd shaded gRPC library type to the version of `Status` used in the rest
    // of Dicer.
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        new FakeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    jetcdWrapper.startFailingGets(
      new JetcdStatusRuntimeException(JetcdStatus.INTERNAL.withDescription("foo"))
    )

    assertFailsWithStatus(client.readNamespace(), Status.INTERNAL.withDescription("foo"))
  }

  test("Write converts underlying jetcd-shaded errors to grpc-shaded ones") {
    // Test plan: Verify that failures returned from etcd for the transaction of each write
    // operation (initializing the version high watermark, creating a key and updating a key)
    // surface as a `Status` error, converted from the etcd shaded gRPC library type to the version
    // of `Status` used in the rest of Dicer. Commits succeed between the failing operations to set
    // up the next one.
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        new FakeTypedClock,
        EtcdClient.Config(NAMESPACE)
      )
    val failure: JetcdStatusRuntimeException =
      new JetcdStatusRuntimeException(JetcdStatus.UNAVAILABLE.withDescription("foo"))
    val expected: Status = Status.UNAVAILABLE.withDescription("foo")
    val initialWatermark: Version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)
    val createVersion: Version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1)

    jetcdWrapper.startFailingCommits(failure)
    assertFailsWithStatus(client.initializeVersionHighWatermarkUnsafe(initialWatermark), expected)

    jetcdWrapper.stopFailingCommits()
    Await.result(client.initializeVersionHighWatermarkUnsafe(initialWatermark), Duration.Inf)
    jetcdWrapper.startFailingCommits(failure)
    assertFailsWithStatus(
      client.write(
        "key",
        createVersion,
        bytes("value1"),
        previousVersionOpt = None
      ),
      expected
    )

    jetcdWrapper.stopFailingCommits()
    awaitSuccessfulWrite(
      client,
      "key",
      createVersion,
      "value1",
      previousVersionOpt = None
    )
    jetcdWrapper.startFailingCommits(failure)
    assertFailsWithStatus(
      client.write(
        "key",
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
        bytes("value2"),
        previousVersionOpt = Some(createVersion)
      ),
      expected
    )
  }

  test("Watch sees across different values for high bits") {
    // Test plan: Verify that a watcher does not treat versions with different high bits specially.
    // Verify this by writing values with different high bits and asserting
    // that the watcher receives them all.

    val client = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val version0 = Version(4, 1)
    val version1 = Version(6, 1)
    awaitSuccessfulWrite(
      client,
      "key",
      version = version0,
      "value01",
      previousVersionOpt = None
    )
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    val watchHandle = client.watch(WATCH_ARGS, callback)

    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(WatchEvent.VersionedValue(version0, bytes("value01")))
    expectedElements += StatusOr.success(WatchEvent.Causal)
    AssertionWaiter("Wait for initial value and causal event").await {
      assert(callback.getLog == expectedElements)
    }

    EtcdTestUtils.retryOnceOnWatermarkError {
      awaitSuccessfulWrite(
        client,
        "key",
        version = version1,
        "value11",
        previousVersionOpt = Some(version0)
      )
    }
    expectedElements += StatusOr.success(WatchEvent.VersionedValue(version1, bytes("value11")))
    AssertionWaiter("Wait for value11").await {
      assert(callback.getLog == expectedElements)
    }

    // Write a new value with a third store incarnation and verify that the watcher receives it as
    // well.
    val version2 = Version(8, 1)
    EtcdTestUtils.retryOnceOnWatermarkError {
      awaitSuccessfulWrite(
        client,
        "key",
        version = version2,
        "value21",
        previousVersionOpt = Some(version1)
      )
    }
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        version2,
        bytes("value21")
      )
    )
    AssertionWaiter("Wait for value21").await {
      assert(callback.getLog == expectedElements)
    }

    // Cancel the watch and verify that the watcher sees the cancellation.
    val cancelStatus = Status.CANCELLED.withDescription("my test")
    watchHandle.cancel(cancelStatus)
    expectedElements += StatusOr.error(cancelStatus)

    AssertionWaiter("Wait for cancellation").await {
      assert(callback.getLog == expectedElements)
    }
  }

  test("InterposingJetcdWrapper allows watches to be paused and resumed") {
    // Test plan: Verify that the InterposingJetcdWrapper queues watch events after
    // `pauseCurrentWatch` is called and releases them and resumes normal delivery after
    // `resumeCurrentWatch` is called. Cause gets to fail once the watch is established to ensure
    // that backup polling does not give the state machine an alternate path to discovering updates.
    val sec = FakeSequentialExecutionContext.create("watcher")
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(NAMESPACE))
    Await.result(client.initializeVersionHighWatermarkUnsafe(Version.MIN), Duration.Inf)

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    val watchHandle = client.watch(WATCH_ARGS, callback)

    // Verify that the watcher sees the initial `Causal` event.
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(WatchEvent.Causal)

    AssertionWaiter("Wait for Causal event").await {
      assert(callback.getLog == expectedElements)
    }

    // Pause delivery of watch events.
    jetcdWrapper.pauseCurrentWatch()

    // Cause gets to fail so that backup polling can't help.
    jetcdWrapper.startFailingGets(new StatusException(Status.UNAVAILABLE))

    // Write two values that won't be immediately delivered due to the pause.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
      "value1",
      previousVersionOpt = None
    )
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
      "value2",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 1))
    )

    // The events supplied to the callback should not change because the watch is paused. Advance
    // the fake clock and sleep a bit to give the events a chance to be delivered, and verify that
    // no new events have been delivered.
    Await.result(sec.call {
      sec.getClock.advanceBy(WATCH_ARGS.backupPollingInterval)
    }, Duration.Inf)
    // Note that we generally discourage sleeping in tests, but in this case we're checking for a
    // "non-event". We choose a short duration here (100ms) which should be enough to cause this
    // test to fail with very high probability (except for during very slow test runs).
    Thread.sleep(100)
    assert(callback.getLog == expectedElements)

    // Now unpause delivery of watch events and make sure the queued events are delivered.
    jetcdWrapper.resumeCurrentWatch()

    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
        bytes("value1")
      )
    )

    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
        bytes("value2")
      )
    )
    AssertionWaiter("Wait for all values including value2 after watch is unpaused").await {
      assert(callback.getLog == expectedElements)
    }

    // Write one more new value and verify that the watcher sees it.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 3),
      "value3",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 2))
    )
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 3),
        bytes("value3")
      )
    )
    AssertionWaiter("Wait for value3").await {
      assert(callback.getLog == expectedElements)
    }

    watchHandle.cancel(Status.CANCELLED)
  }

  test("Watcher does backup polling in case underlying etcd watch is laggy.") {
    // Test plan:
    // - Verify that the watcher does backup polling, such that even if the watch is stuck, the
    //   watcher still delivers new watch events after the backup polling interval has passed.
    // - Verify that if the backup polling fails, then it is retried after an appropriate interval.
    // - Verify that the lagging watch gauge starts out at 0, is set to 1 when the watch is paused
    //   and lagging, and resets to 0 when the watch is resumed and allowed to catch up.
    val sec = FakeSequentialExecutionContext.create("watcher")
    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(sec.getClock, EtcdClient.Config(NAMESPACE))
    Await.result(client.initializeVersionHighWatermarkUnsafe(Version.MIN), Duration.Inf)

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    val watchHandle = client.watch(WATCH_ARGS, callback)

    // Verify that the watcher sees the initial `Causal` event.
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(WatchEvent.Causal)

    AssertionWaiter("Wait for Causal event").await {
      assert(callback.getLog == expectedElements)
      // Initially the watch should not be lagging
      assert(getWatchLaggingGaugeValue("key") == 0.0)
    }

    // Pause delivery of watch events. Note however that we allow reads to continue to succeed so
    // that backup polling can work.
    jetcdWrapper.pauseCurrentWatch()

    // Overwrite the key while the watch is paused. The next backup poll should deliver value2.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
      "value1",
      previousVersionOpt = None
    )
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
      "value2",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 1))
    )

    // The callback should still be waiting just before the poll is due.
    sec.getClock.advanceBy(WATCH_ARGS.backupPollingInterval - 1.nanos)
    // Note that we generally discourage sleeping in tests, but in this case we're checking for a
    // "non-event". We choose a short duration here (100ms) which should be enough to cause this
    // test to fail with very high probability (except for during very slow test runs).
    Thread.sleep(100)
    assert(callback.getLog == expectedElements)

    // At the polling deadline the callback should receive the current value.
    sec.getClock.advanceBy(1.nanos)
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 2),
        bytes("value2")
      )
    )

    AssertionWaiter("Wait for latest value while watch is paused").await {
      assert(callback.getLog == expectedElements)
      // The watch lagging gauge should now be set to 1.0 since the watch is lagging.
      assert(getWatchLaggingGaugeValue("key") == 1.0)
    }

    // Also cause reads to start failing and write another value, causing the callback not to
    // receive the new value from the next backup polling attempt. Allows reads to succeed again
    // and wait another polling interval and verify that the value now succeeds.
    jetcdWrapper.startFailingGets(new StatusException(Status.UNAVAILABLE))

    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 3),
      "value3",
      previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 2))
    )
    sec.getClock.advanceBy(WATCH_ARGS.backupPollingInterval)
    // Note that we generally discourage sleeping in tests, but in this case we're checking for a
    // "non-event". We choose a short duration here (100ms) which should be enough to cause this
    // test to fail with very high probability (except for during very slow test runs).
    Thread.sleep(100)
    assert(callback.getLog == expectedElements, "No new value can be received yet")

    // Stop failing reads, allow the backup polling interval to elapse, and verify we now see the
    // value.
    jetcdWrapper.stopFailingGets()
    sec.getClock.advanceBy(WATCH_ARGS.backupPollingInterval)
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(Version(ARBITRARY_NON_NEGATIVE_VALUE, 3), bytes("value3"))
    )
    AssertionWaiter("Wait for value3 after reads are allowed to succeed again").await {
      assert(callback.getLog == expectedElements)
      // Still lagging!
      assert(getWatchLaggingGaugeValue("key") == 1.0)
    }

    // Unpause the watch and verify that the watch stops lagging.
    jetcdWrapper.resumeCurrentWatch()
    AssertionWaiter("Wait for watch to stop lagging after unpausing it").await {
      assert(getWatchLaggingGaugeValue("key") == 0.0)
    }

    watchHandle.cancel(Status.CANCELLED)
  }

  test("Watcher cancels watch after specified finite watch duration is exceeded.") {
    // Test plan: Verify that the watcher automatically cancels the watch after the configured watch
    // duration is exceeded, but no sooner than that. Do this by verifying that the callback
    // observes an item written to the store just before the watch expires, and that the callback
    // receives a cancellation event after the watch duration has passed.
    val sec = FakeSequentialExecutionContext.create("watcher")
    val watchDuration: FiniteDuration = 5.minutes
    val (client, _): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        sec.getClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(client.initializeVersionHighWatermarkUnsafe(Version.MIN), Duration.Inf)

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS.copy(watchDuration = watchDuration), callback)

    // Verify that the watcher sees the initial `Causal` event.
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(WatchEvent.Causal)

    AssertionWaiter("Wait for Causal event").await {
      assert(callback.getLog == expectedElements)
    }

    // Advance to just before the watch duration ends and ensure that a newly added item is
    // reported to the callback by the watch.
    val justBeforeWatchDuration: FiniteDuration = watchDuration - 1.nano
    sec.getClock.advanceBy(justBeforeWatchDuration)
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
      "value1",
      previousVersionOpt = None
    )
    expectedElements += StatusOr.success(
      WatchEvent.VersionedValue(Version(ARBITRARY_NON_NEGATIVE_VALUE, 1), bytes("value1"))
    )
    AssertionWaiter("Wait for value1 to be seen by callback").await {
      assert(callback.getLog == expectedElements)
    }

    // Advance the small additional time needed to reach the watch duration and verify that the
    // watch is cancelled.
    sec.getClock.advanceBy(watchDuration - justBeforeWatchDuration)
    expectedElements += StatusOr.error(Status.CANCELLED)
    AssertionWaiter("Wait for cancellation").await {
      assert(callback.getLog == expectedElements)
    }
  }

  test("Watcher never cancels watch with infinite watch duration.") {
    // Test plan: Advance the fake clock by ten days and verify the watch is still open.
    val sec = FakeSequentialExecutionContext.create("watcher")
    val (client, _): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        sec.getClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(client.initializeVersionHighWatermarkUnsafe(Version.MIN), Duration.Inf)

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)

    // Verify that the watcher sees the initial `Causal` event.
    val expectedElements = new mutable.ArrayBuffer[StatusOr[WatchEvent]]()
    expectedElements += StatusOr.success(WatchEvent.Causal)

    AssertionWaiter("Wait for Causal event").await {
      assert(callback.getLog == expectedElements)
    }

    // Advance the fake clock by a very long time and make sure the watch is not cancelled.
    sec.getClock.advanceBy(10.days)
    expectedElements += StatusOr.error(Status.CANCELLED)
    // Wait a short amount of real time to give asynchronous cancellation a chance to happen or
    // not.
    Thread.sleep(100)
    assert(!callback.getLog.contains(StatusOr.error(Status.CANCELLED)))
  }

  test("Write to new high bits requires predecessor with previous high bits value") {
    // Test plan: verify that the first write with a version with a new high bits value still
    // requires the correct predecessor to succeed, even though the predecessor version has a lower
    // value in its high bits.

    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val highBits0 = 10
    val highBits1 = 40

    val initialVersion = Version(highBits0, 1)
    awaitSuccessfulWrite(
      client,
      "key",
      initialVersion,
      "value01",
      previousVersionOpt = None
    )

    // Attempt to write in `highBits1`, naming previousVersionOpt = None, even though a
    // value exists with a version in `highBits0`, and expect that this fails with an
    // OccFailure.
    val writeResponse: WriteResponse = Await.result(
      client
        .write(
          "key",
          Version(highBits1, 1),
          bytes("value11"),
          previousVersionOpt = None
        ),
      Duration.Inf
    )
    writeResponse match {
      case WriteResponse.OccFailure(KeyState.Present(`initialVersion`, _)) =>
        ()
      case _ =>
        fail("Unexpected write response: " + writeResponse)
    }

    // The same write should succeed if the correct previous version is named.
    EtcdTestUtils.retryOnceOnWatermarkError {
      awaitSuccessfulWrite(
        client,
        "key",
        version = Version(highBits1, 1),
        "value11",
        previousVersionOpt = Some(initialVersion)
      )
    }
  }

  test("Metric recorded for successful write operation latency") {
    // Test plan: Verify that metrics are recorded for successful write operations.
    val oldWriteCount = getDicerEtcdClientOpLatencyHistogramCount(
      "create",
      NAMESPACE,
      "success",
      OperationResult.SUCCESS
    )
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 1),
      "value1",
      previousVersionOpt = None
    )

    // Wait for the write metric to be recorded.
    AssertionWaiter("Waiting for write metric to be recorded").await {
      assert(
        getDicerEtcdClientOpLatencyHistogramCount(
          "create",
          NAMESPACE,
          "success",
          OperationResult.SUCCESS
        ) >= oldWriteCount + 1
      )
    }
  }

  test("Metric recorded for OCC failure write operation latency") {
    // Test plan: Verify that metrics are recorded for successful write operations.
    val oldWriteCount =
      getDicerEtcdClientOpLatencyHistogramCount(
        "create",
        NAMESPACE,
        "success",
        OperationResult.WRITE_OCC_FAILURE_KEY_PRESENT
      )
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))

    // Write some initial value to the store so that the key exists.
    awaitSuccessfulWrite(
      client,
      "key",
      version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 41),
      "value",
      previousVersionOpt = None
    )

    // Attempt to write (create) the key with `previousVersionOpt = None`.
    awaitOccFailure(
      client
        .write(
          "key",
          version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
          bytes("value"),
          previousVersionOpt = None
        )
    )

    // Wait for the write metric to be recorded.
    AssertionWaiter("Waiting for write metric to be recorded").await {
      assert(
        getDicerEtcdClientOpLatencyHistogramCount(
          "create",
          NAMESPACE,
          "success",
          OperationResult.WRITE_OCC_FAILURE_KEY_PRESENT
        ) >= oldWriteCount + 1
      )
    }
  }

  test("Metric recorded for failed write operation latency") {
    // Test plan: Verify that metrics are recorded for failed write operations with the expected
    // gRPC code.
    val oldWriteCount =
      getDicerEtcdClientOpLatencyHistogramCount(
        "create",
        NAMESPACE,
        "failure",
        OperationResult.FAILURE
      )
    val client: EtcdClient = etcd.createEtcdClientAndInitializeStore(EtcdClient.Config(NAMESPACE))
    val bogusVersionValue: ByteSequence = ByteSequence.from("nonsensical/version", UTF_8)
    jetcdClient.getKVClient
      .put(
        ByteSequence.from(f"$NAMESPACE/key1/version", UTF_8),
        bogusVersionValue
      )
      .get()
    val future =
      client
        .write(
          "key1",
          version = Version(ARBITRARY_NON_NEGATIVE_VALUE, 42),
          bytes("value1"),
          previousVersionOpt = None
        )
    assertThrow[StatusException](f"Data corruption: malformed version") {
      Await.result(future, Duration.Inf)
    }

    // Wait for the write metric to be recorded.
    AssertionWaiter("Waiting for write metric to be recorded").await {
      assert(
        getDicerEtcdClientOpLatencyHistogramCount(
          "create",
          NAMESPACE,
          "failure",
          OperationResult.FAILURE
        ) >= oldWriteCount + 1
      )
    }
  }

  test("initializeVersionHighWatermarkUnsafe writes requested version") {
    // Test plan: verify that `initializeVersionHighWatermarkUnsafe()` writes the requested
    // version to etcd if the watermark is absent from the store, and reports `None` since no
    // watermark previously existed.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val watermark = Version(2, 4)

    val existingWatermarkOpt: Option[Version] =
      Await.result(client.initializeVersionHighWatermarkUnsafe(watermark), Duration.Inf)
    assert(existingWatermarkOpt.isEmpty)

    assert(
      readVersionHighWatermark(NAMESPACE)
        .contains("0000000000000002/0000000000000004")
    )
  }

  test("initializeVersionHighWatermarkUnsafe returns existing watermark without overwriting it") {
    // Test plan: verify that `initializeVersionHighWatermarkUnsafe()` returns the existing version
    // high watermark (as `Some`) when one is already present, and does not overwrite it. Verify by
    // initializing a watermark, then calling again with a different watermark and confirming the
    // returned value is the original watermark and the stored value is unchanged.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val watermark = Version(2, 4)
    val firstResultOpt: Option[Version] =
      Await.result(client.initializeVersionHighWatermarkUnsafe(watermark), Duration.Inf)
    assert(firstResultOpt.isEmpty)
    assert(
      readVersionHighWatermark(NAMESPACE)
        .contains("0000000000000002/0000000000000004")
    )

    // Try to write another version and assert that the pre-existing watermark is returned instead.
    val differentWatermark = Version(2, 5)
    val existingWatermarkOpt: Option[Version] =
      Await.result(client.initializeVersionHighWatermarkUnsafe(differentWatermark), Duration.Inf)
    assert(existingWatermarkOpt.contains(watermark))

    // The original value should still be there.
    assert(
      readVersionHighWatermark(NAMESPACE)
        .contains("0000000000000002/0000000000000004")
    )
  }

  test(
    "initializeVersionHighWatermarkUnsafe fails with DATA_LOSS when the existing " +
    "watermark is corrupted"
  ) {
    // Test plan: verify that `initializeVersionHighWatermarkUnsafe()` fails with DATA_LOSS when
    // a version high watermark is present but is not a valid Version.
    val client: EtcdClient = etcd.createEtcdClient(EtcdClient.Config(NAMESPACE))
    val invalidWatermark: String = "not-a-version"
    jetcdClient.getKVClient
      .put(
        ByteSequence.from(s"$NAMESPACE/__version_high_watermark", UTF_8),
        ByteSequence.from(invalidWatermark, UTF_8)
      )
      .get()

    assertThrow[StatusException]("DATA_LOSS") {
      Await.result(
        client.initializeVersionHighWatermarkUnsafe(
          Version(2, 4)
        ),
        Duration.Inf
      )
    }

    // Should not have touched the original, corrupted value:
    assert(readVersionHighWatermark(NAMESPACE).contains(invalidWatermark))
  }

  test("EtcdWatcher does not request advance and ignores read failures after cancel") {
    // Test plan: verify that EtcdWatcher does not request an advance call if it's already been
    // cancelled, and that it also ignores delayed read failures after cancellation, emitting no
    // actions.
    import EtcdWatcher.EtcdWatcherStateMachine

    val stateMachine =
      new EtcdWatcherStateMachine(WATCH_ARGS, loggerPrefix = "")
    val watcherTestDriver = new TestStateMachineDriver[
      EtcdWatcherStateMachine.Event,
      EtcdWatcherStateMachine.DriverAction](
      stateMachine
    )

    watcherTestDriver.onAdvance(
      sec.getClock.tickerTime(),
      sec.getClock.instant()
    )

    // Get the watcher into a watching state by sending an empty read.
    watcherTestDriver.onEvent(
      sec.getClock.tickerTime(),
      sec.getClock.instant(),
      EtcdWatcherStateMachine.Event.ReadSucceeded(
        new GetResponse(
          RangeResponse.newBuilder().setMore(false).build(),
          ByteSequence.EMPTY
        )
      )
    )

    // Fail the watch, which should put us into a failed state.
    watcherTestDriver.onEvent(
      sec.getClock.tickerTime(),
      sec.getClock.instant(),
      EtcdWatcherStateMachine.Event.EtcdWatchFailed(Status.UNAVAILABLE)
    )

    // Even if we call the state machine again, it shouldn't request any more advances from the
    // driver.
    assert(
      watcherTestDriver
        .onAdvance(
          sec.getClock.tickerTime(),
          sec.getClock.instant()
        )
        .nextTickerTime
      == TickerTime.MAX
    )

    // If a delayed read failure occurs, the state machine ignores it and still does not schedule
    // another advance call.
    assert(
      watcherTestDriver
        .onEvent(
          sec.getClock.tickerTime(),
          sec.getClock.instant(),
          EtcdWatcherStateMachine.Event.ReadFailed(Status.UNAVAILABLE)
        ) ==
      StateMachineOutput[EtcdWatcherStateMachine.DriverAction](TickerTime.MAX, Seq.empty)
    )
  }

  test("Reads and writes scoped to namespace") {
    // Test plan: verify that reads and writes are within the scope of a namespace by writing some
    // data to multiple namespaces and checking that reads only return the data for the correct
    // namespace.
    val client1: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(
        EtcdClient.Config(EtcdClient.KeyNamespace("namespace1"))
      )
    val client2: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(
        EtcdClient.Config(EtcdClient.KeyNamespace("namespace2"))
      )

    val version1 = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2)
    awaitSuccessfulWrite(
      client1,
      "key",
      version1,
      "value1",
      previousVersionOpt = None
    )

    val expected1 = Map("key" -> Seq(VersionedValue(version1, bytes("value1"))))
    assert(Await.result(client1.readNamespace(), Duration.Inf).values == expected1)
    assert(Await.result(client2.readNamespace(), Duration.Inf).values.isEmpty)

    // Write something to client2's namespace for the same key. There should be no conflict.
    val version2 = Version(ARBITRARY_NON_NEGATIVE_VALUE, 420000000L)
    awaitSuccessfulWrite(
      client2,
      "key",
      version2,
      "value2",
      previousVersionOpt = None
    )

    assert(Await.result(client1.readNamespace(), Duration.Inf).values == expected1)
    val expected2 = Map("key" -> Seq(VersionedValue(version2, bytes("value2"))))
    assert(Await.result(client2.readNamespace(), Duration.Inf).values == expected2)
  }

  test("High version watermark is maintained and checked separately for each namespace") {
    // Verify that EtcdClient checks high version watermark on a per-namespace basis and allows
    // non-monotonic writes across different namespaces. Verify this by writing a value for a key
    // to namespace1 with a higher version, then writing the same key to namespace2 with a lower
    // version. The second write should succeed even if it writes a lower version than the first
    // write, because it happens in a separate namespace.

    val client1: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(
        EtcdClient.Config(EtcdClient.KeyNamespace("namespace1"))
      )
    val client2: EtcdClient =
      etcd.createEtcdClientAndInitializeStore(
        EtcdClient.Config(EtcdClient.KeyNamespace("namespace2"))
      )

    val higherVersion = Version(ARBITRARY_NON_NEGATIVE_VALUE, 4)
    val lowerVersion = Version(ARBITRARY_NON_NEGATIVE_VALUE, 2)

    awaitSuccessfulWrite(
      client1,
      "key",
      higherVersion,
      "value1",
      previousVersionOpt = None
    )

    awaitSuccessfulWrite(
      client2,
      "key",
      lowerVersion,
      "value2",
      previousVersionOpt = None
    )
  }

  test("Timeout slow requests") {
    // Test plan: verify that requests to an unresponsive etcd are eventually timed out.

    val unresponsiveServer: DatabricksServerWrapper =
      ServerTestUtils.createUnresponsiveServer(port = 0)

    // Create a client whose timeout clock we can control and is pointed at the local unresponsive
    // server.
    val sec: FakeSequentialExecutionContext = FakeSequentialExecutionContext.create("timeout-test")
    val jetcdWrapper: JetcdWrapper = new JetcdWrapperImpl(
      sec,
      EtcdClient.createJetcdClient(
        etcdEndpoints = Seq(s"https://localhost:${unresponsiveServer.activePort()}"),
        tlsOptionsOpt = None
      )
    )
    val client: EtcdClient = EtcdClient.forTest(jetcdWrapper, EtcdClient.Config(NAMESPACE))

    // Kick off an async op, advance the clock to simulate a delay exceeding the internal timeout,
    // and verify that EtcdClient surfaces an error to the caller for both reads and writes.
    val readResponse: Future[NamespaceReadResponse] = client.readNamespace()
    sec.getClock.advanceBy(10.seconds)
    AssertionWaiter("read timeout").await {
      assertThrow[CompletionException]("DEADLINE_EXCEEDED") {
        Await.result(readResponse, Duration.Inf)
      }
    }

    val writeResponse: Future[WriteResponse] =
      client.write(
        "key",
        Version(ARBITRARY_NON_NEGATIVE_VALUE, 43),
        bytes("value3"),
        previousVersionOpt = Some(Version(ARBITRARY_NON_NEGATIVE_VALUE, 42))
      )
    sec.getClock.advanceBy(10.seconds)
    AssertionWaiter("write timeout").await {
      assertThrow[CompletionException]("DEADLINE_EXCEEDED") {
        Await.result(writeResponse, Duration.Inf)
      }
    }

    // Because of internal backup polling, unresponsive servers should also cause watches to time
    // out. watch() does not synchronously initiate a read; rather, a read is guaranteed to be
    // enqueued when watch() returns. To ensure that we sequence the clock advance after the read
    // is initiated, we must enqueue the clock advance on `sec` as well.
    val watchCallback: LoggingStreamCallback[WatchEvent] = new LoggingStreamCallback(sec)
    client.watch(WATCH_ARGS, watchCallback)
    sec.run { sec.getClock.advanceBy(10.seconds) }
    AssertionWaiter("watch timeout").await {
      val event: StatusOr[WatchEvent] = watchCallback.getLog.last
      assert(!event.isOk)
      assert(event.status.getDescription.contains("DEADLINE_EXCEEDED"))
    }
  }

  test("Client receives UNEXPECTED failure status for unexpected onComplete callback") {
    // Test plan: verify that if the client unexpectedly triggers an onComplete callback with
    // either a cancellation or failure callback, then this is converted to a watch failure with
    // an unexpected error, and that a CACHING_DEGRADED error is logged with
    // ETCD_CLIENT_UNEXPECTED_WATCH_FAILURE.
    val fakeClock = new FakeTypedClock

    val unexpectedWatchFailureCount: ChangeTracker[Int] = ChangeTracker(
      () =>
        MetricUtils.getPrefixLoggerErrorCount(
          Severity.DEGRADED,
          CachingErrorCode.ETCD_CLIENT_UNEXPECTED_WATCH_FAILURE,
          prefix = s"{namespace=$NAMESPACE, key=key}"
        )
    )

    val (client, jetcdWrapper): (EtcdClient, InterposingJetcdWrapper) =
      etcd.createEtcdClientWithInterposingJetcdWrapper(
        fakeClock,
        EtcdClient.Config(NAMESPACE)
      )
    Await.result(
      client.initializeVersionHighWatermarkUnsafe(Version(ARBITRARY_NON_NEGATIVE_VALUE, 0)),
      Duration.Inf
    )
    jetcdWrapper.startUnexpectedlyCompletingWatches()

    // Start watching.
    val callback = new LoggingStreamCallback[WatchEvent](sec)
    client.watch(WATCH_ARGS, callback)
    AssertionWaiter("Wait for the UNKNOWN failure to be reported").await {
      assert(callback.getLog.last.status.getCode == Status.Code.UNKNOWN)
    }
    assert(unexpectedWatchFailureCount.totalChange() == 1)
  }
}
