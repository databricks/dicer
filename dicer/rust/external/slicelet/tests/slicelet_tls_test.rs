use std::sync::LazyLock;
use std::time::Duration;

use tonic::transport::{Channel, ClientTlsConfig, Endpoint};
use tonic::Code;
use caching_rust_util_testing::one_location::EXAMPLE_CONTROL_PLANE_LOCATION;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_common_proto_common_proto::dicer::assignment_service_client::AssignmentServiceClient;
use dicer_common_proto_common_proto::dicer::ClientRequestP;
use dicer_rust_external::{Slicelet, Target};
use dicer_rust_external_slicelet::{
    get_watch_server_port_for_test,
    SliceletBuilderForTest,
};
use raf_testing_crypto::ensure_crypto_provider;
use raf_tls_test_tls_options::TestTlsOptions;

/// The control-plane location required to start a Slicelet in this test.
static TEST_WHEREAMI: LazyLock<WhereAmI> = LazyLock::new(|| WhereAmI {
    kubernetes_location: Some(
        WhereAmI::from_json(EXAMPLE_CONTROL_PLANE_LOCATION).expect("test location parses"),
    ),
});

#[tokio::test]
async fn server_tls_override_and_shared_fallback_serve_watch_rpcs() {
    // Test plan: Exercise the public Slicelet builder and real watch endpoint with the existing
    // client/server test identities. The Clerk trusts only the server certificate, so an ignored
    // override or forwarding it to the outbound client makes the TLS RPC fail.
    // Also verify server-only TLS and shared-TLS fallback when no override is supplied.
    ensure_crypto_provider();
    let client_tls = TestTlsOptions::client_tls_options();
    let server_tls = TestTlsOptions::server_tls_options();
    assert_ne!(client_tls, server_tls);

    for (name, shared, server_override) in [
        ("override", Some(client_tls.clone()), Some(server_tls.clone())),
        ("server-only", None, Some(server_tls.clone())),
        ("shared-fallback", Some(server_tls.clone()), None),
    ] {
        let mut builder = Slicelet::builder(Target::new(format!("tls-{name}")).unwrap(), shared)
            .set_slicelet_hostname("localhost".to_string())
            .set_slicelet_uuid("b1681729-2559-43cf-883b-2bda0665a9fd".parse().unwrap())
            .set_slicelet_kubernetes_namespace("example-namespace".to_string())
            .with_test_assigner("localhost".to_string(), 12345)
            .with_test_watch_config(false, 0)
            .with_test_whereami(&TEST_WHEREAMI)
            .allow_multiple_instances();
        if let Some(tls) = server_override {
            builder = builder.set_server_tls_options(tls);
        }
        let slicelet = builder.build().unwrap();
        slicelet.start(1234).await.unwrap();
        let port = get_watch_server_port_for_test(&slicelet).unwrap();
        let tls_config: ClientTlsConfig =
            ClientTlsConfig::try_from(client_tls.clone()).expect("client TLS options convert");
        let channel: Channel = Endpoint::from_shared(format!("https://localhost:{port}"))
            .expect("watch address is a valid URI")
            .tls_config(tls_config)
            .expect("TLS config is valid")
            .connect_lazy();
        let mut client = AssignmentServiceClient::new(channel);
        // A malformed request returns immediately after the TLS handshake and dispatch to the
        // actual Watch handler, without waiting for an assignment from an Assigner.
        let status =
            tokio::time::timeout(Duration::from_secs(5), client.watch(ClientRequestP::default()))
                .await
                .expect("watch RPC must complete")
                .expect_err("the Watch handler must reject the malformed request");
        assert_eq!(status.code(), Code::InvalidArgument, "{name}: {status}");
    }
}
