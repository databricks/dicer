use std::collections::VecDeque;

use caching_rust_util_testing::test_utils::check_rel_ops;
use dicer_rust_external_types::{
    HighSliceKey,
    HighSliceKeyRef,
    NextFingerprint,
    SliceKey,
    SliceKeyBuilder,
    SliceKeyError,
    SliceKeySegmentedFingerprintBuilder,
};
use dicer_rust_testing::data_helpers::check_equality;
use dicer_rust_testing::test_data::slice_key_segmented_fingerprint_builder_test_data_p::{
    operation_p::Operation as SegmentedBuilderOperation,
    OperationP,
    TestCaseP,
};
use dicer_rust_testing::test_data::slice_key_test_data_p::farmhash_builder_test_case_p::builder_operation_p::Operation;
use dicer_rust_testing::test_data::{
    SLICE_KEY_SEGMENTED_FINGERPRINT_BUILDER_TEST_DATA,
    SLICE_KEY_TEST_DATA,
};
use dicer_rust_testing::test_slice_utils::{
    high_slice_key_from_proto,
    identity_bytes,
    slice_key_from_proto,
    successor,
};

/// Returns a copy of the ordered HighSliceKey values from shared test data.
fn ordered_high_slice_keys() -> Vec<HighSliceKey> {
    SLICE_KEY_TEST_DATA
        .ordered_high_slice_keys
        .iter()
        .map(high_slice_key_from_proto)
        .collect()
}

/// Returns `builder` with the put operations applied to its open segment, in order.
///
/// PRECONDITION: Each operation is set and is a put operation.
fn apply_put_operations<const N: usize>(
    mut builder: SliceKeySegmentedFingerprintBuilder<N>,
    operations: &[OperationP],
) -> SliceKeySegmentedFingerprintBuilder<N> {
    for operation in operations {
        builder = match operation.operation.as_ref().expect("operation must be set") {
            SegmentedBuilderOperation::PutLong(value) => builder.put_long(*value),
            SegmentedBuilderOperation::PutString(value) => builder.put_string(value),
            SegmentedBuilderOperation::PutBytes(value) => builder.put_bytes(value),
            SegmentedBuilderOperation::NextFingerprint(_) => {
                panic!("segment operations must not contain next_fingerprint")
            }
        };
    }
    builder
}

