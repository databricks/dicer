//! Test utilities for the end-to-end tests of `DicerClientFeatureRolloutFlagImpl::create` in
//! `tests/dicer_client_feature_rollout_flag_*_test.rs`.

use caching_rust_util::caching_error_code::{
    CachingErrorCode,
    Severity,
    DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE,
    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
    DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
};
use caching_rust_util::caching_errors::get_caching_error_counter_value_for_test;
use common_conf_rust_whereami::{
    EnvironmentKind,
    KubernetesLocation,
    WhereAmI,
    WhereAmIExt,
};

/// Prefix label used by `DicerClientFeatureRolloutFlagImpl` on the `caching_errors` metric.
pub const ALERT_PREFIX: &str = "dicer-client-feature-rollout";

/// Asserts that WhereAmI in this process reports `expected_environment` and
/// `expected_region_uri`.
pub fn assert_location(expected_environment: EnvironmentKind, expected_region_uri: &str) {
    let environment: EnvironmentKind =
        WhereAmI::get_deployment_environment().expect("LOCATION must have a valid environment");
    assert_eq!(environment, expected_environment);
    let whereami: &WhereAmI = WhereAmI::get_ref().expect("LOCATION must be loadable");
    let region_uri_opt: Option<&str> = whereami
        .kubernetes_location
        .as_ref()
        .and_then(|location: &KubernetesLocation| location.region_uri.as_deref());
    assert_eq!(region_uri_opt, Some(expected_region_uri));
}

/// Asserts that the alert counter for every error code recorded by
/// `DicerClientFeatureRolloutFlagImpl` at construction time is 0 in this process. Tests call this
/// after exercising the production instance to verify that no construction-time alerts were fired.
///
/// The flag-not-found alert is not one of them: it names the queried flag and target in its prefix
/// label, so it is counted under a different label than the construction-time alerts and has to be
/// asserted per (flag, target) by [`assert_no_flag_not_found_alert`] instead.
pub fn assert_no_deps_unavailable_alert() {
    let tracked_error_codes: [CachingErrorCode; 2] = [
        DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
        DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE,
    ];
    for error_code in tracked_error_codes {
        let count: u64 =
            get_caching_error_counter_value_for_test(Severity::Degraded, error_code, ALERT_PREFIX);
        assert_eq!(count, 0, "expected no {} alerts, got count={count}", error_code.error_code());
    }
}

/// Asserts that no flag-not-found alert was fired in this process for `flag_name` and
/// `target_name`, i.e. that `flag_name` is configured in this environment's directory rather than
/// resolving to false because it is absent from it. A test that only checks that a flag resolves
/// to false cannot tell those two cases apart on its own.
pub fn assert_no_flag_not_found_alert(flag_name: &str, target_name: &str) {
    let count: u64 = get_caching_error_counter_value_for_test(
        Severity::Degraded,
        DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
        // Matches the prefix DicerClientFeatureRolloutFlagImpl::is_enabled records for a missing
        // flag.
        &format!("{ALERT_PREFIX},flagName={flag_name},targetName={target_name}"),
    );
    assert_eq!(count, 0, "expected {flag_name} to be configured for this environment, got {count}");
}
