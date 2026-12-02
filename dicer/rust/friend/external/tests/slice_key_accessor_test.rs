use dicer_rust_external_types::{HighSliceKey, SliceKey, SliceKeyError};
use dicer_rust_friend_external_slice_key_accessor::SliceKeyAccessor;
use dicer_rust_testing::test_data::SLICE_KEY_TEST_DATA;
use dicer_rust_testing::test_slice_utils::high_slice_key_from_proto;

/// Returns a copy of the ordered HighSliceKey values from shared test data.
fn ordered_high_slice_keys() -> Vec<HighSliceKey> {
    SLICE_KEY_TEST_DATA
        .ordered_high_slice_keys
        .iter()
        .map(high_slice_key_from_proto)
        .collect()
}

#[test]
fn test_from_raw_bytes_and_to_raw_bytes() {
    // Test plan: Verify that fromRawBytes and toRawBytes correctly round-trip SliceKey instances
    // using ordered test cases from shared proto test data.

    // Setup: test successful round trips using ordered slice keys.
    for high_slice_key in &ordered_high_slice_keys() {
        if let HighSliceKey::Finite(original) = high_slice_key {
            // Verify: round trip through toRawBytes/fromRawBytes via accessor (as customers do).
            let bytes: &[u8] = original.to_raw_bytes();
            let roundtrip: SliceKey = SliceKey::from_raw_bytes(bytes);

            assert_eq!(&roundtrip, original, "Round trip should succeed for {:?}", original);
            assert_eq!(roundtrip.to_raw_bytes(), bytes, "Bytes should match for {:?}", original);
        }
    }
}

#[test]
fn test_from_raw_bytes_accepts_any_length() {
    // Test plan: Verify that fromRawBytes accepts bytes of any length without validation.
    // This property is critical for deserializing keys from future versions with larger size limits.

    // Verify: fromRawBytes accepts empty bytes (via accessor, as customers do).
    let empty_bytes: &[u8] = &[];
    let key_from_empty: SliceKey = SliceKey::from_raw_bytes(empty_bytes);
    assert_eq!(
        key_from_empty.to_raw_bytes(),
        empty_bytes,
        "fromRawBytes should accept empty bytes"
    );

    // Verify: fromRawBytes accepts bytes > 32 bytes (the current validation limit).
    // This is important for forward compatibility: if we increase the limit to 64 bytes in the
    // future, we need to be able to deserialize those keys.
    let long_bytes: Vec<u8> = (0..64).map(|i| i as u8).collect();
    let key_from_long: SliceKey = SliceKey::from_raw_bytes(&long_bytes);
    assert_eq!(
        key_from_long.to_raw_bytes(),
        long_bytes.as_slice(),
        "fromRawBytes should accept bytes longer than 32 bytes without validation"
    );

    // Verify: from_trusted_fingerprint REJECTS the same >32 byte input.
    let result: Result<SliceKey, SliceKeyError> = SliceKey::from_trusted_fingerprint(&long_bytes);
    assert!(result.is_err(), "from_trusted_fingerprint should reject 64 bytes");
    assert!(
        result.unwrap_err().to_string().contains("32"),
        "from_trusted_fingerprint error should mention 32-byte limit"
    );
}
