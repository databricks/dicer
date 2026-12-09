//! DemoServer demonstrates a Dicer-sharded service.
//!
//! This server does the following.
//! - Exposes gRPC endpoints for Get, Put, and Delete operations
//! - Stores all state in an in-memory cache (5,000 entry maximum)
//! - Registers with Dicer via `Slicelet` to receive key assignments

use std::ops::Range;
use std::sync::Arc;
use std::time::Duration;

use anyhow::Context;
use async_trait::async_trait;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::{prefix_info, prefix_warn};
use dicer_demo_common::{target, tls_options, to_slice_key, TARGET_NAME};
use dicer_demo_proto_demo_proto_library::dicer::demo::demo_service_server::{
    DemoService,
    DemoServiceServer,
};
use dicer_demo_proto_demo_proto_library::dicer::demo::{
    DeleteValueRequestP,
    DeleteValueResponseP,
    GetValueRequestP,
    GetValueResponseP,
    PutValueRequestP,
    PutValueResponseP,
};
use dicer_rust_external::{HighSliceKey, Slice, SliceKey, SliceKeyHandle, Slicelet};
use futures::StreamExt;
use moka::sync::Cache;
use raf_draining::GLOBAL_DRAINING_REGISTRY;
use raf_server::{DatabricksServer, DatabricksServerBuilder};
use raf_tls::TlsOptions;
use rangemap::RangeSet;
use tokio::signal::unix::{signal, Signal, SignalKind};
use tonic::{Request, Response, Status};

/// The gRPC server port for client requests.
const SERVER_PORT: u16 = 8080;

/// The maximum number of entries in the in-memory cache.
const CACHE_MAX_ENTRIES: u64 = 5000;

/// The load reported to Dicer for every request.
const LOAD_PER_REQUEST: i32 = 100;

/// How long draining the `Slicelet` may take on shutdown.
const DRAIN_TIMEOUT: Duration = Duration::from_secs(10);

/// How long the server keeps serving after draining starts, so that the Assigner can reassign our
/// keys away and the updated assignment can reach all clients.
const SHUTDOWN_DELAY: Duration = Duration::from_secs(30);

/// How long in-flight RPCs may take to finish once the server stops accepting new ones.
const SHUTDOWN_GRACE_PERIOD: Duration = Duration::from_secs(15);

/// Runs the demo server and drains it on SIGTERM.
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt().with_ansi(false).init();
    let logger = PrefixLogger::new("DemoServerMain", "");

    // Kubernetes sends SIGTERM when it stops the pod. Without a handler, the server runs as PID 1
    // and ignores it. Installing the handler first keeps a SIGTERM that arrives during startup, so
    // the server still drains once it is up.
    let mut sigterm: Signal =
        signal(SignalKind::terminate()).context("Failed to install the SIGTERM handler.")?;

    let tls_options: Option<TlsOptions> = tls_options()?;

    // Create the `Slicelet` for Dicer integration.
    let slicelet: Arc<Slicelet> = Arc::new(
        Slicelet::builder(target(), tls_options.clone())
            .build()
            .context("Failed to create the Slicelet.")?,
    );

    // Build and start the gRPC server.
    let mut server_builder: DatabricksServerBuilder = DatabricksServer::builder()
        .add_service(DemoServiceServer::new(DemoServiceImpl::new(Arc::clone(&slicelet))))
        .set_port(SERVER_PORT);
    match tls_options {
        Some(tls_options) => {
            prefix_info!(logger, "Starting demo server on port {} with TLS enabled", SERVER_PORT);
            server_builder = server_builder.set_tls_options(tls_options);
        }
        None => {
            prefix_info!(
                logger,
                "Starting demo server on port {} without TLS (plaintext)",
                SERVER_PORT
            );
        }
    }
    let server: DatabricksServer = server_builder.start().await?;
    prefix_info!(logger, "DemoServer started on port {}", SERVER_PORT);

    // Start the `Slicelet` and connect to Dicer. The self port tells Dicer where clients should send
    // requests.
    slicelet
        .start(SERVER_PORT)
        .await
        .context("Failed to start the Slicelet.")?;
    prefix_info!(logger, "Slicelet started for target {}", TARGET_NAME);

    // Add an example listener that logs assignment changes.
    tokio::spawn(log_assignment_updates(Arc::clone(&slicelet)));

    // The server is now serving requests. Block until SIGTERM, then shut down gracefully.
    sigterm.recv().await;
    prefix_info!(logger, "Initiating graceful shutdown of gRPC server");

    // Tell the Assigner that this server is shutting down, then wait an unconditional
    // `SHUTDOWN_DELAY` for it to reassign our keys away and for the updated assignment to propagate
    // to all clients. In the meantime we still accept requests as usual.
    GLOBAL_DRAINING_REGISTRY
        .drain_and_await_completion(DRAIN_TIMEOUT)
        .await;
    tokio::time::sleep(SHUTDOWN_DELAY).await;

    // Stop accepting new requests and wait for in-flight RPCs to complete.
    match tokio::time::timeout(SHUTDOWN_GRACE_PERIOD, server.stop()).await {
        Ok(result) => result?,
        Err(_) => prefix_warn!(logger, "Grace period expired, forcing shutdown"),
    }
    prefix_info!(logger, "gRPC server shutdown complete");
    Ok(())
}

/// gRPC service implementation for `DemoService`. It uses an in-memory cache as the primary data
/// store for get, put, and delete operations.
struct DemoServiceImpl {
    /// The `Slicelet` that tracks which keys Dicer assigns to this server.
    slicelet: Arc<Slicelet>,

