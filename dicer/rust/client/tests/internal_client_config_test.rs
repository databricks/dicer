use std::time::Duration;

use tonic::Status;
use dicer_rust_client::{
    InternalClientConfig,
    SliceLookupConfig,
    SliceLookupConfigBuilder,
    WatchAddress,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};
use dicer_rust_common::ClientType;
use dicer_rust_external_types::target::new_kubernetes_target;
const TEST_CLUSTER_URI: &str = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01";

#[test]
fn test_watch_rpc_timeout_must_be_at_least_500ms() {
    // Test plan: Verify that creating an InternalClientConfig with a watch RPC timeout less than
    // 500ms returns an error.
    let invalid_timeouts =
        vec![Duration::from_secs(0), Duration::from_millis(100), Duration::from_millis(499)];

    let valid_timeouts = vec![
        Duration::from_millis(500),
        Duration::from_secs(1),
        Duration::from_secs(10),
        Duration::from_mins(1),
    ];

    // Verify that each invalid timeout returns an error.
    for watch_rpc_timeout in invalid_timeouts {
        let result: Result<SliceLookupConfigBuilder, Status> = SliceLookupConfigBuilder::new(
            ClientType::Clerk,
            new_kubernetes_target(TEST_CLUSTER_URI, "test-service").unwrap(),
        )
        .with_watch_rpc_timeout(watch_rpc_timeout);
        assert!(result.is_err(), "Expected error for timeout {:?}, but got Ok", watch_rpc_timeout);
    }

    // Verify that creating an InternalClientConfig with a valid timeout succeeds.
    for watch_rpc_timeout in valid_timeouts {
        let result: Result<SliceLookupConfigBuilder, Status> = SliceLookupConfigBuilder::new(
            ClientType::Clerk,
            new_kubernetes_target(TEST_CLUSTER_URI, "test-service").unwrap(),
        )
        .with_watch_rpc_timeout(watch_rpc_timeout);
        assert!(result.is_ok(), "Expected Ok for timeout {:?}, but got Err", watch_rpc_timeout);
    }
}

#[test]
fn test_watch_stub_manager_config_is_derived_from_new_parameters() {
    // Test plan: Verify that `InternalClientConfig::new` derives `watch_stub_manager_config` from
    // its own parameters, so the derived `client_name` can never describe a different client than
    // the lookup half does. Rust has no `copy`, so unlike the Scala suite there is only the
    // directly built case to cover.

    // Setup: Build a Slicelet config, so the derived name cannot match the Clerk default by luck.
    let slice_lookup_config: SliceLookupConfig = SliceLookupConfigBuilder::new(
        ClientType::Slicelet,
        new_kubernetes_target(TEST_CLUSTER_URI, "derive-test").unwrap(),
    )
    .build();
    let watch_address = WatchAddress::from_host_port("localhost", 8080, true);
    let config = InternalClientConfig::new(
        slice_lookup_config,
        "test-subscriber".to_string(),
        watch_address.clone(),
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    );

    // Verify: The directly built config derives from its own parameters.
    assert_eq!(config.watch_stub_manager_config().client_name(), "dicer-slicelet-derive-test");
    assert_eq!(config.watch_stub_manager_config().watch_address(), &watch_address);
}
