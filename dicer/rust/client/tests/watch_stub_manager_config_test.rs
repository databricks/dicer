use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::time::Duration;

use caching_rust_util_testing::test_utils::calculate_hash;
use dicer_rust_client::{
    WatchAddress,
    WatchStubManagerConfig,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};
use dicer_rust_common::ClientType;
use raf_tls::TlsOptions;
use raf_tls_test_tls_options::TestTlsOptions;

/// The watch address the base config connects to.
const TEST_WATCH_ADDRESS: &str = "https://localhost:8080";

/// A second watch address, for configs that differ from the base config in `watch_address`.
const TEST_OTHER_WATCH_ADDRESS: &str = "https://localhost:9090";

/// Builds a [`WatchStubManagerConfig`] varying only `tls_options` and `target_name`.
fn create_test_config(
    tls_options: Option<TlsOptions>,
    target_name: &str,
) -> WatchStubManagerConfig {
    create_config(
        ClientType::Clerk,
        target_name,
        TEST_WATCH_ADDRESS,
        tls_options,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    )
}

/// Builds a config for `target_name`, with each field overridable to derive one-field variants.
fn create_config(
    client_type: ClientType,
    target_name: &str,
    watch_address: &str,
    tls_options: Option<TlsOptions>,
    watch_from_data_plane: bool,
    watch_stub_cache_time: Duration,
    source_ip: Option<IpAddr>,
) -> WatchStubManagerConfig {
    WatchStubManagerConfig::new(
        client_type,
        target_name,
        WatchAddress::from_address(watch_address),
        tls_options,
        watch_from_data_plane,
        watch_stub_cache_time,
        source_ip,
    )
}

#[allow(clippy::mutable_key_type)]
#[test]
fn test_tls_options_ignored_by_hash_but_coexist_as_distinct_keys() {
    // Test plan: Verify that configs differing only in `tls_options` hash equal but coexist as
    // distinct HashMap entries.
    let client_tls_options: TlsOptions = TestTlsOptions::client_tls_options();
    let server_tls_options: TlsOptions = TestTlsOptions::server_tls_options();
    // Confirm that the two TLS options are distinct.
    assert_ne!(client_tls_options, server_tls_options);

    let without_tls_config: WatchStubManagerConfig =
        create_test_config(/* tls_options= */ None, "test-service");
    let client_tls_config: WatchStubManagerConfig =
        create_test_config(Some(client_tls_options), "test-service");
    let server_tls_config: WatchStubManagerConfig =
        create_test_config(Some(server_tls_options), "test-service");

    // All three configs share the same hash because `tls_options` is excluded from it.
    assert_eq!(calculate_hash(&without_tls_config), calculate_hash(&client_tls_config));
    assert_eq!(calculate_hash(&without_tls_config), calculate_hash(&server_tls_config));

    // Despite the shared hash value, the three configs are distinct keys.
    let mut configs_by_label_map: HashMap<WatchStubManagerConfig, &str> = HashMap::new();
    configs_by_label_map.insert(without_tls_config.clone(), "no-tls");
    configs_by_label_map.insert(client_tls_config.clone(), "client");
    configs_by_label_map.insert(server_tls_config.clone(), "server");

    assert_eq!(configs_by_label_map.len(), 3);
    assert_eq!(configs_by_label_map.get(&without_tls_config), Some(&"no-tls"));
    assert_eq!(configs_by_label_map.get(&client_tls_config), Some(&"client"));
    assert_eq!(configs_by_label_map.get(&server_tls_config), Some(&"server"));
}

#[test]
fn test_client_name_is_derived_from_client_type_and_target_name() {
    // Test plan: Verify that `client_name` is derived from the client type and target name, so it
    // can never drift from the lookup identity it describes. Verify this by checking a Clerk
    // config, then a config with different identity fields, then a config differing only in a
    // connection field the name does not depend on. Rust has no `copy`, so unlike the Scala suite
    // each variant is built directly through `WatchStubManagerConfig::new`.

    // Setup: Build a Clerk config to vary from.
    let clerk_config: WatchStubManagerConfig =
        create_test_config(/* tls_options= */ None, "derive-test");

    // Verify: The directly built config derives the name from its own parameters.
    assert_eq!(clerk_config.client_name(), "dicer-clerk-derive-test");

    // Verify: Different identity fields derive a different name.
    let slicelet_config: WatchStubManagerConfig = create_config(
        ClientType::Slicelet,
        "derive-test-other",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    );
    assert_eq!(slicelet_config.client_name(), "dicer-slicelet-derive-test-other");

    // Verify: Changing only the watch address keeps the name, since the name is not derived from
    // the address.
    let readdressed_config: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "derive-test",
        TEST_OTHER_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    );
    let other_watch_address: WatchAddress = WatchAddress::from_address(TEST_OTHER_WATCH_ADDRESS);
    assert_eq!(readdressed_config.client_name(), "dicer-clerk-derive-test");
    assert_eq!(readdressed_config.watch_address(), &other_watch_address);
}

