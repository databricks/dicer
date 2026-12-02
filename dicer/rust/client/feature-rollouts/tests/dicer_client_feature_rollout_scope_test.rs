use std::sync::LazyLock;

use tonic::{Code, Status};
use caching_rust_util_testing::parse_test_data;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutScopeP;
use dicer_client_feature_rollouts_test_proto_test_data_proto_buffa::dicer::client::featurerollouts::test as buffa_test_data;
use dicer_client_feature_rollouts_test_proto_test_data_proto::dicer::client::featurerollouts::test::DicerClientFeatureRolloutScopeTestDataP;
use dicer_rust_client_feature_rollouts::DicerClientFeatureRolloutScope;

static TEST_DATA: LazyLock<DicerClientFeatureRolloutScopeTestDataP> = LazyLock::new(|| {
    parse_test_data::<buffa_test_data::DicerClientFeatureRolloutScopeTestDataP, _>(
        "dicer/client/feature-rollouts/test/data/scope_test_data.textproto",
    )
});

#[test]
fn test_from_proto_accepts_valid_scope_protos() {
    // Test plan: Verify that from_proto accepts every valid scope proto from the shared
    // textproto. Do this by iterating over each `valid_scope_test_cases` entry, calling
    // from_proto, and asserting the returned scope's region_uri matches the input proto's
    // region_uri.
    for test_case in &TEST_DATA.valid_scope_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in ValidScopeTestCaseP");
        let proto: &DicerClientFeatureRolloutScopeP = test_case
            .scope_proto
            .as_ref()
            .expect("scope_proto must be set in ValidScopeTestCaseP");
        let expected_region_uri: &str = proto
            .region_uri
            .as_deref()
            .expect("scope_proto.region_uri must be set in ValidScopeTestCaseP");
        let scope: DicerClientFeatureRolloutScope =
            DicerClientFeatureRolloutScope::from_proto(proto).unwrap_or_else(|err: Status| {
                panic!("expected scope {description:?} to parse, got error: {err}")
            });
        assert_eq!(scope.region_uri(), expected_region_uri);
    }
}

#[test]
fn test_from_proto_rejects_invalid_scope_protos() {
    // Test plan: Verify that from_proto rejects every invalid scope proto from the shared
    // textproto. Do this by iterating over each `invalid_scope_test_cases` entry and asserting
    // from_proto returns an INVALID_ARGUMENT error whose message contains the expected substring.
    for test_case in &TEST_DATA.invalid_scope_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in InvalidScopeTestCaseP");
        let proto: &DicerClientFeatureRolloutScopeP = test_case
            .scope_proto
            .as_ref()
            .expect("scope_proto must be set in InvalidScopeTestCaseP");
        let expected_substring: &str = test_case
            .expected_error_substring
            .as_deref()
            .expect("expected_error_substring must be set in InvalidScopeTestCaseP");
        let err: Status = DicerClientFeatureRolloutScope::from_proto(proto).unwrap_err();
        assert_eq!(err.code(), Code::InvalidArgument, "unexpected code for {description:?}");
        assert!(
            err.message().contains(expected_substring),
            "expected error containing {expected_substring:?} for {description:?}, got: {err}"
        );
    }
}
