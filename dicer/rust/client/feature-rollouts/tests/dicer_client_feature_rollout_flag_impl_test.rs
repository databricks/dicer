use std::collections::HashSet;

use tonic::{Code, Status};
use caching_rust_util::caching_error_code::{
    CachingErrorCode,
    Severity,
    DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE,
    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
    DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
};
use caching_rust_util::caching_errors::get_caching_error_counter_value_for_test;
use caching_rust_util_testing::change_tracker::ChangeTracker;
use caching_rust_util_testing::test_utils::assert_status;
use dicer_rust_client_feature_rollouts::{
    DicerClientFeatureRolloutFlag,
    DicerClientFeatureRolloutFlagImpl,
};
use dicer_rust_client_feature_rollouts_testing::ALERT_PREFIX;
use dicer_rust_external_types::target::{new_app_target, new_kubernetes_target};
use dicer_rust_external_types::Target;
use raf_metrics_testing::verify_encoded_gauge;

/// Tar archive of the test textproto fixtures, which are not embedded in the library.
const TEST_CONFIGS_TAR: &[u8] = include_bytes!(env!("TEST_FEATURE_ROLLOUT_CONFIGS_TAR"));

/// Directory containing test textproto fixtures for this suite.
const TESTDATA_DIR_PATH: &str = "dicer/client/feature-rollouts/test/testdata";

/// Help text of the `dicer_client_feature_rollout_flag_enabled` gauge.
const IS_ENABLED_GAUGE_HELP: &str = "The last resolved enabled state of a Dicer client feature \
     rollout flag for a given target. 1.0 means enabled, 0.0 means disabled. Updated on every \
     isEnabled query";

/// Returns a list of distinct targets used by tests that verify behavior must hold uniformly
/// across all targets (e.g., fraction 1.0 enables every target, fraction 0.0 disables every
/// target). The sample spans every Target variant (in-cluster KubernetesTarget, cross-cluster
/// KubernetesTarget with an explicit cluster URI, and AppTarget) so that the rule logic is
/// exercised against each representation.
fn test_targets() -> Vec<Target> {
    vec![
        // KubernetesTargets without an explicit cluster URI (in-cluster sharding).
        Target::new("service-a").unwrap(),
        Target::new("service-b").unwrap(),
        Target::new("service-c").unwrap(),
        Target::new("service-d").unwrap(),
        // KubernetesTargets with an explicit cluster URI (cross-cluster sharding).
        new_kubernetes_target("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01", "service-e")
            .unwrap(),
        new_kubernetes_target("kubernetes-cluster:test-env/cloud1/public/region2/clustertype2/02", "service-f")
            .unwrap(),
        new_kubernetes_target("kubernetes-cluster:test-env/cloud2/public/eastus/clustertype2/01", "service-g")
            .unwrap(),
        // AppTargets identified by App Identifier (name + instanceId).
        new_app_target("app-service-a", "instance-1").unwrap(),
        new_app_target("app-service-b", "instance-2").unwrap(),
        new_app_target("app-service-c", "instance-3").unwrap(),
    ]
}

/// Returns a sample of distinct Target variants that all share the given `target_name`. Used by
/// tests that verify behavior keyed on `Target::name` (e.g., `force_enable_target_names`,
/// `force_disable_target_names`) applies across every Target variant carrying that name.
fn targets_named(target_name: &str) -> Vec<Target> {
    vec![
        Target::new(target_name).unwrap(),
        new_kubernetes_target("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01", target_name)
            .unwrap(),
        new_kubernetes_target("kubernetes-cluster:test-env/cloud2/public/eastus/clustertype2/01", target_name)
            .unwrap(),
        new_app_target(target_name, "instance-1").unwrap(),
        new_app_target(target_name, "instance-2").unwrap(),
    ]
}

/// Tracks the count of a single caching_errors metric series.
fn alert_tracker(
    error_code: CachingErrorCode,
    prefix: String,
) -> ChangeTracker<u64, impl Fn() -> u64> {
    ChangeTracker::new(move || {
        get_caching_error_counter_value_for_test(Severity::Degraded, error_code, &prefix)
    })
}

/// Asserts that the `dicer_client_feature_rollout_flag_enabled` gauge for the given `flag_name`
/// and KubernetesTarget `target_name` has the value `expected`.
fn verify_is_enabled_gauge(flag_name: &str, target_name: &str, expected: i64) {
    verify_encoded_gauge(
        "dicer_client_feature_rollout_flag_enabled",
        IS_ENABLED_GAUGE_HELP,
        &[
            ("targetCluster", ""),
            ("targetName", target_name),
            ("targetInstanceId", ""),
            ("flagName", flag_name),
        ],
        expected,
    );
}

