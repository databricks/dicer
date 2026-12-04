//! Tests for `SliceletImpl`: the Slicelet debug name, and how `SliceletImpl::builder` sets up the
//! Slicelet's two TLS identities: the one it uses to dial the Assigner (client side) and the one
//! it uses to serve its watch server (server side).

use std::sync::LazyLock;

use serial_test::serial;
use caching_rust_util_testing::one_location::EXAMPLE_CONTROL_PLANE_LOCATION;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_rust_client::SliceletImpl;
use dicer_rust_external_types::target::Target;
use dicer_rust_testing::test_data::SLICELET_TEST_DATA;
use raf_tls::TlsOptions;
use raf_tls_test_tls_options::TestTlsOptions;

static TEST_WHEREAMI: LazyLock<WhereAmI> = LazyLock::new(|| WhereAmI {
    kubernetes_location: Some(
        WhereAmI::from_json(EXAMPLE_CONTROL_PLANE_LOCATION).expect("test location parses"),
    ),
});

fn target() -> Target {
    Target::new("tls-split-test-target").unwrap()
}

#[test]
fn builder_uses_the_single_argument_for_both_assigner_and_watch_server() {
    // Test plan: Verify that the single `Slicelet::builder` TLS argument is used for both the
    // outbound Assigner connection and the inbound watch server.
    let tls: TlsOptions = TestTlsOptions::client_tls_options();
    let builder = SliceletImpl::builder(target(), Some(tls.clone()));
    assert_eq!(builder.assigner_tls_options_for_test(), Some(&tls));
    assert_eq!(builder.watch_server_tls_options_for_test(), Some(&tls));
}

#[test]
fn builder_leaves_both_tls_options_unset_when_no_argument() {
    // Test plan: Verify that building a Slicelet with no TLS options uses no TLS options for both
    // the outbound Assigner connection and the inbound watch server.
    let builder = SliceletImpl::builder(target(), None);
    assert_eq!(builder.assigner_tls_options_for_test(), None);
    assert_eq!(builder.watch_server_tls_options_for_test(), None);
}

#[test]
fn set_server_tls_options_overrides_only_the_watch_server() {
    // Test plan: Verify that overriding the watch-server TLS options to a different value from the
    // client TLS options works in tests.

    let base: TlsOptions = TestTlsOptions::client_tls_options();
    let server_override: TlsOptions = TestTlsOptions::server_tls_options();
    // Precondition: the two options are distinguishable, else the assertions
    // below would pass vacuously.
    assert_ne!(base, server_override);

    let builder = SliceletImpl::builder(target(), Some(base.clone()))
        .set_server_tls_options(server_override.clone());

    // The override replaces the watch-server identity only; the Assigner
    // connection keeps the one from `Slicelet::builder`. This is what lets a
    // test serve the watch over TLS while still dialing a plaintext Assigner.
    assert_eq!(builder.watch_server_tls_options_for_test(), Some(&server_override));
    assert_eq!(builder.assigner_tls_options_for_test(), Some(&base));
}

#[test]
fn build_succeeds_with_split_client_and_server_tls() {
    // Test plan: Verify that building a Slicelet with split client/server TLS succeeds by
    // configuring the required Kubernetes identity through builder overrides.

    let slicelet = SliceletImpl::builder(target(), Some(TestTlsOptions::client_tls_options()))
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_assigner("localhost".to_string(), 12345)
        .with_test_watch_config(false, 0)
        .set_server_tls_options(TestTlsOptions::server_tls_options())
        .with_test_whereami(&TEST_WHEREAMI)
        .build();
    assert!(slicelet.is_ok(), "build with split client/server TLS should succeed: {slicelet:?}");
}

#[test]
#[serial]
fn test_get_debug_name() {
    // Test plan: Check that the Slicelet debug name is extracted as expected.
    let target = Target::new("test-target").unwrap();

    // Debug names are `S{num}-{target}-{hostname}`. `num` comes from a process-wide counter,
    // other tests may have already advanced it. Call `get_debug_name` with a dummy hostname
    // and extract starting counter value.
    let debug_name: String = SliceletImpl::get_debug_name(&target, "bar");
    let mut num: i32 = debug_name
        .strip_prefix('S')
        .unwrap()
        .split('-')
        .next()
        .unwrap()
        .parse()
        .unwrap();

    for test_case in &SLICELET_TEST_DATA.slicelet_debug_name_test_cases {
        num += 1;
        assert_eq!(
            SliceletImpl::get_debug_name(&target, test_case.hostname.as_ref().unwrap()),
            format!("S{}{}", num, test_case.expected_debug_name_suffix.as_ref().unwrap())
        );
    }
}
