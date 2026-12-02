use std::collections::HashSet;
use std::sync::LazyLock;

use tonic::{Code, Status};
use caching_rust_util_testing::parse_test_data;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutRuleP;
use dicer_client_feature_rollouts_test_proto_test_data_proto_buffa::dicer::client::featurerollouts::test as buffa_test_data;
use dicer_client_feature_rollouts_test_proto_test_data_proto::dicer::client::featurerollouts::test::DicerClientFeatureRolloutRuleTestDataP;
use dicer_rust_client_feature_rollouts::DicerClientFeatureRolloutRule;
use dicer_rust_common::TargetName;

static TEST_DATA: LazyLock<DicerClientFeatureRolloutRuleTestDataP> = LazyLock::new(|| {
    parse_test_data::<buffa_test_data::DicerClientFeatureRolloutRuleTestDataP, _>(
        "dicer/client/feature-rollouts/test/data/rule_test_data.textproto",
    )
});

#[test]
fn test_from_proto_accepts_valid_rule_protos() {
    // Test plan: Verify that from_proto accepts every valid rule proto from the shared textproto.
    // Do this by iterating over each `valid_rule_test_cases` entry, calling from_proto, and
    // asserting the parsed rule's accessors return the same values that were in the input proto.
    for test_case in &TEST_DATA.valid_rule_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in ValidRuleTestCaseP");
        let proto: &DicerClientFeatureRolloutRuleP = test_case
            .rule_proto
            .as_ref()
            .expect("rule_proto must be set in ValidRuleTestCaseP");
        let expected_force_enable: HashSet<TargetName> = proto
            .force_enable_target_names
            .iter()
            .map(|name: &String| TargetName::new(name.as_str()).unwrap())
            .collect();
        let expected_force_disable: HashSet<TargetName> = proto
            .force_disable_target_names
            .iter()
            .map(|name: &String| TargetName::new(name.as_str()).unwrap())
            .collect();
        let expected_fraction: f64 = proto
            .target_instance_enable_fraction
            .expect("rule_proto.target_instance_enable_fraction must be set");
        let rule =
            DicerClientFeatureRolloutRule::from_proto(proto).unwrap_or_else(|err: Status| {
                panic!("expected rule {description:?} to parse, got error: {err}")
            });
        assert_eq!(rule.force_enable_target_names(), &expected_force_enable);
        assert_eq!(rule.force_disable_target_names(), &expected_force_disable);
        assert_eq!(rule.target_instance_enable_fraction(), expected_fraction);
    }
}

#[test]
fn test_from_proto_rejects_invalid_rule_protos() {
    // Test plan: Verify that from_proto rejects every invalid rule proto from the shared
    // textproto. Do this by iterating over each `invalid_rule_test_cases` entry and asserting
    // from_proto returns an INVALID_ARGUMENT error whose message contains the expected substring.
    for test_case in &TEST_DATA.invalid_rule_test_cases {
        let description: &str = test_case
            .description
            .as_deref()
            .expect("description must be set in InvalidRuleTestCaseP");
        let proto: &DicerClientFeatureRolloutRuleP = test_case
            .rule_proto
            .as_ref()
            .expect("rule_proto must be set in InvalidRuleTestCaseP");
        let expected_substring: &str = test_case
            .expected_error_substring
            .as_deref()
            .expect("expected_error_substring must be set in InvalidRuleTestCaseP");
        let err: Status = DicerClientFeatureRolloutRule::from_proto(proto).unwrap_err();
        assert_eq!(err.code(), Code::InvalidArgument, "unexpected code for {description:?}");
        assert!(
            err.message().contains(expected_substring),
            "expected error containing {expected_substring:?} for {description:?}, got: {err}"
        );
    }
}