    /// In-memory cache with 5,000 entry maximum. Note that in practice you'd likely want to use
    /// `weigher` instead of an entry count to control the total size of the cache, if values can
    /// have significantly different weights.
    cache: Cache<i64, String>,

    /// Logger that prefixes each line with this service's name.
    logger: PrefixLogger,
}

impl DemoServiceImpl {
    /// Creates a service that checks key ownership with `slicelet`.
    ///
    /// # Arguments
    ///
    /// * `slicelet` - Dicer slicelet used to track key assignments.
    fn new(slicelet: Arc<Slicelet>) -> Self {
        DemoServiceImpl {
            slicelet,
            cache: Cache::new(CACHE_MAX_ENTRIES),
            logger: PrefixLogger::new("DemoServiceImpl", ""),
        }
    }

    /// Runs `operation` for `key` while holding a Slicelet handle, and reports load once per
    /// request, even when this server is not assigned the key. Returns the result of `operation`.
    ///
    /// # Arguments
    ///
    /// * `key` - Request key whose assignment and load are tracked.
    /// * `operation` - The request's work. The handle is held until it returns.
    fn with_handle<T>(&self, key: i64, operation: impl FnOnce() -> T) -> T {
        let slice_key: SliceKey = to_slice_key(key);

        // Check if this server is assigned this key by Dicer.
        let handle: SliceKeyHandle = self.slicelet.create_handle(&slice_key);
        if !handle.is_assigned_continuously() {
            // For this use case, we log a warning and still serve the request, favoring
            // availability. In production, you would likely want metrics to track and alert on
            // this.
            prefix_warn!(
                self.logger,
                every_n_sec = 1,
                "Key {} may not be assigned to this server",
                key
            );
        }

        // Report some load to Dicer for load balancing decisions.
        handle.increment_load_by(LOAD_PER_REQUEST);
        operation()
    }
}

#[async_trait]
impl DemoService for DemoServiceImpl {
    /// Returns the cached value, or `None` on a miss, even when this server is not
    /// assigned the key.
    async fn get_value(
        &self,
        request: Request<GetValueRequestP>,
    ) -> Result<Response<GetValueResponseP>, Status> {
        let key: i64 = request.get_ref().key();
        let value: Option<String> = self.with_handle(key, || self.cache.get(&key));
        let cache_status: &str = match value {
            Some(_) => "HIT",
            None => "MISS",
        };
        prefix_info!(self.logger, every_n_sec = 2, "GET Key={}, Cache {}", key, cache_status);
        Ok(Response::new(GetValueResponseP { value }))
    }

    /// Stores a value even when this server is not assigned the key.
    async fn put_value(
        &self,
        request: Request<PutValueRequestP>,
    ) -> Result<Response<PutValueResponseP>, Status> {
        let key: i64 = request.get_ref().key();
        let value: String = request.get_ref().value().to_owned();
        self.with_handle(key, || self.cache.insert(key, value));
        prefix_info!(self.logger, every_n_sec = 2, "PUT Key={}", key);
        Ok(Response::new(PutValueResponseP {}))
    }

    /// Removes a value even when this server is not assigned the key.
    async fn delete_value(
        &self,
        request: Request<DeleteValueRequestP>,
    ) -> Result<Response<DeleteValueResponseP>, Status> {
        let key: i64 = request.get_ref().key();
        self.with_handle(key, || self.cache.invalidate(&key));
        prefix_info!(self.logger, every_n_sec = 2, "DELETE Key={}", key);
        Ok(Response::new(DeleteValueResponseP {}))
    }
}

/// Logs the ranges added to and removed from this server's assignment each time it changes.
///
/// # Arguments
///
/// * `slicelet` - Dicer slicelet that provides assignment updates.
async fn log_assignment_updates(slicelet: Arc<Slicelet>) {
    let logger = PrefixLogger::new("DemoSliceletListener", "");
    let mut assigned_ranges: RangeSet<HighSliceKey> = RangeSet::new();
    let mut assignment_update_signals = slicelet.assignment_update_signals();
    while assignment_update_signals.next().await.is_some() {
        let assigned_slices: Vec<Slice> = slicelet.assigned_slices().iter().cloned().collect();
        let previous_assigned_ranges: RangeSet<HighSliceKey> = assigned_ranges;
        assigned_ranges = assigned_slices.iter().map(slice_to_range).collect();

        let removed: RangeSet<HighSliceKey> =
            difference(&previous_assigned_ranges, &assigned_ranges);
        let added: RangeSet<HighSliceKey> = difference(&assigned_ranges, &previous_assigned_ranges);
        prefix_info!(
            logger,
            "Assignment updated - Added: {:?}, Removed: {:?}. Currently assigned {} slices.",
            added,
            removed,
            assigned_slices.len()
        );
    }
}

/// Converts the given slice to a Rust `Range`.
///
/// # Arguments
///
/// * `slice` - Dicer slice to convert.
fn slice_to_range(slice: &Slice) -> Range<HighSliceKey> {
    slice.low_inclusive().clone().into_high_key()..slice.high_exclusive().to_owned()
}

/// Returns the set of ranges that are present in `set1` but not in `set2`.
///
/// # Arguments
///
/// * `set1` - Ranges to subtract from.
/// * `set2` - Ranges to remove from `set1`.
fn difference(
    set1: &RangeSet<HighSliceKey>,
    set2: &RangeSet<HighSliceKey>,
) -> RangeSet<HighSliceKey> {
    let mut diff: RangeSet<HighSliceKey> = set1.clone();
    for range in set2.iter() {
        diff.remove(range.clone());
    }
    diff
}