/// Builds a key by applying `operations` in order to a new segmented fingerprint builder.
///
/// PRECONDITION: Each operation is set.
/// PRECONDITION: `operations` contains at most seven `next_fingerprint` operations.
fn build_segmented_key(operations: &[OperationP]) -> SliceKey {
    let mut operations_by_segment: VecDeque<&[OperationP]> = operations
        .split(|operation| {
            matches!(operation.operation, Some(SegmentedBuilderOperation::NextFingerprint(_)))
        })
        .collect();
    assert!(operations_by_segment.len() <= 8, "at most eight segments are supported");

    // Each next_fingerprint call changes the builder's type, so these stages cannot be a loop.
    let builder: SliceKeySegmentedFingerprintBuilder<1> = apply_put_operations(
        SliceKey::fingerprint_builder(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<2> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<3> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<4> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<5> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<6> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<7> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    if operations_by_segment.is_empty() {
        return builder.build();
    }
    let builder: SliceKeySegmentedFingerprintBuilder<8> = apply_put_operations(
        builder.next_fingerprint(),
        operations_by_segment.pop_front().unwrap(),
    );
    builder.build()
}

#[test]
fn test_ordering() {
    // Test plan: Perform generic tests of ordering operators given a manually constructed sequence
    // of SliceKey values in the expected sort order from the shared test data.
    let ordered_slice_keys: Vec<HighSliceKey> = ordered_high_slice_keys();
    check_rel_ops(&ordered_slice_keys);
}

#[test]
fn test_equality() {
    // Test plan: Perform generic tests of equality and hash-code logic given a manually constructed
    // set of equality groups, and using our sample ordered slice keys.

    // Create equality groups from the ordered slice keys.
    let ordered_slice_keys: Vec<HighSliceKey> = ordered_high_slice_keys();
    let equality_groups: Vec<Vec<HighSliceKey>> = ordered_slice_keys
        .into_iter()
        .map(|key: HighSliceKey| {
            // Create three references: two clones and the original key
            vec![key.clone(), key.clone(), key]
        })
        .collect();

    check_equality(&equality_groups);
}

#[test]
fn test_slice_key_debug() {
    // Test plan: format! SliceKey values from shared proto test data.
    // Verify that the string representations match the expected values
    // specified in the test data.

    for test_case in &SLICE_KEY_TEST_DATA.to_string_test_cases {
        let slice_key_proto = test_case.slice_key.as_ref().unwrap();
        let slice_key: SliceKey = slice_key_from_proto(slice_key_proto);
        let expected_string: &str = test_case.expected_string.as_ref().unwrap();

        if test_case.is_successor() {
            // Test the successor representation (append a null byte).
            let successor_key: SliceKey = successor(&slice_key);
            assert_eq!(
                format!("{:?}", successor_key),
                expected_string,
                "Successor of slice key should match expected string"
            );
        } else {
            // Test the regular representation
            assert_eq!(
                format!("{:?}", slice_key),
                expected_string,
                "Slice key should match expected string"
            );
        }
    }
}

#[test]
fn test_min() {
    // Test plan: Verify that the minimum key is the empty key.
    assert_eq!(SliceKey::MIN, identity_bytes(b""));
}

#[test]
#[allow(deprecated)]
fn test_farmhash_fingerprint64() {
    // Test plan: Verify that the farmhash fingerprint64 function produces the expected results
    // for known inputs (testing deprecated API for backward compatibility).

    // Test "Hello" -> 0x87206b321e7cc8d5
    let hello_key: SliceKey = SliceKey::new_farmhash_fingerprint64(b"Hello");
    assert_eq!(format!("{:?}", hello_key), "0x87206b321e7cc8d5");

    // Test "Foo" -> 0x19f3e313e51cd78a
    let foo_key: SliceKey = SliceKey::new_farmhash_fingerprint64(b"Foo");
    assert_eq!(format!("{:?}", foo_key), "0x19f3e313e51cd78a");

    // Test "Fili" -> 0x590de492bef412fc
    let fili_key: SliceKey = SliceKey::new_farmhash_fingerprint64(b"Fili");
    assert_eq!(format!("{:?}", fili_key), "0x590de492bef412fc");
}

#[test]
fn test_high_slice_key_as_ref() {
    // Test plan: Verify that `as_ref` returns an equivalent high slice key ref.
    let key: SliceKey = identity_bytes(&[0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF]);
    assert_eq!(HighSliceKey::Finite(key.clone()).as_ref(), HighSliceKeyRef::Finite(&key));
    assert_eq!(HighSliceKey::Infinity.as_ref(), HighSliceKeyRef::Infinity);
}

#[test]
fn test_high_slice_key_ref_to_owned() {
    // Test plan: Verify that `to_owned` returns an equivalent high slice key.
    let key: SliceKey = identity_bytes(&[0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF]);
    assert_eq!(HighSliceKeyRef::Finite(&key).to_owned(), HighSliceKey::Finite(key));
    assert_eq!(HighSliceKeyRef::Infinity.to_owned(), HighSliceKey::Infinity);
}

#[test]
fn test_high_slice_key_cross_type_equality() {
    // Test plan: Verify that comparison between `HighSliceKey` and `HighSliceKeyRef`
    // yields the expected results.
    let ordered_high_slice_keys: Vec<HighSliceKey> = ordered_high_slice_keys();
    for (i, key1) in ordered_high_slice_keys.iter().enumerate() {
        for (j, key2) in ordered_high_slice_keys.iter().enumerate() {
            assert_eq!(*key1 == key2.as_ref(), i == j);
            assert_eq!(key1.as_ref() == *key2, i == j);
        }
    }
}

#[test]
fn test_fingerprint_builder() {
    // Test plan: Verify that the farmhash fingerprint64 builder produces the expected results
    // using test cases from shared proto test data.

    for test_case in &SLICE_KEY_TEST_DATA.farmhash_builder_test_cases {
        let description: &str = test_case.description.as_ref().unwrap();
        let expected_raw_bytes: Vec<u8> = test_case
            .expected_raw_bytes
            .iter()
            .map(|&b| b as u8)
            .collect();

        // Build the key by applying operations
        let mut builder = SliceKey::fingerprint_builder();
        for op in &test_case.operations {
            match &op.operation {
                Some(Operation::PutLong(value)) => {
                    builder = builder.put_long(*value);
                }
                Some(Operation::PutString(value)) => {
                    builder = builder.put_string(value);
                }
                Some(Operation::PutBytes(value)) => {
                    builder = builder.put_bytes(value);
                }
                None => {}
            }
        }
        let key: SliceKey = builder.build();

        assert_eq!(
            key.to_raw_bytes(),
            expected_raw_bytes.as_slice(),
            "Builder test case '{}' should produce expected bytes",
            description
        );
    }

    // Additional verification: empty builder should not equal MIN
    let empty_key: SliceKey = SliceKey::fingerprint_builder().build();
    assert_ne!(empty_key, SliceKey::MIN);
}

#[test]
fn test_segmented_builder_golden_bytes() {
    // Test plan: Verify that the builder produces the expected key bytes for each test case. Verify
    // this by applying the operations in order to a new builder and comparing the complete key
    // with the expected bytes, including fingerprints for empty segments.

    let test_cases: &[TestCaseP] = &SLICE_KEY_SEGMENTED_FINGERPRINT_BUILDER_TEST_DATA.test_cases;
    assert!(!test_cases.is_empty(), "Segmented builder golden test data must not be empty");
    for test_case in test_cases {
        let key: SliceKey = build_segmented_key(&test_case.operations);
        let expected_raw_bytes: Vec<u8> = test_case
            .expected_raw_bytes
            .iter()
            .map(|&byte| byte as u8)
            .collect();
        assert_eq!(
            key.to_raw_bytes(),
            expected_raw_bytes.as_slice(),
            "{}",
            test_case.description()
        );
    }
}

// Not in the shared test data because it checks the builder's `N` type parameter, which has no
// Scala equivalent.
#[test]
fn test_segment_builder_builds_exactly_n_segments() {
    // Test plan: Verify that a SliceKeySegmentedFingerprintBuilder<N> builds a SliceKey with
    // exactly N 8-byte segments, including a trailing empty segment, up to the maximum of 8
    // segments. Do this by annotating the builder type after each call and checking the built key's
    // length and segments, and by building a key with 8 segments and checking that it is 64 bytes
    // long.

    // Verify N == 2.
    let builder: SliceKeySegmentedFingerprintBuilder<1> =
        SliceKey::fingerprint_builder().put_string("Nori");
    let builder: SliceKeySegmentedFingerprintBuilder<2> = builder.next_fingerprint();
    let key: SliceKey = builder.build();
    // The trailing empty segment is included as the fingerprint of the empty input.
    let expected_raw_bytes: Vec<u8> = [
        SliceKey::fingerprint_builder()
            .put_string("Nori")
            .build()
            .to_raw_bytes(),
        SliceKey::fingerprint_builder().build().to_raw_bytes(),
    ]
    .concat();
    assert_eq!(key.to_raw_bytes(), expected_raw_bytes.as_slice());

    // Verify N == 3.
    let builder: SliceKeySegmentedFingerprintBuilder<3> = SliceKey::fingerprint_builder()
        .put_long(1)
        .next_fingerprint()
        .next_fingerprint();
    assert_eq!(builder.build().to_raw_bytes().len(), 3 * 8);

    // Verify N == 8.
    let builder: SliceKeySegmentedFingerprintBuilder<8> = SliceKey::fingerprint_builder()
        .next_fingerprint()
        .next_fingerprint()
        .next_fingerprint()
        .next_fingerprint()
        .next_fingerprint()
        .next_fingerprint()
        // Maximum number of segments. Calling this one more time is a compile error.
        .next_fingerprint();
    assert_eq!(builder.build().to_raw_bytes().len(), 64);
}

#[test]
#[allow(deprecated)]
fn test_farmhash_builder_vs_deprecated() {
    // Test plan: Verify that the builder produces the same result as the deprecated method for
    // single-bytes inputs using test cases from shared proto test data.

    for test_case in &SLICE_KEY_TEST_DATA.farmhash_builder_vs_deprecated_test_cases {
        let description: &str = test_case.description.as_ref().unwrap();
        let input_bytes: Vec<u8> = test_case.input_bytes.iter().map(|&b| b as u8).collect();

        // Verify: builder and deprecated method produce same result.
        let key_from_deprecated: SliceKey = SliceKey::new_farmhash_fingerprint64(&input_bytes);
        let key_from_builder: SliceKey = SliceKey::fingerprint_builder()
            .put_bytes(&input_bytes)
            .build();

        assert_eq!(
            key_from_builder, key_from_deprecated,
            "Builder test case '{}' should produce same result as deprecated method",
            description
        );

        // Verify: the raw bytes match expected.
        let expected_raw_bytes: Vec<u8> = test_case
            .expected_raw_bytes
            .iter()
            .map(|&b| b as u8)
            .collect();
        assert_eq!(
            key_from_builder.to_raw_bytes(),
            expected_raw_bytes.as_slice(),
            "Builder test case '{}' should produce expected raw bytes",
            description
        );
    }
}

#[test]
fn test_from_trusted_fingerprint() {
    // Test plan: Verify that from_trusted_fingerprint correctly creates SliceKeys for valid
    // inputs (bytes <= 32) and round-trips correctly, using ordered slice keys from shared test data.
    for high_slice_key in &ordered_high_slice_keys() {
        if let HighSliceKey::Finite(original) = high_slice_key {
            let bytes: &[u8] = original.to_raw_bytes();
            if bytes.len() <= 32 {
                let roundtrip: SliceKey =
                    SliceKey::from_trusted_fingerprint(bytes).expect("valid bytes");
                assert_eq!(&roundtrip, original, "Round trip should succeed for {:?}", original);
                assert_eq!(
                    roundtrip.to_raw_bytes(),
                    bytes,
                    "Bytes should match for {:?}",
                    original
                );
            }
        }
    }
}

#[test]
fn test_from_trusted_fingerprint_validation() {
    // Test plan: Verify that from_trusted_fingerprint correctly rejects invalid inputs (bytes > 32)
    // using test cases from shared proto test data.
    for test_case in &SLICE_KEY_TEST_DATA.from_trusted_fingerprint_error_test_cases {
        let raw_bytes: Vec<u8> = test_case.raw_bytes.iter().map(|&b| b as u8).collect();
        let expected_error: &str = test_case
            .expected_error
            .as_deref()
            .expect("test case must set expected_error");

        let result: Result<SliceKey, SliceKeyError> =
            SliceKey::from_trusted_fingerprint(&raw_bytes);
        assert!(result.is_err(), "Should reject {} bytes", raw_bytes.len());
        let err: SliceKeyError = result.unwrap_err();
        assert!(
            err.to_string().contains(expected_error),
            "Error message should contain '{}'",
            expected_error
        );
    }
}
