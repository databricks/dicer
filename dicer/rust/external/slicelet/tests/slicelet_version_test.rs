use std::sync::LazyLock;

use caching_rust_util_testing::one_location::EXAMPLE_DATA_PLANE_LOCATION;
use common_conf_rust_static_flag_test::override_static_flag_value;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_rust_external::Slicelet;
use dicer_rust_external_slicelet::SliceletBuilderForTest;
use dicer_rust_external_types::target::new_app_target;
use raf_metrics_testing::verify_encoded_gauge;

static TEST_WHEREAMI: LazyLock<WhereAmI> = LazyLock::new(|| WhereAmI {
    kubernetes_location: Some(
        WhereAmI::from_json(EXAMPLE_DATA_PLANE_LOCATION).expect("test location parses"),
    ),
});

#[tokio::test]
async fn test_slicelet_valid_branch_name() {
    // Verify that the Slicelet version metric is recorded correctly, whether the branch name is
    // valid or empty.

    // The test is primarily focused on validating that the "commitTimestamp" label is 0 when the
    // branch name is unset, which is unaffected by the type of the target. We use an AppTarget so
    // that the test case can also validate that the "targetInstanceId" label is set as expected.
    let target = new_app_target("target", "instance-1").unwrap();

    let valid_branch_name = "service_2024-09-04_14.57.01Z_master_164f18b3_1957847387";
    // We use override_static_flag_value for branch_name to test metrics behavior with different
    // branch name values. Slicelet::builder() reads flags at initialization time, so overrides
    // set BEFORE calling builder() will be captured in the builder fields. This pattern is
    // generally UNSAFE (flags read later would see wrong values), but works here due to the
    // timing of flag reads in builder initialization.
    // We depend on the fact that Rust tests are configured to run serially in this repo.
    override_static_flag_value("databricks.branch.name", valid_branch_name.to_string()).unwrap();

    // Create the Slicelet and verify that the version metric is recorded.
    Slicelet::builder(target.clone(), None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_assigner("some-host".to_string(), 1234)
        .with_test_watch_config(true, 0)
        .with_test_whereami(&TEST_WHEREAMI)
        .allow_multiple_instances()
        .build()
        .unwrap();

    // Check that the version metric is recorded correctly.
    verify_encoded_gauge(
        "dicer_client_build_info",
        "The build info of the service running the Dicer client, value is always 1.",
        &[
            ("targetCluster", ""),
            ("targetName", "target"),
            ("targetInstanceId", "instance-1"),
            ("source", "Slicelet"),
            ("commitTimestamp", "2024-09-04_14.57.01Z"),
            ("language", "Rust"),
        ],
        1,
    );

    // Check that the commit timestamp metric is recorded with epoch millis as value.
    verify_encoded_gauge(
        "dicer_client_commit_timestamp",
        "The latest commit timestamp of the service running the Dicer client. \
        The commit timestamp is recorded in epoch milliseconds as value. \
        It's more convenient for aggregations.",
        &[
            ("targetCluster", ""),
            ("targetName", "target"),
            ("targetInstanceId", "instance-1"),
            ("source", "Slicelet"),
        ],
        1725461821000, // epoch millis for "2024-09-04_14.57.01Z"
    );

    // Test metrics behavior with an empty/invalid branch name.
    // Using override_static_flag_value here is safe for the same reasons as above:
    // the override is set BEFORE builder() is called, and Rust tests run serially.
    override_static_flag_value("databricks.branch.name", "".to_string()).unwrap();

    // Create a Slicelet and verify that the version metric is recorded with the updated branch
    // name.
    Slicelet::builder(target, None)
        .set_slicelet_hostname("12.34.56.78".to_string())
        .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
        .set_slicelet_kubernetes_namespace("example-namespace".to_string())
        .with_test_assigner("some-host".to_string(), 1234)
        .with_test_watch_config(true, 0)
        .with_test_whereami(&TEST_WHEREAMI)
        .allow_multiple_instances()
        .build()
        .unwrap();

    // Check that the version metric is recorded correctly.
    verify_encoded_gauge(
        "dicer_client_build_info",
        "The build info of the service running the Dicer client, value is always 1.",
        &[
            ("targetCluster", ""),
            ("targetName", "target"),
            ("targetInstanceId", "instance-1"),
            ("source", "Slicelet"),
            ("commitTimestamp", "unknown"), // "unknown" when branch name is empty.
            ("language", "Rust"),
        ],
        1,
    );

    // Check that the commit timestamp metric is 0 when branch name is empty/invalid.
    verify_encoded_gauge(
        "dicer_client_commit_timestamp",
        "The latest commit timestamp of the service running the Dicer client. \
        The commit timestamp is recorded in epoch milliseconds as value. \
        It's more convenient for aggregations.",
        &[
            ("targetCluster", ""),
            ("targetName", "target"),
            ("targetInstanceId", "instance-1"),
            ("source", "Slicelet"),
        ],
        0, // 0 when branch name is empty/invalid
    );
}
