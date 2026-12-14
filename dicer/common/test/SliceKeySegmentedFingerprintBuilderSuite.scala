package com.databricks.dicer.common

import java.nio.ByteBuffer

import com.databricks.caching.util.TestUtils.{assertThrow, loadTestData}
import com.google.protobuf.ByteString
import com.databricks.dicer.common.test.SliceKeySegmentedFingerprintBuilderTestDataP
import com.databricks.dicer.common.test.SliceKeySegmentedFingerprintBuilderTestDataP.{
  OperationP,
  TestCaseP
}
import com.databricks.dicer.external.SliceKey
import com.databricks.dicer.friend.external.SliceKeySegmentedFingerprintBuilder
import com.databricks.testing.DatabricksTest

/** Tests for [[SliceKeySegmentedFingerprintBuilder]]. */
class SliceKeySegmentedFingerprintBuilderSuite extends DatabricksTest {

  /** Shared, language-neutral test data for [[SliceKeySegmentedFingerprintBuilder]]. */
  private val TEST_DATA: SliceKeySegmentedFingerprintBuilderTestDataP =
    loadTestData[SliceKeySegmentedFingerprintBuilderTestDataP](
      "dicer/common/test/data/slice_key_segmented_fingerprint_builder_test_data.textproto"
    )

  namedGridTest("segmented builder golden bytes")(
    TEST_DATA.testCases.map { testCase: TestCaseP =>
      testCase.getDescription -> testCase
    }
  ) { testCase: TestCaseP =>
    // Test plan: Verify that the builder produces the expected key bytes for each test case. Verify
    // this by applying the operations in order to a new builder and comparing the complete key
    // with the expected bytes.

    val builder = SliceKeySegmentedFingerprintBuilder.create()
    for (operation: OperationP <- testCase.operations) {
      operation.operation match {
        case OperationP.Operation.PutLong(value) => builder.putLong(value)
        case OperationP.Operation.PutString(value) => builder.putString(value)
        case OperationP.Operation.PutBytes(value) => builder.putBytes(value)
        case OperationP.Operation.NextFingerprint(_) => builder.nextFingerprint()
        case OperationP.Operation.Empty => fail("Empty operation in test data")
      }
    }
    val key: SliceKey = builder.build()
    val expectedBytes: Seq[Byte] = testCase.expectedRawBytes.map { byte: Int =>
      byte.toByte
    }
    val expectedRawBytes: ByteString = ByteString.copyFrom(expectedBytes.toArray)
    assertResult(expectedRawBytes)(key.toRawBytes)
  }

  // Not in the shared test data because it covers the Scala-specific `putBytes` overloads, which
  // the test data cannot distinguish.
  test("fingerprints each segment in order") {
    // Test plan: Verify that the key is the concatenation of each segment's fingerprint, including
    // a trailing empty segment. Do this by building a three-segment key with every put overload
    // and comparing it with single-segment keys built from the same values.
    val key: SliceKey = SliceKeySegmentedFingerprintBuilder
      .create()
      .putString("workspace")
      .putLong(123L)
      .nextFingerprint()
      .putBytes(ByteString.copyFromUtf8("table"))
      .putBytes(ByteBuffer.wrap(Array[Byte](1, 2)))
      .putBytes(Array[Byte](3, 4))
      .nextFingerprint()
      .build()
    val first: SliceKey = SliceKey
      .newFingerprintBuilder()
      .putString("workspace")
      .putLong(123L)
      .build()
    val second: SliceKey = SliceKey
      .newFingerprintBuilder()
      .putString("table")
      .putBytes(Array[Byte](1, 2, 3, 4))
      .build()
    val empty: SliceKey = SliceKey.newFingerprintBuilder().build()
    assert(key.toRawBytes == first.toRawBytes.concat(second.toRawBytes).concat(empty.toRawBytes))
  }

  // Not in the shared test data because the Rust builder is consumed by `build()`, so reusing a
  // builder is Scala-specific.
  test("build leaves the builder usable") {
    // Test plan: Verify that `build()` does not modify the builder. Do this by building the same
    // builder repeatedly, then putting more values into its open segment and starting another
    // segment, and comparing each key with one built by a fresh builder from the same values.
    val builder: SliceKeySegmentedFingerprintBuilder =
      SliceKeySegmentedFingerprintBuilder.create().putString("first").nextFingerprint().putLong(1L)
    val key: SliceKey = builder.build()
    assert(builder.build() == key)

    builder.putLong(2L)
    val keyAfterPut: SliceKey = SliceKeySegmentedFingerprintBuilder
      .create()
      .putString("first")
      .nextFingerprint()
      .putLong(1L)
      .putLong(2L)
      .build()
    assert(builder.build() == keyAfterPut)

    builder.nextFingerprint().putString("third")
    val keyAfterNextFingerprint: SliceKey = SliceKeySegmentedFingerprintBuilder
      .create()
      .putString("first")
      .nextFingerprint()
      .putLong(1L)
      .putLong(2L)
      .nextFingerprint()
      .putString("third")
      .build()
    assert(builder.build() == keyAfterNextFingerprint)
  }

  // Not in the shared test data because Rust rejects a ninth segment at compile time, so the test
  // data only contains valid keys.
  test("build throws for more than eight segments") {
    // Test plan: Verify that `build()` throws once a ninth segment is started, including after a
    // put and with a tenth segment, and that `nextFingerprint()` itself does not throw.
    val builder: SliceKeySegmentedFingerprintBuilder = SliceKeySegmentedFingerprintBuilder.create()
    for (_ <- 0 until 8) {
      builder.nextFingerprint()
    }
    assertThrow[IllegalArgumentException]("must not exceed 8 segments, got 9") {
      builder.build()
    }
    builder.putLong(9L)
    assertThrow[IllegalArgumentException]("must not exceed 8 segments, got 9") {
      builder.build()
    }
    builder.nextFingerprint()
    assertThrow[IllegalArgumentException]("must not exceed 8 segments, got 10") {
      builder.build()
    }
  }
}
