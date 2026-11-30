use std::env;

use tonic::transport::Channel;
use dicer_common_test_proto_echo_proto::dicer::test::echo_service_client::EchoServiceClient;
use dicer_rust_client::ClientUuidStatus;
use dicer_rust_external_clerk::{set_slicelet_port_override_internal, ClerkBuilder};
use dicer_rust_external_types::target::{new_kubernetes_target, Target};
use dicer_rust_external_types::ResourceAddress;
use raf_metrics_testing::verify_encoded_counter;

/// Example of a valid Kubernetes cluster URI for testing.
const TEST_CLUSTER_URI: &str = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype3/01";

/// Identity stub factory — returns the resource address as-is.
fn identity_stub_factory(addr: &ResourceAddress) -> anyhow::Result<ResourceAddress> {
    Ok(addr.clone())
}

/// Asserts that the `dicer_client_uuid_status_total` counter was incremented exactly once
/// for the given target and status.
fn verify_uuid_status(target: &Target, status: ClientUuidStatus) {
    verify_encoded_counter(
        "dicer_client_uuid_status_total",
        "Count of Dicer client instances created, labeled by target, client type, and UUID \
         resolution status (valid, missing, or malformed). Targets with missing client UUIDs \
         need their deployments updated to set POD_UID. Malformed UUIDs should be fixed.",
        &[
            ("targetName", target.name()),
            ("clientType", "clerk"),
            ("clientUuidStatus", status.as_str()),
        ],
        1,
    );
}

#[tokio::test]
async fn test_build_clerk_with_options() {
    // Test plan: verify that we can build a Clerk with an example stub factory which produces
    // a Tonic client stub.
    let target = new_kubernetes_target(TEST_CLUSTER_URI, "test-rpc-service")
        .expect("Failed to create target");

    // The stub factory returns Ok(...) since channel creation with connect_lazy() never fails.
    let stub_factory = |addr: &ResourceAddress| {
        let channel = Channel::builder(addr.uri().clone()).connect_lazy();
        Ok(EchoServiceClient::new(channel))
    };

    // Build the Clerk and verify that it builds successfully.
    let result =
        ClerkBuilder::new(target, None, "test-slicelet.local".to_string()).build(stub_factory);

    assert!(result.is_ok(), "Failed to build Clerk: {:?}", result.err());
}

#[tokio::test]
async fn test_client_uuid_status_metrics() {
    // Test plan: verify that building a Clerk records the correct `clientUuidStatus` metric for
    // each UUID resolution scenario (valid, missing, malformed).
    // Note: These scenarios should be combined into a single test to guarantee sequential
    // execution, since the env-var-based cases mutate `POD_UID` which is process-global state.
    let target = new_kubernetes_target(TEST_CLUSTER_URI, "uuid-status-test")
        .expect("Failed to create target");

    // Case 1: POD_UID set to valid UUID → records `Valid`.
    // SAFETY: This test is single-threaded and no other thread reads env vars concurrently.
    unsafe { env::set_var("POD_UID", "a1b2c3d4-e5f6-7890-abcd-ef1234567890") };
    let mut builder = ClerkBuilder::new(target.clone(), None, "localhost".to_string());
    set_slicelet_port_override_internal(&mut builder, 12345);
    let _clerk = builder
        .build(identity_stub_factory)
        .expect("build should succeed");
    verify_uuid_status(&target, ClientUuidStatus::Valid);

    // Case 2: POD_UID not set → records `Missing`.
    // SAFETY: This test is single-threaded and no other thread reads env vars concurrently.
    unsafe { env::remove_var("POD_UID") };
    let mut builder = ClerkBuilder::new(target.clone(), None, "localhost".to_string());
    set_slicelet_port_override_internal(&mut builder, 12345);
    let _clerk = builder
        .build(identity_stub_factory)
        .expect("build should succeed");
    verify_uuid_status(&target, ClientUuidStatus::Missing);

    // Case 3: POD_UID set to invalid string → records `Malformed`.
    // SAFETY: This test is single-threaded and no other thread reads env vars concurrently.
    unsafe { env::set_var("POD_UID", "not-a-valid-uuid") };
    let mut builder = ClerkBuilder::new(target.clone(), None, "localhost".to_string());
    set_slicelet_port_override_internal(&mut builder, 12345);
    let _clerk = builder
        .build(identity_stub_factory)
        .expect("build should succeed");
    // SAFETY: This test is single-threaded and no other thread reads env vars concurrently.
    unsafe { env::remove_var("POD_UID") };
    verify_uuid_status(&target, ClientUuidStatus::Malformed);
}
