//! DemoClient demonstrates a Dicer-aware client.
//!
//! This client does the following.
//! - Uses the `Clerk` to discover which server owns each key
//! - Continuously sends random operations (GET, PUT, DELETE) for random keys (0-9999)
//! - Picks GET for 60% of operations, PUT for 30% and DELETE for 10%
//! - Load shifts every 60 seconds to simulate changing access patterns
//! - Logs operation type, latency, and response information

use std::fmt;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, Context};
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::{prefix_error, prefix_info};
use dicer_demo_common::{target, tls_options, to_slice_key, TARGET_NAME};
use dicer_demo_proto_demo_proto_library::dicer::demo::demo_service_client::DemoServiceClient;
use dicer_demo_proto_demo_proto_library::dicer::demo::{
    DeleteValueRequestP,
    GetValueRequestP,
    GetValueResponseP,
    PutValueRequestP,
};
use dicer_rust_external::{Clerk, ClerkBuilder, ResourceAddress, SliceKey};
use raf_tls::TlsOptions;
use rand::Rng;
use tokio::signal::unix::{signal, Signal, SignalKind};
use tonic::transport::{Channel, ClientTlsConfig, Endpoint};
use tonic::Response;

/// Total number of keys that we will send requests for (0 to NUM_KEYS-1).
const NUM_KEYS: i64 = 10000;

/// Maximum queries per second the client will send across all servers.
const MAX_QPS: u32 = 1000;

/// Minimum delay between requests to stay under the max QPS.
const MIN_DELAY: Duration = Duration::from_millis(1000 / MAX_QPS as u64);

/// How long to wait for the `Clerk` to receive its initial assignment.
const CLERK_READY_TIMEOUT: Duration = Duration::from_secs(60);

/// The deadline for each request to a demo server.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(5);

/// The DNS name in the demo server's certificate. Slicelets register using pod IP addresses (e.g.,
/// https://10.244.0.9:8080), so TLS connections verify the server against this name instead.
const SERVER_TLS_DOMAIN_NAME: &str = "demo-server.demo-server.svc.cluster.local";

