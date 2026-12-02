//! Tests that `SliceLookupConfigBuilder::build` captures and validates the current pod's Kubernetes
//! cluster and region URIs from WhereAmI, mirroring the Scala `SliceLookupConfigSuite`.
//!
//! This lives in its own test file (and therefore its own test binary) because `WhereAmI` caches
//! the first value of `LOCATION` that it reads and serves that value process-wide thereafter. Every
//! config built in this binary therefore captures the same cluster URI, so a test needing a
//! different one needs its own binary.

use std::collections::HashMap;
use std::env;

use caching_rust_util::kubernetes_cluster_uri::KubernetesClusterUri;
use caching_rust_util::region_uri::RegionUri;
use caching_rust_util_testing::one_location::{
    EXAMPLE_CONTROL_PLANE_CLUSTER_URI,
    EXAMPLE_CONTROL_PLANE_LOCATION,
    EXAMPLE_CONTROL_PLANE_REGION_URI,
};
use caching_rust_util_testing::test_utils::calculate_hash;
use dicer_rust_client::{SliceLookupConfig, SliceLookupConfigBuilder};
use dicer_rust_common::ClientType;
use dicer_rust_external_types::target::new_kubernetes_target;

const TEST_TARGET_CLUSTER_URI: &str = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01";

/// Builds a config for `target_name`, capturing the cluster URI from WhereAmI.
fn create_test_config(target_name: &str) -> SliceLookupConfig {
    SliceLookupConfigBuilder::new(
        ClientType::Clerk,
        new_kubernetes_target(TEST_TARGET_CLUSTER_URI, target_name).unwrap(),
    )
    .build()
}

#[test]
fn build_captures_the_current_cluster_and_region_uris_from_one_location() {
    // Test plan: Verify that `SliceLookupConfigBuilder::build` populates `client_cluster_uri_opt`
    // and `client_region_uri_opt` from WhereAmI, validated into their IDM wrapper types, and
    // that two configs built in the same cluster agree on them, so the captured URIs do not
    // spuriously split cache entries. Verify this by setting `LOCATION` to a control-plane location
    // naming a known cluster and region, building two configs, and comparing them.
    //
    // A config capturing a *different* cluster URI cannot be built here: `WhereAmI` caches the
    // first value of `LOCATION` that it reads and serves that value for the rest of the process, so
    // rewriting the env var after this test's first `build()` has no effect. This is an unavoidable
    // testing gap as a consequence of the available test API for WhereAmI.

    // Setup: Point `LOCATION` at a control-plane location naming a known cluster. This must happen
    // before the binary's first `build()`, which is when `WhereAmI` reads and caches the value.
    //
    // SAFETY: `set_var` is unsafe only because of concurrent access, and in this repo Rust tests
    // are configured to run serially, so no other thread reads this env var while we write it.
    unsafe {
        env::set_var("LOCATION", EXAMPLE_CONTROL_PLANE_LOCATION);
    }

    // Setup: Build two configs, which each capture the cluster URI from that location.
    let config: SliceLookupConfig = create_test_config("capture-test");
    let same_cluster_config: SliceLookupConfig = create_test_config("capture-test");
    let other_target_config: SliceLookupConfig = create_test_config("capture-test-other");

    // Verify: The captured URI is the cluster named by `LOCATION`.
    assert_eq!(
        config.client_cluster_uri_opt(),
        KubernetesClusterUri::from_uri(EXAMPLE_CONTROL_PLANE_CLUSTER_URI.to_string())
            .ok()
            .as_ref(),
        "build should capture the cluster URI from the LOCATION env var"
    );
    assert_eq!(
        config.client_region_uri_opt(),
        RegionUri::from_uri(EXAMPLE_CONTROL_PLANE_REGION_URI.to_string())
            .ok()
            .as_ref(),
        "build should capture the region URI from the LOCATION env var"
    );

    // Verify: Capturing the same URIs leaves the configs equal and hash equal, so clients in one
    // cluster share a cache entry.
    assert_eq!(config, same_cluster_config);
    assert_eq!(calculate_hash(&config), calculate_hash(&same_cluster_config));

    // Verify: The shared URIs do not collapse configs that differ elsewhere.
    assert_ne!(config, other_target_config);

    let mut configs_by_label_map: HashMap<SliceLookupConfig, &str> = HashMap::new();
    configs_by_label_map.insert(config.clone(), "first");
    configs_by_label_map.insert(same_cluster_config.clone(), "second");
    configs_by_label_map.insert(other_target_config.clone(), "other-target");

    assert_eq!(configs_by_label_map.len(), 2);
    assert_eq!(configs_by_label_map.get(&config), Some(&"second"));
    assert_eq!(configs_by_label_map.get(&other_target_config), Some(&"other-target"));
}
