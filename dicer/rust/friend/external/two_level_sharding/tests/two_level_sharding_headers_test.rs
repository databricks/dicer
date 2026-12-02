use std::collections::HashMap;

use dicer_rust_external_types::SliceKey;
use dicer_rust_friend_external_slice_key_accessor::SliceKeyAccessor;
use dicer_rust_friend_external_two_level_sharding::{
    create_secondary_slice_key_header,
    get_secondary_slice_key_from_header,
};
use dicer_friend_external_test_proto_test_data_proto::dicer::friend::external::test::two_level_sharding_headers_test_data_p::decode_case_p::ExpectedOutcome;
use dicer_rust_testing::test_data::TWO_LEVEL_SHARDING_HEADERS_TEST_DATA;

#[test]
fn test_encode_cases() {
    // Test plan: For each encode case, verify that create_secondary_slice_key_header produces
    // exactly a single-entry map with the expected header name and base64 value.
    for case in &TWO_LEVEL_SHARDING_HEADERS_TEST_DATA.encode_cases {
        let secondary_slice_key: SliceKey = SliceKey::from_raw_bytes(case.secondary_slice_key());

        let headers: HashMap<String, String> =
            create_secondary_slice_key_header(&secondary_slice_key);

        assert_eq!(
            headers,
            HashMap::from([(
                case.expected_header_name().to_string(),
                case.expected_header_value().to_string(),
            )])
        );
    }
}

#[test]
fn test_decode_cases() {
    // Test plan: For each decode case, build the header map and verify that
    // get_secondary_slice_key_from_header returns the expected slice key, signals absence via
    // None, or fails with the expected message on malformed base64, as the case dictates.
    for case in &TWO_LEVEL_SHARDING_HEADERS_TEST_DATA.decode_cases {
        let headers: HashMap<String, String> = case
            .headers
            .iter()
            .map(|entry| (entry.name().to_string(), entry.value().to_string()))
            .collect();

        let result: Result<Option<SliceKey>, _> = get_secondary_slice_key_from_header(&headers);

        match case
            .expected_outcome
            .as_ref()
            .expect("Expected outcome must be set")
        {
            ExpectedOutcome::ExpectedSliceKey(slice_key_bytes) => {
                let expected_slice_key: SliceKey = SliceKey::from_raw_bytes(slice_key_bytes);
                assert_eq!(result.expect("Valid base64"), Some(expected_slice_key));
            }
            ExpectedOutcome::ExpectedAbsent(_) => {
                assert_eq!(result.expect("Empty secondary slice key header"), None);
            }
            ExpectedOutcome::ExpectedErrorMessage(expected_error_message) => {
                let status = result.expect_err("decoding must fail");
                assert!(
                    status.message().contains(expected_error_message),
                    "unexpected error message: {}",
                    status.message()
                );
            }
        }
    }
}

#[test]
fn test_round_trip_cases() {
    // Test plan: For each round-trip case, verify that serializing a slice key into a header
    // and then parsing it back returns the original key.
    for case in &TWO_LEVEL_SHARDING_HEADERS_TEST_DATA.round_trip_cases {
        let secondary_slice_key: SliceKey = SliceKey::from_raw_bytes(case.secondary_slice_key());

        let headers: HashMap<String, String> =
            create_secondary_slice_key_header(&secondary_slice_key);

        assert_eq!(
            get_secondary_slice_key_from_header(&headers).expect("Valid base64"),
            Some(secondary_slice_key)
        );
    }
}