/// Runs the demo client until it receives SIGTERM.
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt().with_ansi(false).init();
    let logger = PrefixLogger::new("DemoClientMain", "");

    // Kubernetes sends SIGTERM when it stops the pod. Without a handler, the client runs as PID 1
    // and ignores it. The handler keeps a SIGTERM that arrives before the request loop starts.
    let mut sigterm: Signal =
        signal(SignalKind::terminate()).context("Failed to install the SIGTERM handler.")?;

    let tls_options: Option<TlsOptions> = tls_options()?;

    // Get the Slicelet hostname from environment variable. In Kubernetes, this is the ClusterIP
    // service name for the DemoServer.
    let slicelet_host_name: String = std::env::var("SLICELET_HOST")
        .context("SLICELET_HOST environment variable must be set.")?;

    prefix_info!(
        logger,
        "Creating Clerk for {}, connecting to {}",
        TARGET_NAME,
        slicelet_host_name
    );

    // The stub factory creates a gRPC stub to each server address. When TLS is configured, use a
    // secure channel. Otherwise use plaintext.
    let stub_tls_options: Option<TlsOptions> = tls_options.clone();
    let stub_factory = move |resource_address: &ResourceAddress| {
        create_stub(resource_address, stub_tls_options.as_ref())
    };

    // Create the `Clerk` which will connect to Slicelets to learn about assignments.
    let clerk: Clerk<DemoServiceClient<Channel>> =
        ClerkBuilder::new(target(), tls_options, slicelet_host_name)
            .build(stub_factory)
            .context("Failed to create the Clerk.")?;

    prefix_info!(logger, "Waiting for Clerk to be ready...");
    // Wait up to `CLERK_READY_TIMEOUT` for the initial assignment, and fail if it doesn't arrive.
    // For this use case we take a hard dependency on being able to route requests to the
    // demo-server. Without that dependency, skip this wait and handle
    // `Clerk::get_stub_for_key` returning `Ok(None)` instead.
    // A SIGTERM during this wait exits right away instead of after the timeout.
    tokio::select! {
        _ = sigterm.recv() => {
            prefix_info!(logger, "Received SIGTERM while waiting for the Clerk, exiting");
            return Ok(());
        }
        ready_result = tokio::time::timeout(CLERK_READY_TIMEOUT, clerk.ready()) => {
            ready_result
                .with_context(|| format!("Clerk is not ready after {CLERK_READY_TIMEOUT:?}."))??;
        }
    }
    prefix_info!(logger, "Clerk is ready, starting request loop");

    let request_loop = async {
        let mut load_shifter = LoadShifter::new(NUM_KEYS);
        let mut request_counter: u64 = 0;

        // Continuous loop sending requests to random keys.
        loop {
            let start_time: Instant = Instant::now();
            request_counter += 1;
            let uniform: f64 = rand::rng().random();
            // Bias the keys towards lower values (simulating a non-uniform key distribution).
            let base_key: i64 = (NUM_KEYS as f64 * uniform.powf(4.0)) as i64;
            let key: i64 = load_shifter.shift_key(base_key);
            let slice_key: SliceKey = to_slice_key(key);

            // Randomly select the operation, with 60% GET, 30% PUT and 10% DELETE.
            let op_selection: f64 = rand::rng().random();
            let operation: Operation = if op_selection < 0.60 {
                Operation::Get
            } else if op_selection < 0.90 {
                Operation::Put
            } else {
                Operation::Delete
            };

            // Use the `Clerk` to find the server for this key.
            match clerk.get_stub_for_key(&slice_key) {
                Ok(Some(mut stub)) => {
                    let result: anyhow::Result<String> = async {
                        let log_details: String = match operation {
                            Operation::Get => {
                                let request = GetValueRequestP { key: Some(key) };
                                let response: Response<GetValueResponseP> =
                                    tokio::time::timeout(REQUEST_TIMEOUT, stub.get_value(request))
                                        .await??;
                                format!("Key={key:4}, Value={:?}", response.into_inner().value)
                            }
                            Operation::Put => {
                                let now_millis: u128 =
                                    SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis();
                                let value: String = format!("Value-{key}-{now_millis}");
                                let request = PutValueRequestP {
                                    key: Some(key),
                                    value: Some(value.clone()),
                                };
                                tokio::time::timeout(REQUEST_TIMEOUT, stub.put_value(request))
                                    .await??;
                                format!("Key={key:4}, Value={value}")
                            }
                            Operation::Delete => {
                                let request = DeleteValueRequestP { key: Some(key) };
                                tokio::time::timeout(REQUEST_TIMEOUT, stub.delete_value(request))
                                    .await??;
                                format!("Key={key:4}")
                            }
                        };
                        Ok(log_details)
                    }
                    .await;
                    match result {
                        Ok(log_details) => {
                            prefix_info!(
                                logger,
                                every_n_sec = 1,
                                "Request #{}: Op={:>6}, {}, Latency={}ms",
                                request_counter,
                                operation,
                                log_details,
                                start_time.elapsed().as_millis()
                            );
                        }
                        Err(error) => {
                            prefix_error!(
                                logger,
                                every_n_sec = 1,
                                "Request #{}: Op={:>6}, Key={:4}, ERROR: {:#}, Latency={}ms",
                                request_counter,
                                operation,
                                key,
                                error,
                                start_time.elapsed().as_millis()
                            );
                        }
                    }
                }
                Ok(None) => {
                    prefix_error!(
                        logger,
                        every_n_sec = 1,
                        "Request #{}: Op={:>6}, Key={:4}. Unexpected: could not get stub for key even \
                         though Clerk is ready",
                        request_counter,
                        operation,
                        key
                    );
                }
                Err(error) => {
                    prefix_error!(
                        logger,
                        every_n_sec = 1,
                        "Request #{}: Op={:>6}, Key={:4}, ERROR: {:#}",
                        request_counter,
                        operation,
                        key,
                        error
                    );
                }
            }

            // Sleep to stay under the maximum QPS.
            let iteration_duration: Duration = start_time.elapsed();
            if iteration_duration < MIN_DELAY {
                tokio::time::sleep(MIN_DELAY - iteration_duration).await;
            }
        }
    };
    tokio::select! {
        _ = sigterm.recv() => prefix_info!(logger, "Received SIGTERM, stopping the request loop"),
        _ = request_loop => {}
    }
    Ok(())
}