/// Creates a flag from the testdata fixtures for `region_uri`.
fn create_test_flag(region_uri: &str) -> DicerClientFeatureRolloutFlagImpl {
    DicerClientFeatureRolloutFlagImpl::create_for_path_and_region_for_test(
        TEST_CONFIGS_TAR,
        TESTDATA_DIR_PATH,
        region_uri,
    )
    .expect("testdata fixtures must load")
}

#[test]
fn test_is_enabled_returns_true_for_all_targets_when_fraction_is_one() {
    // Test plan: Verify that a feature configured with target_instance_enable_fraction == 1.0 is
    // enabled for all targets in any region. Do this by creating a flag from the
    // all-enabled-feature testdata fixture and asserting is_enabled returns true for each target
    // in `test_targets()`.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    for target in test_targets() {
        assert!(
            flag.is_enabled("all-enabled-feature", &target),
            "expected enabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_returns_false_for_all_targets_when_fraction_is_zero() {
    // Test plan: Verify that a feature configured with target_instance_enable_fraction == 0.0 is
    // disabled for all targets in any region. Do this by creating a flag from the
    // all-disabled-feature testdata fixture and asserting is_enabled returns false for each target
    // in `test_targets()`.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    for target in test_targets() {
        assert!(
            !flag.is_enabled("all-disabled-feature", &target),
            "expected disabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_returns_true_for_force_enabled_target_names_even_when_fraction_is_zero() {
    // Test plan: Verify that force_enable_target_names takes precedence over
    // target_instance_enable_fraction == 0.0, and that the match is keyed on Target::name
    // regardless of the underlying Target variant. Do this by using the force-enable-feature
    // testdata fixture (where "my-service" is force-enabled and the default fraction is 0.0) and
    // asserting is_enabled returns true for every Target variant sharing the name "my-service".
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    for target in targets_named("my-service") {
        assert!(
            flag.is_enabled("force-enable-feature", &target),
            "expected force-enabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_returns_false_for_force_disabled_target_names_even_when_fraction_is_one() {
    // Test plan: Verify that force_disable_target_names takes precedence over
    // target_instance_enable_fraction == 1.0, and that the match is keyed on Target::name
    // regardless of the underlying Target variant. Do this by using the force-disable-feature
    // testdata fixture (where "my-service" is force-disabled and the default fraction is 1.0) and
    // asserting is_enabled returns false for every Target variant sharing the name "my-service".
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    for target in targets_named("my-service") {
        assert!(
            !flag.is_enabled("force-disable-feature", &target),
            "expected force-disabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_applies_region_override_rule_when_region_matches() {
    // Test plan: Verify that when the current region matches an override_scopes entry, the
    // override rule is used instead of the default rule. Do this by using the
    // region-override-feature fixture (default fraction 0.0, override for
    // region:dev/cloud1/public/region2 with fraction 1.0) and asserting is_enabled returns true for
    // each target in `test_targets()` when running in the override region.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region2");
    for target in test_targets() {
        assert!(
            flag.is_enabled("region-override-feature", &target),
            "expected enabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_uses_default_rule_when_region_does_not_match_any_override() {
    // Test plan: Verify that when the current region does not match any override_scopes entry,
    // the default rule is applied. Do this by using the region-override-feature fixture (default
    // fraction 0.0, override only for region:dev/cloud1/public/region2) and asserting is_enabled
    // returns false for each target in `test_targets()` when running in a non-override region.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    for target in test_targets() {
        assert!(
            !flag.is_enabled("region-override-feature", &target),
            "expected disabled for target={target}"
        );
    }
}

#[test]
fn test_is_enabled_returns_false_and_fires_alert_when_flag_name_is_not_found() {
    // Test plan: Verify that is_enabled returns false when the given flag name does not correspond
    // to any textproto file in the config directory, and that a DICER_CLIENT_FEATURE_ROLLOUT_FLAG_
    // NOT_FOUND alert is fired with a prefix that identifies the missing flag name and the target.
    // Do this by tracking the alert counter for the expected per-call prefix, calling is_enabled
    // with a flag name that does not exist in the testdata directory, and asserting the result is
    // false and the counter incremented by 1.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    let flag_name = "nonexistent-feature";
    let target = Target::new("any-service").unwrap();
    let alert_count: ChangeTracker<u64, _> = alert_tracker(
        DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
        format!("{ALERT_PREFIX},flagName={flag_name},targetName={}", target.name()),
    );
    assert!(!flag.is_enabled(flag_name, &target));
    assert_eq!(alert_count.total_change(), 1);
}

#[test]
fn test_is_enabled_is_deterministic_for_the_same_target_and_flag_name() {
    // Test plan: Verify that repeated calls to is_enabled with the same flag name and target always
    // return the same result. Do this by calling is_enabled three times on a half-enabled feature
    // (fraction 0.5) with the same target, and asserting all results are identical.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    let target = Target::new("any-service").unwrap();
    let first_result: bool = flag.is_enabled("half-enabled-feature", &target);
    let second_result: bool = flag.is_enabled("half-enabled-feature", &target);
    let third_result: bool = flag.is_enabled("half-enabled-feature", &target);
    assert_eq!(first_result, second_result);
    assert_eq!(second_result, third_result);
}

#[test]
fn test_is_enabled_samples_on_fully_qualified_target() {
    // Test plan: Verify that the deterministic sampler keys on the fully qualified target string
    // and not just `Target::name`. Do this by building 20 KubernetesTargets that share the name
    // "shared-service" but each carries a distinct cluster URI, calling is_enabled on the
    // half-enabled-feature fixture (fraction == 0.5), and asserting both enabled and disabled
    // outcomes are present in the results.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    let shared_name = "shared-service";
    let targets: Vec<Target> = (1..=20)
        .map(|i: i32| {
            new_kubernetes_target(
                format!("kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/{i}"),
                shared_name,
            )
            .unwrap()
        })
        .collect();
    let results: HashSet<bool> = targets
        .iter()
        .map(|target: &Target| flag.is_enabled("half-enabled-feature", target))
        .collect();
    assert_eq!(
        results,
        HashSet::from([true, false]),
        "expected both enabled and disabled outcomes across cluster URIs, got: {results:?}"
    );
}

#[test]
fn test_is_enabled_enabled_count_is_within_3_sigma_of_expected_for_fraction_half() {
    // Test plan: Verify that the deterministic sampler distributes targets according to the
    // configured fraction. Do this by calling is_enabled on the half-enabled-feature fixture
    // (fraction 0.5) for SAMPLE_SIZE distinct target names and asserting the enabled count is
    // within 3 standard deviations of the binomial expectation SAMPLE_SIZE * 0.5. The sampler is
    // deterministic, so this test is also deterministic given the fixed input set.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    const SAMPLE_SIZE: usize = 1000;
    const FRACTION: f64 = 0.5;
    let targets: Vec<Target> = (1..=SAMPLE_SIZE)
        .map(|i: usize| Target::new(format!("sigma-svc-{i}")).unwrap())
        .collect();
    let enabled_count: usize = targets
        .iter()
        .filter(|target: &&Target| flag.is_enabled("half-enabled-feature", target))
        .count();
    let expected_count: f64 = SAMPLE_SIZE as f64 * FRACTION;
    let std_dev: f64 = (SAMPLE_SIZE as f64 * FRACTION * (1.0 - FRACTION)).sqrt();
    let tolerance: f64 = 3.0 * std_dev;
    assert!(
        (enabled_count as f64 - expected_count).abs() <= tolerance,
        "enabled_count={enabled_count} outside 3-sigma window: expected={expected_count} +/- \
         {tolerance}"
    );
}

#[test]
fn test_is_enabled_exports_a_per_target_and_flag_enabled_gauge() {
    // Test plan: Verify that each call to is_enabled updates the `is_enabled` gauge. Do this by
    // querying the gauge for both a fraction-1.0 flag (expected gauge value being 1) and a
    // fraction-0.0 flag (expected being 0) against two distinct target names, and asserting each
    // labeled gauge has the expected value.
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    let enabled_target = Target::new("gauge-enabled-svc").unwrap();
    let disabled_target = Target::new("gauge-disabled-svc").unwrap();
    assert!(flag.is_enabled("all-enabled-feature", &enabled_target));
    assert!(!flag.is_enabled("all-disabled-feature", &disabled_target));
    verify_is_enabled_gauge("all-enabled-feature", enabled_target.name(), 1);
    verify_is_enabled_gauge("all-disabled-feature", disabled_target.name(), 0);
}

#[test]
fn test_is_enabled_gauge_records_zero_when_the_flag_name_is_not_found() {
    // Test plan: Verify that the not-found code path also records 0 on the gauge. Do this by
    // calling is_enabled with a flag name that does not exist in the testdata directory and
    // asserting the gauge for that label tuple is 0. (Note that in this case, a separate
    // CachingError metric will be updated.)
    let flag: DicerClientFeatureRolloutFlagImpl =
        create_test_flag("region:dev/cloud1/public/region1");
    let target = Target::new("gauge-missing-svc").unwrap();
    let missing_flag_name = "gauge-test-missing-feature";
    assert!(!flag.is_enabled(missing_flag_name, &target));
    verify_is_enabled_gauge(missing_flag_name, target.name(), 0);
}

#[test]
fn test_create_for_path_and_region_fails_when_config_dir_path_does_not_exist() {
    // Test plan: Verify that loading fails with INVALID_ARGUMENT when the config directory does not
    // exist, rather than producing an instance with no features. Do this by loading a sibling of
    // the testdata directory that does not exist and asserting the error names that path.
    let non_existent_dir_path: String = format!("{TESTDATA_DIR_PATH}/non-existent");
    let result: Result<DicerClientFeatureRolloutFlagImpl, Status> =
        DicerClientFeatureRolloutFlagImpl::create_for_path_and_region_for_test(
            TEST_CONFIGS_TAR,
            &non_existent_dir_path,
            "region:dev/cloud1/public/region1",
        );
    assert_status(result, Code::InvalidArgument, &non_existent_dir_path);
}

#[test]
fn test_create_for_path_and_region_fails_when_a_textproto_file_is_malformed() {
    // Test plan: Verify that loading fails with INVALID_ARGUMENT when a .textproto file in the
    // config directory cannot be parsed, rather than silently skipping that feature. Do this by
    // loading the `testdata/malformed/` fixture directory, whose only file is unparseable, and
    // asserting the error names that file.
    let malformed_dir_path: String = format!("{TESTDATA_DIR_PATH}/malformed");
    let result: Result<DicerClientFeatureRolloutFlagImpl, Status> =
        DicerClientFeatureRolloutFlagImpl::create_for_path_and_region_for_test(
            TEST_CONFIGS_TAR,
            &malformed_dir_path,
            "region:dev/cloud1/public/region1",
        );
    assert_status(result, Code::InvalidArgument, "broken-feature.textproto");
}

#[test]
fn test_create_for_path_and_region_fails_when_a_textproto_file_has_an_invalid_config() {
    // Test plan: Verify that loading fails with INVALID_ARGUMENT when a .textproto file parses but
    // fails config validation. Do this by loading the `testdata/invalid/` fixture directory, whose
    // only file has a fraction outside [0.0, 1.0], and asserting the error is reported as an
    // invalid config (not a parse failure) naming that file.
    let invalid_dir_path: String = format!("{TESTDATA_DIR_PATH}/invalid");
    let result: Result<DicerClientFeatureRolloutFlagImpl, Status> =
        DicerClientFeatureRolloutFlagImpl::create_for_path_and_region_for_test(
            TEST_CONFIGS_TAR,
            &invalid_dir_path,
            "region:dev/cloud1/public/region1",
        );
    let status: Status =
        assert_status(result, Code::InvalidArgument, "Invalid feature rollout config in");
    assert!(
        status
            .message()
            .contains("out-of-range-fraction-feature.textproto"),
        "expected the error to name the invalid file, got: {status}"
    );
}

#[test]
fn test_create_fires_alert_when_one_location_is_completely_unavailable() {
    // Test plan: Verify that both DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE and
    // DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE alerts are fired by create() when the WhereAmI
    // environment variable is totally unavailable, and that the returned flag always returns
    // false. This test binary never sets `LOCATION`, so WhereAmI is unavailable.
    let env_alert_count: ChangeTracker<u64, _> =
        alert_tracker(DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE, ALERT_PREFIX.to_string());
    let region_alert_count: ChangeTracker<u64, _> = alert_tracker(
        DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
        ALERT_PREFIX.to_string(),
    );
    let flag: Box<dyn DicerClientFeatureRolloutFlag> =
        DicerClientFeatureRolloutFlagImpl::create().expect("create must not fail");
    assert_eq!(env_alert_count.total_change(), 1);
    assert_eq!(region_alert_count.total_change(), 1);
    for target in test_targets() {
        assert!(!flag.is_enabled("any-feature", &target));
    }
}
