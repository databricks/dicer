use std::sync::LazyLock;

use caching_rust_util_testing::one_location::EXAMPLE_CONTROL_PLANE_LOCATION;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_rust_external::{SliceKey, Slicelet, Target};
use dicer_rust_external_slicelet::SliceletBuilderForTest;
use raf_metrics_testing::{verify_encoded_counter, verify_encoded_gauge};

static TEST_WHEREAMI: LazyLock<WhereAmI> = LazyLock::new(|| WhereAmI {
    kubernetes_location: Some(
        WhereAmI::from_json(EXAMPLE_CONTROL_PLANE_LOCATION).expect("test location parses"),
    ),
});

#[tokio::test]
async fn test_create_handle_vs_create_owned_handle() {
    // Test plan: Verify that create_handle and create_owned_handle update the same metrics.
    // Create one SliceKey, and first create a SliceKeyHandle using create_handle, and verify the
    // metrics that result from its creation. Then, create a second SliceKeyHandle using
    // create_owned_handle, and verify that the metrics that result from its creation update the
    // same ones as the first handle's creation.

    let target = Target::new("test-create-handle-target").unwrap();

    // Initialize a Slicelet using the test target.
    let slicelet = Slicelet::builder(target.clone(), None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_assigner("localhost".to_string(), 12345)
        .with_test_watch_config(false, 0)
        .with_test_whereami(&TEST_WHEREAMI)
        .build()
        .unwrap();

    // Create an application key from which the SliceKey and two SliceKeyHandles will be created.
    let application_key = b"test_application_key";

    // Verify the metrics related to the creation of the SliceKeyHandle using the create_handle
    // method.
    verify_handle_metrics(&slicelet, target.name(), application_key, false, 0);

    // Verify the metrics related to the creation of the SliceKeyHandle using the
    // create_owned_handle method.
    verify_handle_metrics(
        &slicelet,
        target.name(),
        application_key,
        true,
        1, // current_created_total from the previous call to verify_handle_metrics.
    );
}

/// Creates a SliceKeyHandle using either the create_handle or create_owned_handle method, and
/// verifies the related metrics are properly updated when the handle is created and dropped.
///
/// # Parameters
/// - `slicelet`: The Slicelet to create the SliceKeyHandle on.
/// - `application_key`: The application key to create a SliceKey, and subsequent SliceKeyHandle
///                      using FarmHash64 fingerprinting, from.
/// - `is_owned`: Whether the SliceKeyHandle should be created using the create_owned_handle method.
/// - `expected_created_total`: The current value of the
///                             dicer_slicelet_slicekeyhandles_created_total metric, prior to the
///                             handle being created.
fn verify_handle_metrics(
    slicelet: &Slicelet,
    target_name: &str,
    application_key: &[u8],
    is_owned: bool,
    current_created_total: u64,
) {
    // Create the SliceKey from which the SliceKeyHandle will be created.
    let slice_key = SliceKey::new_farmhash_fingerprint64(application_key);

    {
        // Create the SliceKeyHandle using the appropriate method.
        let _handle = if is_owned {
            slicelet.create_owned_handle(slice_key.clone())
        } else {
            slicelet.create_handle(&slice_key)
        };

        // Verify the metrics related to the creation of the SliceKeyHandle. The total number of
        // handles created should be one more than the current value, and the outstanding handles
        // gauge should be 1.
        verify_encoded_counter(
            "dicer_slicelet_slicekeyhandles_created_total",
            "The number of SliceKeyHandles opened",
            &[("targetCluster", ""), ("targetName", target_name), ("targetInstanceId", "")],
            current_created_total + 1,
        );
        verify_encoded_gauge(
            "dicer_slicelet_slicekeyhandles_outstanding",
            "The number of SliceKeyHandles opened and not yet closed",
            &[("targetCluster", ""), ("targetName", target_name), ("targetInstanceId", "")],
            1,
        );

        // The handle will be dropped at the end of this scope.
    }

    // Verify the metrics after the SliceKeyHandle is dropped, which should decrement the outstanding
    // handles gauge to 0. The created handles total metric should remain the same.
    verify_encoded_counter(
        "dicer_slicelet_slicekeyhandles_created_total",
        "The number of SliceKeyHandles opened",
        &[("targetCluster", ""), ("targetName", target_name), ("targetInstanceId", "")],
        current_created_total + 1,
    );
    verify_encoded_gauge(
        "dicer_slicelet_slicekeyhandles_outstanding",
        "The number of SliceKeyHandles opened and not yet closed",
        &[("targetCluster", ""), ("targetName", target_name), ("targetInstanceId", "")],
        0,
    );
}