#[test]
fn test_equal_configs_are_equal_and_hash_equal() {
    // Test plan: Verify that two separately built configs whose fields all match are equal and hash
    // equal, which is what `SliceLookupCache` relies on to key a lookup by its watch connection,
    // and that a clone stays equal and hashes the same. Verify this by building the same config
    // twice, with every field set to a non-default value, and comparing the two instances and a
    // clone. Inequality of configs that differ is covered by the per-field test below. Mirrors
    // `WatchStubManagerConfigSuite`'s "equals and hashCode treat configs with identical fields as
    // the same value".

    // Setup: Build the same config twice, with every field set to a non-default value, so the two
    // instances are distinct but field-identical and every field takes part in the comparison. The
    // TLS options are built separately for each instance, so they are compared by value.
    let create_fully_specified_config = || {
        create_config(
            ClientType::Slicelet,
            "equal-configs-test",
            TEST_OTHER_WATCH_ADDRESS,
            Some(TestTlsOptions::client_tls_options()),
            /* watch_from_data_plane= */ true,
            DEFAULT_WATCH_STUB_CACHE_TIME + Duration::from_secs(1),
            Some(IpAddr::V4(Ipv4Addr::new(10, 4, 5, 6))),
        )
    };
    let config: WatchStubManagerConfig = create_fully_specified_config();
    let identical_config: WatchStubManagerConfig = create_fully_specified_config();

    // Verify: The two configs are equal and hash equal.
    assert_eq!(config, identical_config);
    assert_eq!(calculate_hash(&config), calculate_hash(&identical_config));

    // Verify: Cloning a config yields an equal config with the same hash.
    let config_clone: WatchStubManagerConfig = config.clone();
    assert_eq!(config, config_clone);
    assert_eq!(calculate_hash(&config), calculate_hash(&config_clone));
}

#[test]
fn test_configs_differing_in_any_single_field_are_unequal() {
    // Test plan: Verify that every field participates in equality, so no two configs describing
    // different watch connections are conflated as one map key. Verify this by building a base
    // config and, for each field, a variant differing only in that field, then asserting each
    // variant is unequal to the base. `client_type` and `target_name` are covered through
    // `client_name`, which `new` derives from them rather than accepting directly. `source_ip`,
    // which `new` also folds into `client_name`, has a variant that differs in both. Mirrors
    // `WatchStubManagerConfigSuite`'s "equals distinguishes configs that differ in any single
    // field".

    // Setup: Build a base config to derive one-field variants from.
    let base_config: WatchStubManagerConfig =
        create_test_config(/* tls_options= */ None, "differing-fields-test");

    // Setup: Derive one variant per field, each differing from `base_config` in exactly that field.
    let varied_configs: Vec<(&str, WatchStubManagerConfig)> = vec![
        (
            "client_name via client_type",
            create_config(
                ClientType::Slicelet,
                "differing-fields-test",
                TEST_WATCH_ADDRESS,
                /* tls_options= */ None,
                /* watch_from_data_plane= */ false,
                DEFAULT_WATCH_STUB_CACHE_TIME,
                /* source_ip= */ None,
            ),
        ),
        (
            "client_name via target_name",
            create_test_config(/* tls_options= */ None, "differing-fields-test-other"),
        ),
        (
            "watch_address",
            create_config(
                ClientType::Clerk,
                "differing-fields-test",
                TEST_OTHER_WATCH_ADDRESS,
                /* tls_options= */ None,
                /* watch_from_data_plane= */ false,
                DEFAULT_WATCH_STUB_CACHE_TIME,
                /* source_ip= */ None,
            ),
        ),
        (
            "tls_options",
            create_test_config(Some(TestTlsOptions::client_tls_options()), "differing-fields-test"),
        ),
        (
            "watch_from_data_plane",
            create_config(
                ClientType::Clerk,
                "differing-fields-test",
                TEST_WATCH_ADDRESS,
                /* tls_options= */ None,
                /* watch_from_data_plane= */ true,
                DEFAULT_WATCH_STUB_CACHE_TIME,
                /* source_ip= */ None,
            ),
        ),
        (
            "watch_stub_cache_time",
            create_config(
                ClientType::Clerk,
                "differing-fields-test",
                TEST_WATCH_ADDRESS,
                /* tls_options= */ None,
                /* watch_from_data_plane= */ false,
                DEFAULT_WATCH_STUB_CACHE_TIME + Duration::from_secs(1),
                /* source_ip= */ None,
            ),
        ),
        (
            "source_ip",
            create_config(
                ClientType::Clerk,
                "differing-fields-test",
                TEST_WATCH_ADDRESS,
                /* tls_options= */ None,
                /* watch_from_data_plane= */ false,
                DEFAULT_WATCH_STUB_CACHE_TIME,
                Some(IpAddr::V4(Ipv4Addr::new(10, 4, 5, 6))),
            ),
        ),
    ];

    // Verify: Every variant is unequal to the base config.
    for (field_name, varied_config) in varied_configs {
        assert_ne!(
            base_config, varied_config,
            "configs differing in {field_name} should be unequal"
        );
    }
}

