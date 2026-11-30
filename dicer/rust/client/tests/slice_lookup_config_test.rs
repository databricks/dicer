use std::collections::HashMap;
use std::time::Duration;

use caching_rust_util_testing::test_utils::calculate_hash;
use dicer_rust_client::{SliceLookupConfig, SliceLookupConfigBuilder};
use dicer_rust_common::ClientType;
use dicer_rust_external_types::target::new_kubernetes_target;
use uuid::Uuid;

const TEST_CLUSTER_URI: &str = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01";

/// Builds a [`SliceLookupConfig`] varying only `target`.
fn create_test_config(target_name: &str) -> SliceLookupConfig {
    SliceLookupConfigBuilder::new(
        ClientType::Clerk,
        new_kubernetes_target(TEST_CLUSTER_URI, target_name).unwrap(),
    )
    .build()
}

/// Builds a config with every field set to an explicit non-default value.
fn create_fully_specified_config() -> SliceLookupConfig {
    SliceLookupConfigBuilder::new(
        ClientType::Slicelet,
        new_kubernetes_target(TEST_CLUSTER_URI, "fully-specified-service").unwrap(),
    )
    .with_client_id(Some(Uuid::from_u128(0x0123_4567_89ab_cdef_0123_4567_89ab_cdef)))
    .with_watch_rpc_timeout(Duration::from_secs(3))
    .unwrap()
    .with_min_retry_delay(Duration::from_millis(250))
    .with_max_retry_delay(Duration::from_secs(20))
    .with_enable_rate_limiting(true)
    .build()
}

#[test]
fn test_equal_configs_are_equal_and_hash_equal() {
    // Test plan: Verify that two fully specified configs with identical fields are equal and hash
    // equal, and that a clone stays equal and hashes the same.
    let config_a = create_fully_specified_config();
    let config_b = create_fully_specified_config();

    // Two configs with identical values for every field are equal and hash equal.
    assert_eq!(config_a, config_b);
    assert_eq!(calculate_hash(&config_a), calculate_hash(&config_b));

    // Cloning a config yields an equal config with the same hash.
    let config_a_clone = config_a.clone();
    assert_eq!(config_a, config_a_clone);
    assert_eq!(calculate_hash(&config_a), calculate_hash(&config_a_clone));

    // Equal configs are the same key, so re-inserting overwrites.
    let mut configs_by_label_map: HashMap<SliceLookupConfig, &str> = HashMap::new();
    configs_by_label_map.insert(config_a.clone(), "first");
    configs_by_label_map.insert(config_b.clone(), "second");
    assert_eq!(configs_by_label_map.len(), 1);
    assert_eq!(configs_by_label_map.get(&config_a), Some(&"second"));
}

#[test]
fn test_configs_differing_in_hashed_field_are_distinct_keys() {
    // Test plan: Verify that configs differing in a hashed field (`target`) are distinct HashMap
    // keys, coexisting as separate entries.
    let config_a: SliceLookupConfig = create_test_config("service-a");
    let config_b: SliceLookupConfig = create_test_config("service-b");

    let mut configs_by_label_map: HashMap<SliceLookupConfig, &str> = HashMap::new();
    configs_by_label_map.insert(config_a.clone(), "a");
    configs_by_label_map.insert(config_b.clone(), "b");

    assert_eq!(configs_by_label_map.len(), 2);
    assert_eq!(configs_by_label_map.get(&config_a), Some(&"a"));
    assert_eq!(configs_by_label_map.get(&config_b), Some(&"b"));
}
