use tonic::Code;
use caching_rust_util_testing::test_utils::check_rel_ops;
use common_conf_rust_static_flag_test::{
    static_flag_override_guard,
    StaticFlagOverrideGuard,
};
use dicer_rust_external_types::ResourceAddress;
use dicer_rust_testing::data_helpers::check_equality;
use dicer_rust_testing::test_data::RESOURCE_ADDRESS_TEST_DATA;

/// Returns a guard that enables strict equality for resource addresses created while it is alive.
fn enable_strict_eq() -> StaticFlagOverrideGuard {
    static_flag_override_guard("databricks.dicer.enableResourceAddressStrictEq", true).unwrap()
}

// Tests run one at a time (`RUST_TEST_THREADS=1` in BUILD.bazel), because enabling strict equality
// overrides a process-wide flag.

#[test]
fn test_ordering() {
    // Test plan: Verify that comparison operations work as expected for ResourceAddress instances
    // using the ordered URIs from shared test data.
    let ordered_resources: Vec<ResourceAddress> = RESOURCE_ADDRESS_TEST_DATA
        .ordered_uris
        .iter()
        .map(|uri: &String| ResourceAddress::new(uri).unwrap())
        .collect();
    assert!(!ordered_resources.is_empty(), "ordered_uris is empty");
    check_rel_ops(&ordered_resources);
}

#[test]
fn test_equality() {
    // Test plan: Define groups of equivalent resources and verify that equality works as expected.
    let equality_groups: Vec<Vec<ResourceAddress>> = RESOURCE_ADDRESS_TEST_DATA
        .equality_groups
        .iter()
        .map(|group| {
            group
                .uris
                .iter()
                .map(|uri: &String| ResourceAddress::new(uri).unwrap())
                .collect()
        })
        .collect();
    assert!(!equality_groups.is_empty(), "equality_groups is empty");
    check_equality(&equality_groups);
}

#[test]
fn test_ordering_with_strict_eq() {
    // Test plan: Verify that with strict equality enabled, ResourceAddress instances compare as the
    // exact strings they were created from. Do this by checking comparisons over the strict
    // equality test data, which is in increasing string order (e.g. with ports in lexicographic
    // rather than numeric order) and includes URIs that are equal as URIs.
    let _guard: StaticFlagOverrideGuard = enable_strict_eq();
    let ordered_resources: Vec<ResourceAddress> = RESOURCE_ADDRESS_TEST_DATA
        .strict_eq_distinct_uris
        .iter()
        .map(|uri: &String| ResourceAddress::new(uri).unwrap())
        .collect();
    assert!(!ordered_resources.is_empty(), "strict_eq_distinct_uris is empty");
    check_rel_ops(&ordered_resources);
}

#[test]
fn test_equality_with_strict_eq() {
    // Test plan: Verify that with strict equality enabled, a ResourceAddress compares as the exact
    // string it was created from. Do this by putting each URI from the strict equality test data,
    // including ones that are equal as URIs, in its own group with two addresses created from it.
    let _guard: StaticFlagOverrideGuard = enable_strict_eq();
    let equality_groups: Vec<Vec<ResourceAddress>> = RESOURCE_ADDRESS_TEST_DATA
        .strict_eq_distinct_uris
        .iter()
        .map(|uri: &String| {
            vec![ResourceAddress::new(uri).unwrap(), ResourceAddress::new(uri).unwrap()]
        })
        .collect();
    assert!(!equality_groups.is_empty(), "strict_eq_distinct_uris is empty");
    check_equality(&equality_groups);
}

#[test]
fn test_as_str() {
    // Test plan: Verify that a ResourceAddress displays as exactly the string it was created from,
    // including URIs that `Uri` would display differently (e.g. by adding a "/" path).
    for raw_uri in &RESOURCE_ADDRESS_TEST_DATA.strict_eq_distinct_uris {
        let resource: ResourceAddress = ResourceAddress::new(raw_uri).unwrap();
        assert_eq!(resource.as_str(), raw_uri);
        assert_eq!(&resource.to_string(), raw_uri);
    }
}

#[test]
fn test_unsupported_uri() {
    // Test plan: Verify that an error is returned when constructing a ResourceAddress from
    // unsupported URIs.
    assert!(
        !RESOURCE_ADDRESS_TEST_DATA.unsupported_uri_cases.is_empty(),
        "unsupported_uri_cases is empty"
    );
    for unsupported_case in &RESOURCE_ADDRESS_TEST_DATA.unsupported_uri_cases {
        let uri: &str = unsupported_case.uri.as_ref().unwrap();
        let expected_error_message: &str =
            unsupported_case.expected_error_message.as_ref().unwrap();

        let error = ResourceAddress::new(uri).unwrap_err();
        assert_eq!(error.code(), Code::InvalidArgument);
        assert!(
            error.message().contains(expected_error_message),
            "Expected error message containing {:?}, but was {:?}",
            expected_error_message,
            error.message()
        );
    }
}
