//! Integration tests for [`SliceLookup`]'s channel lifecycle and dpage export.

use std::collections::{BTreeMap, HashMap};
use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, Utc};
use rstest::rstest;
use tonic::{Code, Status};
use dicer_common_proto_common_proto::dicer::client_request_p::slicelet_data_p::State as StateP;
use dicer_rust_client::client_slicez::{
    ClientTargetSlicezData,
    ClientTargetSlicezDataExporter,
};
use dicer_rust_client::{
    InternalClientConfig,
    SliceLookup,
    SliceLookupConfigBuilder,
    SubscriberDataSource,
    WatchAddress,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};
use dicer_rust_common::{
    Assignment,
    ClerkAssignmentCellValue,
    ClientType,
    KeyLoad,
    SliceMetrics,
    SliceletAssignmentCellValue,
    SliceletData,
    SubscriberData,
};
use dicer_rust_external_types::target::new_kubernetes_target;
use dicer_rust_external_types::{HighSliceKey, Slice, SliceKey};
use dicer_rust_testing::data_helpers::test_squid;
use dicer_rust_testing::test_slice_utils::identity;
use raf_metrics_testing::get_counter_value;

const TEST_CLUSTER_URI: &str = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01";
const WATCH_CHANNELS_CREATED_METRIC: &str = "dicer_client_watch_channels_created_total";

/// Returns `dicer_client_watch_channels_created_total` for `client_name`.
fn watch_channels_created(client_name: &str) -> u64 {
    get_counter_value(WATCH_CHANNELS_CREATED_METRIC, &[("clientName", client_name)]).unwrap_or(0)
}

/// Supplies Clerk subscriber data for lookup construction and lifecycle tests.
struct DummySubscriberDataSource;
impl SubscriberDataSource for DummySubscriberDataSource {
    fn snapshot(&self) -> Option<SubscriberData> {
        Some(SubscriberData::Clerk)
    }
}

/// [`SubscriberDataSource`] with a fixed snapshot for dpage exporter tests.
struct StaticSubscriberDataSource {
    data: Option<SubscriberData>,
}

impl SubscriberDataSource for StaticSubscriberDataSource {
    fn snapshot(&self) -> Option<SubscriberData> {
        self.data.clone()
    }
}

/// Build a test [`InternalClientConfig`] with the given watch address and
/// DP flag. All other knobs are pinned at defaults sufficient for
/// construction-time validation.
fn test_config(watch_address: WatchAddress, watch_from_data_plane: bool) -> InternalClientConfig {
    test_config_for_client_type(ClientType::Clerk, watch_address, watch_from_data_plane)
}

/// Build a test [`InternalClientConfig`] with the given client type, watch address, and DP flag.
fn test_config_for_client_type(
    client_type: ClientType,
    watch_address: WatchAddress,
    watch_from_data_plane: bool,
) -> InternalClientConfig {
    let builder = SliceLookupConfigBuilder::new(
        client_type,
        new_kubernetes_target(TEST_CLUSTER_URI, "test-service").expect("valid test target"),
    )
    .with_min_retry_delay(Duration::from_millis(100))
    .with_max_retry_delay(Duration::from_secs(30));
    InternalClientConfig::new(
        builder.build(),
        "slice-lookup-test".to_string(),
        watch_address,
        /* tls_options= */ None,
        watch_from_data_plane,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    )
}

#[test]
fn slice_lookup_new_succeeds_for_direct_uri() {
    // Test plan: A direct URI must construct successfully without discovery configuration.
    let address = WatchAddress::from_address("http://localhost:8080");
    let config = test_config(address, /* watch_from_data_plane= */ false);
    let lookup: Result<SliceLookup<ClerkAssignmentCellValue>, Status> =
        SliceLookup::new(config, Arc::new(DummySubscriberDataSource));
    assert!(lookup.is_ok(), "Direct URI must construct successfully: {:?}", lookup.err());
}

#[rstest]
#[case::uri(WatchAddress::from_address("http://localhost:12345"))]
#[case::invalid(WatchAddress::from_address(" not a URI "))]
fn slice_lookup_new_accepts_opaque_addresses(
    #[case] address: WatchAddress,
    #[values(false, true)] watch_from_data_plane: bool,
) {
    // Test plan: Direct URIs and malformed addresses must construct successfully for either plane
    // without discovery initialization or Dicer opt-in. RAF checks address syntax and discovery at
    // startup.
    let config = test_config(address, watch_from_data_plane);
    SliceLookup::<ClerkAssignmentCellValue>::new(config, Arc::new(DummySubscriberDataSource))
        .expect("lookup construction must not require discovery initialization");
}

