use std::sync::LazyLock;

use tonic::{Code, Status};
use caching_rust_util_testing::parse_test_data;
use dicer_client_feature_rollouts_test_proto_test_data_proto_buffa::dicer::client::featurerollouts::test as buffa_test_data;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::{
    DicerClientFeatureRolloutConfigP, DicerClientFeatureRolloutRuleP, DicerClientFeatureRolloutScopeP,
};
use dicer_client_feature_rollouts_test_proto_test_data_proto::dicer::client::featurerollouts::test::DicerClientFeatureRolloutConfigTestDataP;
use dicer_rust_client_feature_rollouts::{
    DicerClientFeatureRolloutConfig, DicerClientFeatureRolloutRule, DicerClientFeatureRolloutScope,
};

static TEST_DATA: LazyLock<DicerClientFeatureRolloutConfigTestDataP> = LazyLock::new(|| {
    parse_test_data::<buffa_test_data::DicerClientFeatureRolloutConfigTestDataP, _>(
        "dicer/client/feature-rollouts/test/data/config_test_data.textproto",
    )
});

#[test]
fn test_from_proto_accepts_valid_config_protos() {
    // Test plan: Verify that from_proto accepts every valid config proto from the shared
    // textproto. Do this by iterating over each `valid_config_test_cases` entry, calling
    // from_proto, and asserting the parsed config's override scopes match the input proto's, and
    // its default rule and override rules equal the rules parsed from the input proto.
    for test_case in &TEST_DATA.valid_config_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in ValidConfigTestCaseP");
        let proto: &DicerClientFeatureRolloutConfigP = test_case
            .config_proto
            .as_ref()
            .expect("config_proto must be set in ValidConfigTestCaseP");
        let config =
            DicerClientFeatureRolloutConfig::from_proto(proto).unwrap_or_else(|err: Status| {
                panic!("expected config {description:?} to parse, got error: {err}")
            });
        let expected_default_rule_opt: Option<DicerClientFeatureRolloutRule> = proto
            .default_rule
            .as_ref()
            .map(|rule_proto: &DicerClientFeatureRolloutRuleP| {
                DicerClientFeatureRolloutRule::from_proto(rule_proto)
                    .expect("default_rule must parse since the config containing it parsed")
            });
        assert_eq!(
            config.default_rule_opt(),
            expected_default_rule_opt.as_ref(),
            "default_rule_opt mismatch for {description:?}"
        );
        assert_eq!(
            config.override_rules().len(),
            proto.override_rules.len(),
            "override_rules length mismatch for {description:?}"
        );
        for (rule_override, override_proto) in
            config.override_rules().iter().zip(&proto.override_rules)
        {
            let actual_region_uris: Vec<&str> = rule_override
                .override_scopes()
                .iter()
                .map(DicerClientFeatureRolloutScope::region_uri)
                .collect();
            let expected_region_uris: Vec<&str> = override_proto
                .override_scopes
                .iter()
                .map(DicerClientFeatureRolloutScopeP::region_uri)
                .collect();
            assert_eq!(
                actual_region_uris, expected_region_uris,
                "override region URIs mismatch for {description:?}"
            );
            let expected_rule_proto: &DicerClientFeatureRolloutRuleP = override_proto
                .override_rule
                .as_ref()
                .expect("override_proto.override_rule must be set");
            let expected_rule = DicerClientFeatureRolloutRule::from_proto(expected_rule_proto)
                .expect("override_rule must parse since the config containing it parsed");
            assert_eq!(
                rule_override.override_rule(),
                &expected_rule,
                "override rule mismatch for {description:?}"
            );
        }
    }
}

#[test]
fn test_from_proto_rejects_invalid_config_protos() {
    // Test plan: Verify that from_proto rejects every invalid config proto from the shared
    // textproto. Do this by iterating over each `invalid_config_test_cases` entry and asserting
    // from_proto returns an INVALID_ARGUMENT error whose message contains the expected substring.
    for test_case in &TEST_DATA.invalid_config_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in InvalidConfigTestCaseP");
        let proto: &DicerClientFeatureRolloutConfigP = test_case
            .config_proto
            .as_ref()
            .expect("config_proto must be set in InvalidConfigTestCaseP");
        let expected_error_substring: &str = test_case
            .expected_error_substring
            .as_deref()
            .expect("expected_error_substring must be set in InvalidConfigTestCaseP");
        let err: Status = DicerClientFeatureRolloutConfig::from_proto(proto).unwrap_err();
        assert_eq!(err.code(), Code::InvalidArgument, "unexpected code for {description:?}");
        assert!(
            err.message().contains(expected_error_substring),
            "expected error containing {expected_error_substring:?} for {description:?}, got: {err}"
        );
    }
}