/// Creates a lazily connected stub for the demo server at `resource_address`. With
/// `tls_options`, the stub uses TLS and verifies the server as [`SERVER_TLS_DOMAIN_NAME`].
///
/// # Arguments
///
/// * `resource_address` - Address of the server that receives the stub's requests.
/// * `tls_options` - Optional TLS configuration for the connection.
///
/// # Errors
///
/// Returns an error if `resource_address` has no host or port, or if `tls_options` can't be
/// converted to a client TLS configuration.
fn create_stub(
    resource_address: &ResourceAddress,
    tls_options: Option<&TlsOptions>,
) -> anyhow::Result<DemoServiceClient<Channel>> {
    let host: &str = resource_address
        .uri()
        .host()
        .ok_or_else(|| anyhow!("Resource address {} has no host.", resource_address))?;
    let port: u16 = resource_address
        .uri()
        .port_u16()
        .ok_or_else(|| anyhow!("Resource address {} has no port.", resource_address))?;
    let endpoint: Endpoint = match tls_options {
        Some(tls_options) => {
            let tls_config: ClientTlsConfig =
                ClientTlsConfig::try_from(tls_options.clone())?.domain_name(SERVER_TLS_DOMAIN_NAME);
            Endpoint::from_shared(format!("https://{host}:{port}"))?.tls_config(tls_config)?
        }
        None => Endpoint::from_shared(format!("http://{host}:{port}"))?,
    };
    Ok(DemoServiceClient::new(endpoint.connect_lazy()))
}

/// An operation on the demo server.
#[derive(Clone, Copy)]
enum Operation {
    /// Reads a value from the server.
    Get,
    /// Stores a value on the server.
    Put,
    /// Removes a value from the server.
    Delete,
}

impl fmt::Display for Operation {
    /// Formats the operation as its uppercase RPC name.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let name: &str = match self {
            Operation::Get => "GET",
            Operation::Put => "PUT",
            Operation::Delete => "DELETE",
        };
        f.pad(name)
    }
}

/// Applies a shifting offset to keys to simulate changing access patterns over time. The offset
/// changes periodically (every 60 seconds) to simulate how real-world workloads may shift their
/// access patterns over time.
struct LoadShifter {
    /// Total number of keys in the keyspace.
    num_keys: i64,

    /// The last time the load was shifted.
    last_shift_time: Instant,

    /// Current offset added to keys to simulate shifting access patterns.
    key_offset: i64,

    /// Logger that prefixes each line with this shifter's name.
    logger: PrefixLogger,
}

impl LoadShifter {
    /// How often to shift the load pattern.
    const SHIFT_INTERVAL: Duration = Duration::from_secs(60);

    /// Creates a shifter for keys in `[0, num_keys)` with no offset.
    ///
    /// # Arguments
    ///
    /// * `num_keys` - Number of keys in the keyspace.
    fn new(num_keys: i64) -> Self {
        LoadShifter {
            num_keys,
            last_shift_time: Instant::now(),
            key_offset: 0,
            logger: PrefixLogger::new("LoadShifter", ""),
        }
    }

    /// Applies a shifting offset to `base_key`, changing it once per shift interval.
    /// Returns the shifted key, wrapped around to stay within `[0, num_keys)`.
    ///
    /// # Arguments
    ///
    /// * `base_key` - Original key to shift.
    fn shift_key(&mut self, base_key: i64) -> i64 {
        if self.last_shift_time.elapsed() >= Self::SHIFT_INTERVAL {
            self.key_offset = rand::rng().random_range(0..self.num_keys);
            self.last_shift_time = Instant::now();
            prefix_info!(self.logger, "Load shifted: new offset = {}", self.key_offset);
        }
        (base_key + self.key_offset) % self.num_keys
    }
}