#[rstest]
#[tokio::test]
async fn slice_lookup_start_succeeds_for_direct_uri(
    #[values(false, true)] watch_from_data_plane: bool,
) {
    // Test plan: A direct URI needs no discovery initialization. For either plane, starting the
    // lookup must succeed and create exactly one watch channel.
    let address = WatchAddress::from_address("http://localhost:12345");
    let config = test_config(address, watch_from_data_plane);
    let client_name: String = config.watch_stub_manager_config().client_name().to_string();
    let lookup: SliceLookup<ClerkAssignmentCellValue> =
        SliceLookup::new(config, Arc::new(DummySubscriberDataSource))
            .expect("direct URI must construct successfully");
    let baseline = watch_channels_created(&client_name);

    lookup
        .start(ClerkAssignmentCellValue::new)
        .expect("direct URI must start without discovery initialization");
    assert_eq!(watch_channels_created(&client_name) - baseline, 1);
}

#[rstest]
#[tokio::test]
async fn slice_lookup_start_rejects_invalid_address(
    #[values(false, true)] watch_from_data_plane: bool,
) {
    // Test plan: An address containing spaces is not a valid URI, but remains opaque during lookup
    // construction. For either plane, start must return InvalidArgument before launching the
    // watch loop, without creating a watch channel.
    let address = " not a URI ";
    let config = test_config(WatchAddress::from_address(address), watch_from_data_plane);
    let client_name: String = config.watch_stub_manager_config().client_name().to_string();
    let lookup: SliceLookup<ClerkAssignmentCellValue> =
        SliceLookup::new(config, Arc::new(DummySubscriberDataSource))
            .expect("address syntax is validated at startup");
    let baseline = watch_channels_created(&client_name);

    let error = lookup
        .start(ClerkAssignmentCellValue::new)
        .expect_err("invalid address must fail synchronously");
    assert_eq!(error.code(), Code::InvalidArgument);
    assert!(error
        .message()
        .starts_with(&format!("Failed to build GrpcChannel for {address}:")));
    assert_eq!(watch_channels_created(&client_name), baseline);
}

#[tokio::test]
async fn slice_lookup_start_fails_when_already_started() {
    // Test plan: Verify that only the first `SliceLookup::start` succeeds. Do this by starting
    // three times and asserting `failed_precondition` on the repeats.
    let address = WatchAddress::from_address("http://localhost:8080");
    let config = test_config_for_client_type(
        ClientType::Clerk,
        address,
        /* watch_from_data_plane= */ false,
    );
    let lookup: SliceLookup<ClerkAssignmentCellValue> =
        SliceLookup::new(config, Arc::new(DummySubscriberDataSource))
            .expect("SliceLookup should construct");

    lookup
        .start(ClerkAssignmentCellValue::new)
        .expect("first SliceLookup::start should succeed");
    let err = lookup
        .start(ClerkAssignmentCellValue::new)
        .expect_err("second SliceLookup::start should fail");
    assert_eq!(err.code(), Code::FailedPrecondition);
    let err = lookup
        .start(ClerkAssignmentCellValue::new)
        .expect_err("third SliceLookup::start should fail");
    assert_eq!(err.code(), Code::FailedPrecondition);
}

#[tokio::test]
async fn get_slicez_data_omits_slicelet_only_fields_for_clerk() {
    // Test plan: Verify that `get_slicez_data` omits Slicelet-only fields for Clerk clients. Do
    // this by building the SliceLookup with a Clerk subscriber snapshot and calling the dpage
    // exporter directly, then asserting that the result data contains no Slicelet-related fields.
    let address = WatchAddress::from_address("http://localhost:8080");
    let config: InternalClientConfig = test_config_for_client_type(
        ClientType::Clerk,
        address,
        /* watch_from_data_plane= */ false,
    );
    let lookup: SliceLookup<ClerkAssignmentCellValue> = SliceLookup::new(
        config,
        Arc::new(StaticSubscriberDataSource {
            data: Some(SubscriberData::Clerk),
        }),
    )
    .expect("Clerk SliceLookup should construct");
    lookup
        .start(ClerkAssignmentCellValue::new)
        .expect("Clerk SliceLookup should start");

    let data: ClientTargetSlicezData = lookup.get_slicez_data().await;

    assert_eq!(data.subscriber_debug_name, "slice-lookup-test");
    assert!(data.squid_opt.is_none());
    assert!(data.reported_load_per_resource_opt.is_none());
    assert!(data.reported_load_per_slice_opt.is_none());
    assert!(data.top_keys_opt.is_none());
    assert!(data.unattributed_load_by_slice_opt.is_none());
}

