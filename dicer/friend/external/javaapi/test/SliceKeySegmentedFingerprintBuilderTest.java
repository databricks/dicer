package com.databricks.dicer.friend.external.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.databricks.caching.util.javaapi.TestUtils;
import com.databricks.dicer.common.test.TestData.SliceKeySegmentedFingerprintBuilderTestDataP;
import com.databricks.dicer.common.test.TestData.SliceKeySegmentedFingerprintBuilderTestDataP.OperationP;
import com.databricks.dicer.common.test.TestData.SliceKeySegmentedFingerprintBuilderTestDataP.TestCaseP;
import com.databricks.dicer.external.javaapi.SliceKey;
import com.databricks.testing.DatabricksJavaTest;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

final class SliceKeySegmentedFingerprintBuilderTest extends DatabricksJavaTest {

  /** Golden test data shared with the Scala and Rust suites. */
  private static final SliceKeySegmentedFingerprintBuilderTestDataP TEST_DATA = loadTestData();

  /**
   * Reads the shared segmented builder test data from textproto.
   *
   * @throws RuntimeException if the test data cannot be read or parsed
   */
  private static SliceKeySegmentedFingerprintBuilderTestDataP loadTestData() {
    SliceKeySegmentedFingerprintBuilderTestDataP.Builder builder =
        SliceKeySegmentedFingerprintBuilderTestDataP.newBuilder();
    try {
      TestUtils.loadTestData(
          "dicer/common/test/data/slice_key_segmented_fingerprint_builder_test_data.textproto",
          builder);
    } catch (IOException e) {
      throw new RuntimeException("Failed to load segmented builder golden test data", e);
    }
    return builder.build();
  }

  @Test
  void segmentedBuilderGoldenBytes() {
    // Test plan: Verify that the segmented builder produces the expected raw key bytes using
    // the shared test cases, including empty segments and the eight-segment limit.
    assertThat(TEST_DATA.getTestCasesList())
        .as("Segmented builder golden test data must not be empty")
        .isNotEmpty();

    for (TestCaseP testCase : TEST_DATA.getTestCasesList()) {
      String description = testCase.getDescription();
      SliceKeySegmentedFingerprintBuilder builder = SliceKeySegmentedFingerprintBuilder.create();
      for (OperationP operation : testCase.getOperationsList()) {
        switch (operation.getOperationCase()) {
          case PUT_LONG -> builder.putLong(operation.getPutLong());
          case PUT_STRING -> builder.putString(operation.getPutString());
          case PUT_BYTES -> builder.putBytes(operation.getPutBytes());
          case NEXT_FINGERPRINT -> builder.nextFingerprint();
          case OPERATION_NOT_SET ->
              throw new IllegalArgumentException("Operation not set in test data: " + description);
        }
      }
      SliceKey key = builder.build();
      byte[] expectedBytes = new byte[testCase.getExpectedRawBytesCount()];
      for (int i = 0; i < expectedBytes.length; i++) {
        expectedBytes[i] = (byte) testCase.getExpectedRawBytes(i);
      }
      ByteString expectedRawBytes = ByteString.copyFrom(expectedBytes);
      assertThat(key.toRawBytes())
          .as("Builder test case '%s' should produce expected raw bytes", description)
          .isEqualTo(expectedRawBytes);
    }
  }

  // Not in the shared test data because it covers the Java-specific `putBytes` overloads, which
  // the test data cannot distinguish.
  @Test
  void fingerprintsEachSegmentInOrder() {
    // Test plan: Verify that the key is the concatenation of each segment's fingerprint, including
    // a trailing empty segment. Do this by building a three-segment key with every put overload
    // and comparing it with single-segment keys built from the same values.
    SliceKey key =
        SliceKeySegmentedFingerprintBuilder.create()
            .putString("workspace")
            .putLong(123L)
            .nextFingerprint()
            .putBytes(ByteString.copyFromUtf8("table"))
            .putBytes(ByteBuffer.wrap(new byte[] {1, 2}))
            .putBytes(new byte[] {3, 4})
            .nextFingerprint()
            .build();
    SliceKey first = SliceKey.newFingerprintBuilder().putString("workspace").putLong(123L).build();
    SliceKey second =
        SliceKey.newFingerprintBuilder()
            .putString("table")
            .putBytes(new byte[] {1, 2, 3, 4})
            .build();
    SliceKey empty = SliceKey.newFingerprintBuilder().build();
    assertThat(key.toRawBytes())
        .isEqualTo(first.toRawBytes().concat(second.toRawBytes()).concat(empty.toRawBytes()));
  }

  // Not in the shared test data because the Rust builder is consumed by `build()`, so reusing a
  // builder is Java-specific.
  @Test
  void buildLeavesTheBuilderUsable() {
    // Test plan: Verify that `build()` does not modify the builder. Do this by building the same
    // builder repeatedly, then putting more values into its open segment and starting another
    // segment, and comparing each key with one built by a fresh builder from the same values.
    SliceKeySegmentedFingerprintBuilder builder =
        SliceKeySegmentedFingerprintBuilder.create()
            .putString("first")
            .nextFingerprint()
            .putLong(1L);
    SliceKey key = builder.build();
    assertThat(builder.build()).isEqualTo(key);

    builder.putLong(2L);
    SliceKey keyAfterPut =
        SliceKeySegmentedFingerprintBuilder.create()
            .putString("first")
            .nextFingerprint()
            .putLong(1L)
            .putLong(2L)
            .build();
    assertThat(builder.build()).isEqualTo(keyAfterPut);

    builder.nextFingerprint().putString("third");
    SliceKey keyAfterNextFingerprint =
        SliceKeySegmentedFingerprintBuilder.create()
            .putString("first")
            .nextFingerprint()
            .putLong(1L)
            .putLong(2L)
            .nextFingerprint()
            .putString("third")
            .build();
    assertThat(builder.build()).isEqualTo(keyAfterNextFingerprint);
  }

  // Not in the shared test data because Rust rejects a ninth segment at compile time, so the test
  // data only contains valid keys.
  @Test
  void buildThrowsForMoreThanEightSegments() {
    // Test plan: Verify that `build()` throws once a ninth segment is started, including after a
    // put and with a tenth segment, and that `nextFingerprint()` itself does not throw.
    SliceKeySegmentedFingerprintBuilder builder = SliceKeySegmentedFingerprintBuilder.create();
    for (int i = 0; i < 8; i++) {
      builder.nextFingerprint();
    }
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("must not exceed 8 segments, got 9");
    builder.putLong(9L);
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("must not exceed 8 segments, got 9");
    builder.nextFingerprint();
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("must not exceed 8 segments, got 10");
  }
}