#[test]
fn test_debug_rendering_names_every_field() {
    // Test plan: Verify that the `Debug` rendering reports each field by name, since it is what logs
    // and test failure messages surface when a config is unexpected. The field names are asserted
    // individually rather than against a whole expected string, because the derived `Debug` nests
    // renderings this crate does not own. This has no Scala counterpart, because the case class's
    // synthesized `toString` is positional and names no fields.

    // Setup: Render a config with `Debug`.
    let config: WatchStubManagerConfig =
        create_test_config(/* tls_options= */ None, "debug-rendering-test");
    let rendering: String = format!("{config:?}");

    // Verify: The rendering names every field.
    for field_name in [
        "client_name",
        "watch_address",
        "tls_options",
        "watch_from_data_plane",
        "watch_stub_cache_time",
        "source_ip",
    ] {
        assert!(
            rendering.contains(field_name),
            "the Debug rendering should name {field_name}, got {rendering}"
        );
    }
    // Verify: The rendering carries the derived client name, not just the field label.
    assert!(rendering.contains("dicer-clerk-debug-rendering-test"));
}

#[test]
fn test_configs_differing_only_in_source_ip_are_distinct() {
    // Test plan: Verify that `source_ip` reaches `client_name` and participates in equality.
    // Verify this by building three configs differing only in `source_ip`, then checking their
    // names and inequality.

    // Setup: One unbound config and two bound to different local addresses.
    let unbound: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "source-ip-test",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    );
    let first_nic: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "source-ip-test",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        Some(IpAddr::V4(Ipv4Addr::new(10, 4, 5, 6))),
    );
    let second_nic: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "source-ip-test",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        Some(IpAddr::V4(Ipv4Addr::new(10, 7, 8, 9))),
    );

    // Verify: A bound config's name carries its address.
    assert_eq!(unbound.client_name(), "dicer-clerk-source-ip-test");
    assert_eq!(first_nic.client_name(), "dicer-clerk-source-ip-test-src-10.4.5.6");
    assert_eq!(second_nic.client_name(), "dicer-clerk-source-ip-test-src-10.7.8.9");

    // Verify: They are pairwise unequal.
    assert_ne!(unbound, first_nic);
    assert_ne!(unbound, second_nic);
    assert_ne!(first_nic, second_nic);
}

#[test]
fn test_source_bound_client_name_formats_the_source_ip_like_get_host_address() {
    // Test plan: Verify that a source-bound `client_name` writes the source address the way Java's
    // `InetAddress.getHostAddress` does, so the Rust and Scala clients name an IPv6-bound
    // connection identically. Verify this by building configs bound to an unscoped IPv6 address and
    // to an IPv4-mapped IPv6 address, then checking their names. Java's `getByName` converts an
    // IPv4-mapped address to an `Inet4Address`, so the second case pins that Rust performs the same
    // conversion. Mirrors `WatchStubManagerConfigSuite`'s "a source-bound client name formats the
    // source IP like getHostAddress".

    // Setup: One config bound to an unscoped IPv6 address and one bound to an IPv4-mapped IPv6
    // address.
    let ipv6_bound: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "ip-format-test",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        Some(IpAddr::V6(Ipv6Addr::new(0x2001, 0xdb8, 0, 0, 0, 0, 0, 1))),
    );
    let ipv4_mapped_bound: WatchStubManagerConfig = create_config(
        ClientType::Clerk,
        "ip-format-test",
        TEST_WATCH_ADDRESS,
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        Some(IpAddr::V6(Ipv4Addr::new(10, 4, 5, 6).to_ipv6_mapped())),
    );

    // Verify: The IPv6 address is written uncompressed, and the IPv4-mapped one as its IPv4
    // address.
    assert_eq!(ipv6_bound.client_name(), "dicer-clerk-ip-format-test-src-2001:db8:0:0:0:0:0:1");
    assert_eq!(ipv4_mapped_bound.client_name(), "dicer-clerk-ip-format-test-src-10.4.5.6");
}