#[tokio::test]
async fn get_slicez_data_populates_slicelet_load_fields_from_snapshot() {
    // Test plan: Verify that `get_slicez_data` populates the Slicelet-only fields from the Slicelet
    // assignment snapshot. Do this by building the SliceLookup with a Slicelet subscriber snapshot
    // and calling the dpage exporter directly, then asserting that the result data contains the
    // expected Slicelet-only fields.

    /// Creates a valid [`SliceMetrics`] for dpage exporter tests.
    fn test_slice_metrics(slice: Slice, load: f64, top_keys: Vec<(SliceKey, f64)>) -> SliceMetrics {
        let window_low_inclusive: DateTime<Utc> =
            DateTime::from_timestamp(0, 0).expect("valid timestamp");
        let window_high_exclusive: DateTime<Utc> =
            DateTime::from_timestamp(60, 0).expect("valid timestamp");
        let key_loads: Vec<KeyLoad> = top_keys
            .into_iter()
            .map(|(key, key_load)| KeyLoad::new(key, key_load).expect("valid key load"))
            .collect();
        SliceMetrics::new(
            load,
            window_low_inclusive,
            window_high_exclusive,
            slice,
            key_loads,
            1,
            None,
        )
        .expect("valid slice load")
    }

    // Create the synthetic slicelet data for the test.
    let slice_a_to_m: Slice =
        Slice::new(identity("A"), HighSliceKey::Finite(identity("M"))).expect("valid test slice");
    let slice_m_to_inf: Slice =
        Slice::new(identity("M"), HighSliceKey::Infinity).expect("valid test slice");
    let attributed_metrics: Vec<SliceMetrics> = vec![
        test_slice_metrics(slice_a_to_m.clone(), 7.5, vec![(identity("B"), 3.25)]),
        test_slice_metrics(slice_m_to_inf.clone(), 2.5, vec![(identity("N"), 1.5)]),
    ];
    let unattributed_metrics: SliceMetrics =
        test_slice_metrics(slice_m_to_inf.clone(), 1.25, vec![(identity("Z"), 0.75)]);
    let squid = test_squid(42);
    let squid_for_assignment = squid.clone();
    let slicelet_data = SliceletData::new(
        squid.clone(),
        StateP::Running,
        "default".to_string(),
        attributed_metrics,
        Some(unattributed_metrics),
        None,
    );
    let address = WatchAddress::from_address("http://localhost:8080");
    let config: InternalClientConfig = test_config_for_client_type(
        ClientType::Slicelet,
        address,
        /* watch_from_data_plane= */ false,
    );
    let lookup: SliceLookup<SliceletAssignmentCellValue> = SliceLookup::new(
        config,
        Arc::new(StaticSubscriberDataSource {
            data: Some(SubscriberData::Slicelet(slicelet_data)),
        }),
    )
    .expect("Slicelet SliceLookup should construct");
    lookup
        .start(move |assignment: Assignment| {
            SliceletAssignmentCellValue::new(assignment, squid_for_assignment.clone())
        })
        .expect("Slicelet SliceLookup should start");

    let data: ClientTargetSlicezData = lookup.get_slicez_data().await;

    assert_eq!(data.subscriber_debug_name, "slice-lookup-test");
    assert_eq!(data.squid_opt, Some(squid.clone()));
    assert_eq!(
        data.reported_load_per_slice_opt,
        Some(HashMap::from([(slice_a_to_m.clone(), 7.5), (slice_m_to_inf.clone(), 2.5)]))
    );
    assert_eq!(
        data.unattributed_load_by_slice_opt,
        Some(HashMap::from([(slice_m_to_inf.clone(), 1.25)]))
    );
    assert_eq!(
        data.top_keys_opt,
        Some(BTreeMap::from([(identity("B"), 3.25), (identity("N"), 1.5), (identity("Z"), 0.75),]))
    );

    let reported_load_per_resource = data
        .reported_load_per_resource_opt
        .expect("Slicelet dpage data should include load per resource");
    assert_eq!(reported_load_per_resource.len(), 1);
    assert_eq!(reported_load_per_resource.get(&squid), Some(&10.0));
}
