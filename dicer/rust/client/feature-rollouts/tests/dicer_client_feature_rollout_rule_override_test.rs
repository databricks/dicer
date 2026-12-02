use std::sync::LazyLock;

use tonic::{Code, Status};
use caching_rust_util_testing::parse_test_data;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::{
    DicerClientFeatureRolloutRuleOverrideP, DicerClientFeatureRolloutRuleP,
    DicerClientFeatureRolloutScopeP,
};
use dicer_client_feature_rollouts_test_proto_test_data_proto_buffa::dicer::client::featurerollouts::test as buffa_test_data;
use dicer_client_feature_rollouts_test_proto_test_data_proto::dicer::client::featurerollouts::test::DicerClientFeatureRolloutRuleOverrideTestDataP;
use dicer_rust_client_feature_rollouts::{
    DicerClientFeatureRolloutRule, DicerClientFeatureRolloutRuleOverride,
    DicerClientFeatureRolloutScope,
};

static TEST_DATA: LazyLock<DicerClientFeatureRolloutRuleOverrideTestDataP> = LazyLock::new(|| {
    parse_test_data::<buffa_test_data::DicerClientFeatureRolloutRuleOverrideTestDataP, _>(
        "dicer/client/feature-rollouts/test/data/rule_override_test_data.textproto",
    )
});

#[test]
fn test_from_proto_accepts_valid_override_protos() {
    // Test plan: Verify that from_proto accepts every valid override proto from the shared
    // textproto. Do this by iterating over each `valid_rule_override_test_cases` entry, calling
    // from_proto, and asserting the parsed override's scopes match the input proto's
    // `override_scopes` and its rule equals the rule parsed from the input proto's `override_rule`.
    for test_case in &TEST_DATA.valid_rule_override_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in ValidRuleOverrideTestCaseP");
        let proto: &DicerClientFeatureRolloutRuleOverrideP = test_case
            .override_proto
            .as_ref()
            .expect("override_proto must be set in ValidRuleOverrideTestCaseP");
        let expected_rule_proto: &DicerClientFeatureRolloutRuleP = proto
            .override_rule
            .as_ref()
            .expect("override_proto.override_rule must be set");
        let rule_override = DicerClientFeatureRolloutRuleOverride::from_proto(proto)
            .unwrap_or_else(|err: Status| {
                panic!("expected override {description:?} to parse, got error: {err}")
            });
        let actual_region_uris: Vec<&str> = rule_override
            .override_scopes()
            .iter()
            .map(|scope: &DicerClientFeatureRolloutScope| scope.region_uri())
            .collect();
        let expected_region_uris: Vec<Option<&str>> = proto
            .override_scopes
            .iter()
            .map(|scope: &DicerClientFeatureRolloutScopeP| scope.region_uri.as_deref())
            .collect();
        assert_eq!(
            actual_region_uris
                .iter()
                .copied()
                .map(Some)
                .collect::<Vec<_>>(),
            expected_region_uris
        );
        let expected_rule = DicerClientFeatureRolloutRule::from_proto(expected_rule_proto)
            .unwrap_or_else(|err: Status| {
                panic!("expected override_rule of {description:?} to parse, got error: {err}")
            });
        assert_eq!(rule_override.override_rule(), &expected_rule);
    }
}

#[test]
fn test_from_proto_rejects_invalid_override_protos() {
    // Test plan: Verify that from_proto rejects every invalid override proto from the shared
    // textproto. Do this by iterating over each `invalid_rule_override_test_cases` entry and
    // asserting from_proto returns an INVALID_ARGUMENT error whose message contains the expected
    // substring.
    for test_case in &TEST_DATA.invalid_rule_override_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in InvalidRuleOverrideTestCaseP");
        let rule_override_proto: &DicerClientFeatureRolloutRuleOverrideP = test_case
            .override_proto
            .as_ref()
            .expect("override_proto must be set in InvalidRuleOverrideTestCaseP");
        let expected_error_substring: &str = test_case
            .expected_error_substring
            .as_deref()
            .expect("expected_error_substring must be set in InvalidRuleOverrideTestCaseP");
        let err: Status =
            DicerClientFeatureRolloutRuleOverride::from_proto(rule_override_proto).unwrap_err();
        assert_eq!(err.code(), Code::InvalidArgument, "unexpected code for {description:?}");
        assert!(
            err.message().contains(expected_error_substring),
            "expected error containing {expected_error_substring:?} for {description:?}, got: {err}"
        );
    }
}
