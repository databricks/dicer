use std::sync::LazyLock;

use tonic::Status;
use caching_rust_util_testing::one_location::EXAMPLE_DATA_PLANE_LOCATION;
use common_conf_rust_static_flag_test::override_static_flag_value;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_rust_external::{Slicelet, Target};
use dicer_rust_external_slicelet::SliceletBuilderForTest;

// The default WhereAmI used by builders for tests.
static TEST_WHEREAMI: LazyLock<WhereAmI> = LazyLock::new(|| WhereAmI {
    kubernetes_location: Some(
        WhereAmI::from_json(EXAMPLE_DATA_PLANE_LOCATION).expect("test location parses"),
    ),
});

#[tokio::test]
async fn test_multiple_slicelets() {
    // Test plan: Verify that attempts to instantiate multiple Slicelets fail, even
    // if they're for different targets.

    // This test simulates production behavior to validate singleton enforcement.
    // We use override_static_flag_value instead of SliceletBuilderForTest because:
    // 1. We're testing production code paths (singleton validation).
    // 2. Slicelet::builder() reads flags at initialization time, so overrides set
    //    BEFORE calling builder() will be captured in the builder fields.
    // 3. This pattern is generally UNSAFE (flags read later would see wrong values),
    //    but works here due to the timing of flag reads in builder initialization.
    //    We depend on the fact that Rust tests are configured to run serially in this repo.
    override_static_flag_value("databricks.dicer.assigner.host", "some-host".to_string()).unwrap();
    override_static_flag_value("databricks.dicer.assigner.rpc.port", 1234u16).unwrap();
    override_static_flag_value("databricks.dicer.client.watchFromDataPlane", true).unwrap();

    let target1 = Target::new("target1").unwrap();
    let target2 = Target::new("target2").unwrap();
    let target3 = Target::new("target3").unwrap();
    let target4 = Target::new("target4").unwrap();

    // We should be able to create one Slicelet successfully.
    Slicelet::builder(target1, None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_whereami(&TEST_WHEREAMI)
        .build()
        .unwrap();

    // Creating a second Slicelet should fail.
    Slicelet::builder(target2, None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_whereami(&TEST_WHEREAMI)
        .build()
        .unwrap_err();

    // Verify that builders with allow_multiple_instances can create additional Slicelets.
    Slicelet::builder(target3, None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_whereami(&TEST_WHEREAMI)
        .allow_multiple_instances()
        .build()
        .unwrap();
    Slicelet::builder(target4, None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_whereami(&TEST_WHEREAMI)
        .allow_multiple_instances()
        .build()
        .unwrap();
}
