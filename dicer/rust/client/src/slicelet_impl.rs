use std::borrow::Cow;
use std::fmt::{Debug, Formatter};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::Duration;
use std::{env, fmt};

use async_stream::stream;
use futures::Stream;
use http::StatusCode;
use prometheus_client::encoding::EncodeLabelSet;
use prometheus_client::metrics::counter::Counter;
use prometheus_client::metrics::gauge::Gauge;
use tonic::Status;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::watch_cell::{self, Watcher};
use caching_rust_util::{
    caching_error_code,
    prefix_degraded_alert,
    prefix_info,
    prefix_warn,
    system_clock,
};
use common_conf_rust_static_flag::static_flag;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_common_proto_common_proto::dicer::client_request_p::slicelet_data_p::State as StateP;
use dicer_rust_client_feature_rollouts::{
    AllDisabledFlag,
    DicerClientFeatureRolloutFlag,
    DicerClientFeatureRolloutFlagImpl,
    SLICELET_LOAD_DISTRIBUTION_REPORT_FLAG_NAME,
};
use dicer_rust_common::{
    configure_watch_server_builder,
    record_build_info,
    register_assignment_service,
    Assignment,
    AssignmentCellValue,
    ClientType,
    DicerAppIdentifier,
    Generation,
    SliceMetrics,
    SliceletAssignmentCellValue,
    SliceletData,
    SubscriberData,
    TargetMetricLabels,
    UnixTimeVersion,
    WatchServerConfig,
};
use dicer_rust_external_types::target::{
    new_app_target,
    new_kubernetes_target,
    target_variant,
    AppTarget,
    TargetVariant,
};
use dicer_rust_external_types::{ResourceAddress, SliceKey, Target};
use dicer_rust_friend::Squid;
use raf_draining::{DrainableFuture, GlobalDrainingBucket, GLOBAL_DRAINING_REGISTRY};
use raf_info_service_tracker::ReadinessProbeTracker;
use raf_metrics::{counter, gauge};
use raf_server::DatabricksServer;
use raf_tls::TlsOptions;
use uuid::Uuid;

use crate::client_slicez::CLIENT_SLICEZ;
use crate::ports::SLICELET_ASSIGNMENT_SERVER_PORT;
use crate::slicelet_key_cardinality_estimator::SliceletKeyCardinalityEstimator;
use crate::{
    slicelet_internal,
    InternalClientConfig,
    SliceLookup,
    SliceLookupConfig,
    SliceLookupConfigBuilder,
    SliceletAssignmentServer,
    SliceletMetricsAccumulator,
    SubscriberDataSource,
    WatchAddress,
    DEFAULT_WATCH_RPC_TIMEOUT,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};

static_flag!(
    DICER_ASSIGNER_HOST,
    "databricks.dicer.assigner.host",
    String,
    "",
    "The hostname or DBNS resource string used to talk to the Dicer Assigner"
);

static_flag!(
    DICER_ASSIGNER_RPC_PORT,
    "databricks.dicer.assigner.rpc.port",
    u16,
    24500,
    "The port used to talk to the Dicer Assigner for hostname-based addresses"
);

static_flag!(
    DICER_SLICELET_RPC_PORT,
    "databricks.dicer.slicelet.rpc.port",
    u16,
    SLICELET_ASSIGNMENT_SERVER_PORT,
    "The port on which Slicelets listen for assignment watch RPCs from Clerks"
);

static_flag!(
    DICER_SLICELET_WATCH_FROM_DATA_PLANE,
    "databricks.dicer.client.watchFromDataPlane",
    bool,
    false,
    "Whether the Slicelet is running in the data plane and watching assignments from the \
     Dicer Assigner running in the region's general cluster"
);

// Note: Unlike Scala, this flag might not be set for Rust binaries, but we optimistically
// get it and report it in the build info metric.
static_flag!(
    CLIENT_BRANCH_NAME,
    "databricks.branch.name",
    String,
    "unknown",
    "The branch name of the binary"
);

static_flag!(
    DICER_ENABLE_RATE_LIMITING_OVERRIDE,
    // ** IMPORTANT**: This value should be set by Caching team only.
    "databricks.dicer.internal.cachingteamonly.enableRateLimitingOverride",
    Option<bool>,
    None,
    "Overrides the client's watch-request rate-limiting policy. `Some(true)` forces rate limiting \
     on; `Some(false)` forces it off. `None` does not override the rate-limiting policy."
);

counter!(
    DICER_SLICELET_SLICEKEYHANDLES_CREATED_TOTAL,
    "The number of SliceKeyHandles opened",
    TargetMetricLabels
);

gauge!(
    DICER_SLICELET_SLICEKEYHANDLES_OUTSTANDING,
    "The number of SliceKeyHandles opened and not yet closed",
    TargetMetricLabels
);

static_flag!(
    DICER_WATCH_SERVER_TIMEOUT_SECONDS,
    // ** IMPORTANT**: This value should be set by Caching team only.
    "databricks.dicer.internal.cachingteamonly.watchServerTimeoutSeconds",
    i64,
    Duration::from_mins(10).as_secs() as i64, // 10 minutes
    "The timeout in seconds for watch server RPCs"
);

static_flag!(
    DICER_WATCH_RPC_TIMEOUT_MILLIS,
    // ** IMPORTANT**: DO NOT SET THIS MANUALLY for production code.
    "databricks.dicer.internal.cachingteamonly.watchRpcTimeoutMillis",
    Option<i64>,
    None,
    "Overrides the deadline the Slicelet sends on its own watch RPCs and, in turn, suggests to the \
     Clerks watching it. If not defined, the default value in the client implementation is used."
);

/// Prometheus labels for Slicelet state metrics.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
pub(crate) struct SliceletStateLabels {
    // These need to be camel case to be consistent with the label names used in Scala.
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    state: String,
}

impl SliceletStateLabels {
    pub(crate) fn new(target: &Target, state: StateP) -> SliceletStateLabels {
        let target_labels = TargetMetricLabels::from_target(target);
        SliceletStateLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            state: state.as_str_name().to_string(),
        }
    }
}

counter!(
    DICER_SLICELET_CURRENT_STATE_TOTAL,
    "Records how many times a Slicelet has reported this state as its current state.",
    SliceletStateLabels
);

/// Maximum number of CDF points a Slicelet reports across all its assigned Slices per load report,
/// split across Slices. Only relevant when distribution reporting is enabled.
/// See <internal link>.
const LOAD_DISTRIBUTION_CDF_POINT_BUDGET_PER_SLICELET: usize = 100;

/// Maximum key length in bytes recorded in load distributions and top keys. Longer keys are
/// truncated, but never below the Slice's lower bound key size, even if it exceeds this limit.
const SLICELET_LOAD_DISTRIBUTION_MAX_KEY_LENGTH_BYTES: usize = 64;

/// Whether a Slicelet has been created in this process yet. (We only allow one per process.)
static SLICELET_CREATED: Mutex<bool> = Mutex::new(false);

/// The next Slicelet number to use in [`SliceletImpl::get_debug_name`].
static NEXT_SLICELET_NUM: Mutex<i32> = Mutex::new(0);

/// Internal implementation of the Slicelet.
pub struct SliceletImpl {
    /// This is an `Arc` because it needs to be referenced from the SIGTERM handler.
    inner: Arc<SliceletInner>,
}

/// The internal state of the Slicelet, which is separated out so that it can be wrapped in an
/// `Arc`.
struct SliceletInner {
    /// The mutable state of the Slicelet.
    state: Arc<Mutex<SliceletState>>,

    /// Cached metric child for the number of [`SliceKeyHandle`]s created.
    slicekeyhandles_created_counter: Counter,

    /// Cached metric child for the number of outstanding [`SliceKeyHandle`]s.
    slicekeyhandles_outstanding_gauge: Gauge,

    /// The hostname of the current pod.
    slicelet_hostname: String,

    /// The UUID of the current pod.
    slicelet_uuid: Uuid,

    /// Accumulates load observed by this Slicelet.
    load_accumulator: Arc<SliceletMetricsAccumulator>,

    /// Holds an estimate of the cardinality of recently-seen keys for telemetry.
    key_cardinality_estimator: Arc<SliceletKeyCardinalityEstimator>,

    /// Sends heartbeats to the Assigner in the background. Eventually, this will also track the
    /// latest assignment and make it accessible.
    lookup: Arc<SliceLookup<SliceletAssignmentCellValue>>,

    /// The Dicer target that this Slicelet is for.
    target: Target,

    /// TLS options for the watch server that Clerks connect to.
    server_tls_options: Option<TlsOptions>,

    /// The port on which the Slicelet's watch server listens.
    slicelet_rpc_port: u16,

    /// Logger prefixed with the Slicelet's subscriber debug name.
    logger: PrefixLogger,
}

impl SliceletImpl {
    /// See `Slicelet::builder`.
    pub fn builder(target: Target, tls_options: Option<TlsOptions>) -> SliceletBuilderImpl {
        let feature_rollout_flag: Box<dyn DicerClientFeatureRolloutFlag> =
            DicerClientFeatureRolloutFlagImpl::create().unwrap_or_else(|status: Status| {
                let logger = PrefixLogger::new("Slicelet", target.to_string());
                prefix_degraded_alert!(
                    logger,
                    caching_error_code::RUST_DICER_CLIENT_FEATURE_ROLLOUT_CONFIG_INVALID,
                    "Feature rollout config cannot be loaded ({}), disabling all feature rollout \
                     flags",
                    status.message(),
                );
                Box::new(AllDisabledFlag)
            });
        SliceletBuilderImpl {
            target,
            slicelet_hostname: None,
            slicelet_uuid: None,
            slicelet_kubernetes_namespace: None,
            // TODO(<internal bug>): Fall back to the rollout flag rather than to false.
            enable_rate_limiting: DICER_ENABLE_RATE_LIMITING_OVERRIDE.get().unwrap_or(false),
            watch_rpc_timeout: DICER_WATCH_RPC_TIMEOUT_MILLIS
                .get()
                .map(|millis: i64| Duration::from_millis(millis as u64))
                .unwrap_or(DEFAULT_WATCH_RPC_TIMEOUT),
            client_tls_options: tls_options.clone(),
            server_tls_options: tls_options,
            assigner_host: DICER_ASSIGNER_HOST.get().to_string(),
            assigner_port: *DICER_ASSIGNER_RPC_PORT.get(),
            slicelet_rpc_port: *DICER_SLICELET_RPC_PORT.get(),
            watch_from_data_plane: *DICER_SLICELET_WATCH_FROM_DATA_PLANE.get(),
            branch_name: CLIENT_BRANCH_NAME.get().to_string(),
            load_distribution_max_key_length_bytes: SLICELET_LOAD_DISTRIBUTION_MAX_KEY_LENGTH_BYTES,
            readiness_provider: None,
            allow_multiple_instances: false,
            test_whereami_opt: None,
            feature_rollout_flag,
        }
    }

    /// Given a Slicelet target and hostname, returns a unique name that is useful for debugging.
    ///
    /// The format is `S{num}-{target}-{resource_name}`.
    pub fn get_debug_name(target: &Target, slicelet_hostname: &str) -> String {
        let num: i32 = {
            let mut next_slicelet_num: MutexGuard<i32> = NEXT_SLICELET_NUM
                .lock()
                .expect("NEXT_SLICELET_NUM lock poisoned");
            let num: i32 = *next_slicelet_num;
            *next_slicelet_num = num.wrapping_add(1);
            num
        };

        // Iterators returned by `split` always yield at least one element, but this isn't captured
        // by the type system, so we use `unwrap_or` instead of `unwrap` out of paranoia even though
        // the fallback case is unreachable in practice.
        let first_hostname_part: &str = slicelet_hostname.split('.').next().unwrap_or("");

        // Use just the first part of the hostname if it starts with a letter (so if the name is
        // 123.foo.xyz, we will use the full hostname - that is ok since such names are not seen
        // typically in production and this is for debugging only).
        let just_use_first_part: bool = first_hostname_part
            .chars()
            .next()
            .map(|c: char| c.is_alphabetic())
            == Some(true);
        let resource_name: &str = if just_use_first_part {
            first_hostname_part
        } else {
            slicelet_hostname
        };

        format!("S{num}-{target:?}-{resource_name}")
    }

    /// See `Slicelet::start`.
    pub async fn start(&self, self_port: u16) -> Result<(), Status> {
        // Check state and transition out of Init, wrapped in a block so that the lock is released
        // before the await point.
        {
            let mut state: MutexGuard<SliceletState> = self.inner.state.lock().unwrap();
            if state.state_enum != StateEnum::Init {
                return Err(Status::failed_precondition("Slicelet must be stopped to start"));
            }
            state.state_enum = StateEnum::Started;
        }

        // Create and start the watch RPC server that handles watch requests from Clerks.
        let watch_server_config = WatchServerConfig {
            port: self.inner.slicelet_rpc_port,
            tls_options: self.inner.server_tls_options.clone(),
            timeout: Duration::from_secs(*DICER_WATCH_SERVER_TIMEOUT_SECONDS.get() as u64),
        };

        let mut server_builder = DatabricksServer::builder();
        server_builder = configure_watch_server_builder(server_builder, watch_server_config);

        // Register the assignment service using the lookup's assignment cell.
        let assignment_server: SliceletAssignmentServer<SliceletAssignmentCellValue> =
            self.inner.lookup.create_assignment_server();
        server_builder = register_assignment_service(server_builder, assignment_server);

        // Build and start the watch server.
        let watch_server = server_builder
            .start()
            .await
            .map_err(|err| Status::internal(format!("Failed to start watch server: {err}")))?;

        // Get the active port and log it.
        let watch_server_port = watch_server
            .active_port()
            .ok_or_else(|| Status::internal("Watch server not using TCP"))?;

        prefix_info!(
            self.inner.logger,
            "Started Slicelet watch server on port {}",
            watch_server_port
        );

        // Create a globally unique identifier for the current Slicelet incarnation, that is
        // different across pod restarts. The trailing "/" matches Rust `tonic::transport::Uri`
        // behavior, which adds "/" for an empty path.
        let raw_resource_uri: String =
            format!("https://{}:{}/", self.inner.slicelet_hostname, self_port);
        let resource_address = ResourceAddress::new(&raw_resource_uri)?;
        let squid = Squid::create_for_new_incarnation(
            &system_clock(),
            resource_address,
            self.inner.slicelet_uuid,
        );

        // Spawn a background task that waits for the current process to receive a SIGTERM and then
        // transitions the Slicelet into the terminating state.
        let inner: Weak<SliceletInner> = Arc::downgrade(&self.inner);
        let squid_clone: Squid = squid.clone();

        let logger: PrefixLogger = self.inner.logger.clone();
        let slicelet_termination_future =
            DrainableFuture::new("slicelet-termination", move || async move {
                if let Some(inner) = inner.upgrade() {
                    prefix_info!(logger, "Setting state of {:?} to terminating.", squid_clone);
                    let mut state: MutexGuard<SliceletState> = inner.state.lock().unwrap();
                    state.state_enum = StateEnum::Terminating;
                }
            });
        GLOBAL_DRAINING_REGISTRY.add_component_to_bucket(
            slicelet_termination_future,
            GlobalDrainingBucket::Preparation,
        );

        // Populate state with the watch server and squid.
        {
            let mut state: MutexGuard<SliceletState> = self.inner.state.lock().unwrap();
            state.watch_server = Some(watch_server);
            state.squid = Some(squid.clone());
        }

        // Start the lookup and begin watching for assignments. Note that this occurs after
        // `state.squid` has been populated above, as it's needed by `SliceletSubscriberDataSource`
        // to successfully construct the Slicelet's subscriber data.
        let squid_for_cell_factory: Squid = squid.clone();
        self.inner.lookup.start(move |assignment: Assignment| {
            // SliceletAssignmentCellValue takes ownership of the squid and we don't have access to
            // the previous instance when the assignment changes, requiring us to clone it every
            // time. This could be optimized by having the lookup provide the previous
            // AssignmentCellValue to the factory here and taking from it instead.
            let squid: Squid = squid_for_cell_factory.clone();
            SliceletAssignmentCellValue::new(assignment, squid)
        })?;

        CLIENT_SLICEZ
            .register(Arc::<SliceLookup<SliceletAssignmentCellValue>>::clone(&self.inner.lookup));

        // Spawn a background task to watch for assignment changes and update
        // the load accumulator with the latest assignment. We do not use a
        // strong reference to `inner` to allow it to be dropped. The background
        // task will exit when no strong references to `inner` remain.
        let inner: Weak<SliceletInner> = Arc::downgrade(&self.inner);
        let watcher: Watcher<SliceletAssignmentCellValue> =
            self.inner.lookup.assignment_watcher().clone();
        tokio::spawn(async move {
            let mut known_generation: Generation = Generation::EMPTY;
            while let Some(inner) = inner.upgrade() {
                // Scope the `Ref` so that it is dropped before the await below.
                {
                    let assignment_ref: watch_cell::Ref<SliceletAssignmentCellValue> =
                        watcher.get();
                    if let Some(assignment) = assignment_ref.assignment_opt()
                        && assignment.generation() > known_generation
                    {
                        known_generation = assignment.generation();
                        inner
                            .load_accumulator
                            .on_assignment_changed(&squid, assignment);
                    }
                }
                // Drop the inner reference to allow the Slicelet to be dropped.
                drop(inner);
                // Await the next assignment.
                if watcher.changed_since(known_generation).await.is_err() {
                    break;
                }
            }
        });

        Ok(())
    }

    /// See `Slicelet::create_handle`.
    pub fn create_handle<'a>(&'a self, key: &'a SliceKey) -> SliceKeyHandleImpl<'a> {
        // Implementation note: The current implementation doesn't actually require the Slicelet to
        // outlive the returned SliceKeyHandle. We still declare the SliceKeyHandle to have the same
        // lifetime as the Slicelet to allow future optimizations that would require the
        // SliceKeyHandle to hold a back reference to the Slicelet (e.g. we could potentially get
        // rid of cloning the Arc of SliceletInner) without breaking customer code.
        let metric_hold = SliceKeyHandleMetricHold::record_metrics(
            &self.inner.slicekeyhandles_created_counter,
            &self.inner.slicekeyhandles_outstanding_gauge,
        );
        let starting_generation = self.inner.lookup.assignment_watcher().get().generation();
        SliceKeyHandleImpl {
            slicelet_inner: self.inner.clone(),
            key: Cow::Borrowed(key),
            starting_generation,
            metric_hold,
        }
    }

    /// See `Slicelet::create_owned_handle`.
    pub fn create_owned_handle(&self, key: SliceKey) -> SliceKeyHandleImpl<'static> {
        let metric_hold = SliceKeyHandleMetricHold::record_metrics(
            &self.inner.slicekeyhandles_created_counter,
            &self.inner.slicekeyhandles_outstanding_gauge,
        );
        let starting_generation = self.inner.lookup.assignment_watcher().get().generation();
        SliceKeyHandleImpl {
            slicelet_inner: self.inner.clone(),
            key: Cow::Owned(key),
            starting_generation,
            metric_hold,
        }
    }

    /// See `Slicelet::assigned_slices`.
    pub fn assigned_slices(&self) -> Arc<SliceletAssignmentCellValue> {
        self.inner.lookup.assignment_watcher().get().into_arc()
    }

    /// See `Slicelet::assignment_update_signals`.
    pub fn assignment_update_signals(&self) -> impl Stream<Item = ()> + Unpin + use<> {
        // The watcher does not hold a strong reference to `self.inner`, so the Slicelet can be
        // dropped while the stream is being awaited.
        let watcher: Watcher<SliceletAssignmentCellValue> =
            self.inner.lookup.assignment_watcher().clone();
        assignment_update_signals(watcher)
    }

    /// Returns the [`Target`] for the current Slicelet.
    pub fn target(&self) -> &Target {
        &self.inner.target
    }

    /// Test-only: returns the latest assignment known to the current Slicelet.
    pub fn latest_assignment_for_test(&self) -> Option<Assignment> {
        self.inner
            .lookup
            .assignment_watcher()
            .get()
            .assignment_opt()
            .cloned()
    }

    /// Test-only: returns the SQUID for the current Slicelet.
    pub fn squid_for_test(&self) -> Option<Squid> {
        self.inner.state.lock().unwrap().squid.clone()
    }

    /// Test-only: returns the port on which the watch server is listening for incoming watch
    /// requests.
    pub fn watch_server_port_for_test(&self) -> Option<u16> {
        let state: MutexGuard<SliceletState> = self.inner.state.lock().unwrap();
        state
            .watch_server
            .as_ref()
            .map(|server| server.active_port())?
    }
}

impl SliceletInner {
    /// Returns the first generation when `key` was assigned to the current pod, or `None` if it is
    /// not currently assigned here.
    fn get_continuously_assigned_generation(&self, key: &SliceKey) -> Option<Generation> {
        let assignment_ref: watch_cell::Ref<SliceletAssignmentCellValue> =
            self.lookup.assignment_watcher().get();
        if let Some((assignment, squid)) = assignment_ref.assignment_and_squid_opt.as_ref() {
            let generation_number_opt: Option<UnixTimeVersion> =
                assignment.continuously_assigned_generation(key, squid);
            generation_number_opt.map(|generation_number| {
                Generation::new(assignment.generation().incarnation(), generation_number)
            })
        } else {
            None
        }
    }
}

/// Provides the subscriber data to be included in the watch requests for Slicelets.
struct SliceletSubscriberDataSource {
    state: Arc<Mutex<SliceletState>>,
    load_accumulator: Arc<SliceletMetricsAccumulator>,
    key_cardinality_estimator: Arc<SliceletKeyCardinalityEstimator>,
    readiness_provider: ReadinessProvider,
    slicelet_kubernetes_namespace: String,
    target: Target,
    logger: PrefixLogger,
}

impl SubscriberDataSource for SliceletSubscriberDataSource {
    fn snapshot(&self) -> Option<SubscriberData> {
        let (state_enum, squid): (StateEnum, Squid) = {
            let state: MutexGuard<SliceletState> = self.state.lock().unwrap();
            (state.state_enum, state.squid.clone()?)
        };
        let state_enum_proto: StateP = match state_enum {
            // Inconceivable: `state.squid` being non-empty implies that our state must not be
            // `Init`.
            StateEnum::Init => StateP::Unknown,

            StateEnum::Started => {
                let is_ready: bool = (self.readiness_provider)();
                if is_ready {
                    StateP::Running
                } else {
                    StateP::NotReady
                }
            }
            StateEnum::Terminating => StateP::Terminating,
        };

        let (attributed_metrics, unattributed_metrics_opt): (
            Vec<SliceMetrics>,
            Option<SliceMetrics>,
        ) = match self.load_accumulator.read_slice_metrics() {
            Ok((attributed_metrics, unattributed_metrics)) => {
                (attributed_metrics, Some(unattributed_metrics))
            }
            Err(e) => {
                // Report the error to the metric which will trigger an alert. Failing to report
                // the load may cause Dicer to make suboptimal load balancing decisions. It
                // needs root cause investigation but it's not a critical error that should
                // cause the entire Slicelet to crash.
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                    log_every_n_sec = 30,
                    "Failed to read load: {}",
                    e
                );
                // Return empty loads on error.
                (Vec::new(), None)
            }
        };

        let slicelet_state_metric_labels = SliceletStateLabels::new(&self.target, state_enum_proto);
        DICER_SLICELET_CURRENT_STATE_TOTAL
            .get_or_create_owned(&slicelet_state_metric_labels)
            .inc();

        Some(SubscriberData::Slicelet(SliceletData::new(
            squid,
            state_enum_proto,
            self.slicelet_kubernetes_namespace.clone(),
            attributed_metrics,
            unattributed_metrics_opt,
            Some(self.key_cardinality_estimator.recent()),
        )))
    }
}

/// A function that returns the pod's current readiness status.
///
/// Implementations must not block.
pub type ReadinessProvider = Box<dyn Fn() -> bool + Send + Sync>;

impl Debug for SliceletImpl {
    fn fmt(&self, f: &mut Formatter) -> fmt::Result {
        f.debug_struct("Slicelet")
            .field("slicelet_hostname", &self.inner.slicelet_hostname)
            .finish()
    }
}

impl Drop for SliceletImpl {
    /// We expect the Slicelet to be running for the lifetime of the server, but
    /// in case it is dropped, we abort the background tasks that update the load
    /// distribution histogram or monitor for SIGTERM, and stop the watch server
    /// by spawning a background task to call the async stop() method.
    fn drop(&mut self) {
        let mut state = self.inner.state.lock().unwrap();

        // Stop the watch server in a best-effort manner, by spawning a
        // background task to call the async stop() method, because Drop is
        // synchronous and cannot await.
        if let Some(watch_server) = state.watch_server.take() {
            prefix_info!(self.inner.logger, "Stopping Slicelet watch server");
            let logger: PrefixLogger = self.inner.logger.clone();
            tokio::spawn(async move {
                if let Err(e) = watch_server.stop().await {
                    prefix_warn!(logger, "Failed to stop watch server: {}", e);
                }
            });
        }
    }
}

/// Internal implementation of the SliceKeyHandle.
pub struct SliceKeyHandleImpl<'a> {
    slicelet_inner: Arc<SliceletInner>,

    /// The key that this handle is for.
    ///
    /// This is a `Cow` so that in the common case where the handle is dropped immediately after
    /// calling `is_assigned_continuously`, we avoid the overhead of cloning the key, but in the
    /// case where the handle needs to be stashed in a long-lived data structure that cannot easily
    /// be parameterized by the lifetime of the Slicelet and the key, we can clone the key and
    /// convert the handle to have static lifetime via the `into_owned` method.
    key: Cow<'a, SliceKey>,

    /// The highest assignment generation known by the Slicelet as of the creation of this handle,
    /// or [`Generation::EMPTY`] if the initial assignment hasn't been received yet
    starting_generation: Generation,

    /// A helper that automatically decrements the outstanding handles gauge metric on drop.
    metric_hold: SliceKeyHandleMetricHold,
}

impl SliceKeyHandleImpl<'_> {
    /// See `SliceKeyHandle::is_assigned_continuously`.
    pub fn is_assigned_continuously(&self) -> bool {
        // Caveat: Generation is not currently guaranteed to be monotonically increasing, and it is
        // possible the key was reassigned at some intermediate point e.g. in some cases when the
        // Assigner restarts. For more details see the comment for `Generation::is_strict`.
        match self
            .slicelet_inner
            .get_continuously_assigned_generation(&self.key)
        {
            Some(assigned_since) => assigned_since <= self.starting_generation,
            None => false,
        }
    }

    /// See `SliceKeyHandle::increment_load_by`.
    pub fn increment_load_by(&self, value: i32) {
        self.slicelet_inner
            .load_accumulator
            .increment_primary_rate_by(&self.key, value);
        self.slicelet_inner.key_cardinality_estimator.add(&self.key);
    }

    /// See `SliceKeyHandle::into_owned`.
    pub fn into_owned(self) -> SliceKeyHandleImpl<'static> {
        SliceKeyHandleImpl {
            slicelet_inner: self.slicelet_inner,
            key: Cow::Owned(self.key.into_owned()),
            starting_generation: self.starting_generation,
            metric_hold: self.metric_hold,
        }
    }
}

/// A helper that automatically decrements the outstanding handles gauge on drop.
///
/// There are two reasons for having this helper instead of implementing `Drop` for
/// [`SliceKeyHandleImpl`] itself:
///
/// 1. [`SliceKeyHandleImpl::into_owned`] needs to move fields out of the handle, but the compiler
///    won't let us move out of a type with a manual `Drop` implementation.
/// 2. We want to make sure that we don't accidentally double-decrement the metric if
///    [`SliceKeyHandleImpl::into_owned`] has been called, since there will have been two separate
///    `SliceKeyHandleImpl` objects for the same logical handle.
struct SliceKeyHandleMetricHold {
    outstanding_gauge: Gauge,
}

impl SliceKeyHandleMetricHold {
    fn record_metrics(
        created_counter: &Counter,
        outstanding_gauge: &Gauge,
    ) -> SliceKeyHandleMetricHold {
        created_counter.inc();
        outstanding_gauge.inc();
        Self {
            outstanding_gauge: outstanding_gauge.clone(),
        }
    }
}

impl Drop for SliceKeyHandleMetricHold {
    fn drop(&mut self) {
        self.outstanding_gauge.dec();
    }
}

/// The internal implementation of [`Slicelet::assignment_update_signals`].
///
/// The only reason for factoring out this function from that method is so that
/// customers don't get distracted by the implementation details about boxing
/// the stream so that it implements `Unpin`.
fn assignment_update_signals(
    watcher: Watcher<SliceletAssignmentCellValue>,
) -> impl Stream<Item = ()> + Unpin {
    // We box the stream so that it implements `Unpin`. Otherwise, the caller
    // would need something like the `pin_mut!` macro from the `pin_utils` crate
    // to pin the stream to the stack to be able to await on the futures
    // returned by `StreamExt::next`, which is not very ergonomic.
    Box::pin(stream! {
        let mut known_generation: Generation = Generation::EMPTY;
        // `changed_since` will return an error when the cell is dropped, so we
        // exit the loop when that happens.
        while watcher.changed_since(known_generation).await.is_ok() {
            known_generation = watcher.get().generation();
            yield ();
        }
    })
}

/// Contains all the mutable state of the [`Slicelet`].
struct SliceletState {
    /// The current lifecycle state of the Slicelet.
    state_enum: StateEnum,

    /// The SQUID of the current server.
    ///
    /// This is always present unless [`Self::state_enum`] is [`StateEnum::Init`].
    squid: Option<Squid>,

    /// The running watch server that handles incoming watch requests from Clerks, which is
    /// populated when the Slicelet is started.
    watch_server: Option<DatabricksServer>,
}

/// Indicates which state the [`Slicelet`] is currently in.
///
/// The reason for the unusual choice of including "enum" in the name of this type is to minimize
/// confusion between this type and [`SliceletState`].
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum StateEnum {
    /// `start` has not been called yet.
    Init,

    /// `start` has been called (but not necessarily completed!).
    ///
    /// TODO(<internal bug>): refactor concurrency control to simplify reasoning about this state.
    Started,

    /// The process has received a SIGTERM but has not exited yet.
    Terminating,
}

/// A builder for [`SliceletImpl`] instances.
pub struct SliceletBuilderImpl {
    target: Target,
    slicelet_hostname: Option<String>,
    // TODO(<internal bug>): Rename to client_id for consistency once the Scala side has
    // consolidated both variables and removed slicelet_uuid from its config.
    slicelet_uuid: Option<Uuid>,
    slicelet_kubernetes_namespace: Option<String>,
    // TLS for the outbound Assigner connection (`client_tls_options`) and the inbound watch
    // server (`server_tls_options`). Both are seeded from the single `Slicelet::builder`
    // argument; `set_server_tls_options` overrides only the watch server.
    client_tls_options: Option<TlsOptions>,
    server_tls_options: Option<TlsOptions>,
    // Configuration fields initialized from static flags.
    assigner_host: String,
    assigner_port: u16,
    slicelet_rpc_port: u16,
    watch_from_data_plane: bool,
    branch_name: String,
    load_distribution_max_key_length_bytes: usize,
    readiness_provider: Option<ReadinessProvider>,
    // When true, bypasses the singleton enforcement, allowing multiple Slicelet instances per
    // process. Only for testing.
    allow_multiple_instances: bool,
    /// Whether the Slicelet's watch requests are rate-limited.
    enable_rate_limiting: bool,
    /// The deadline the Slicelet puts on the watch RPCs it sends to the Assigner.
    watch_rpc_timeout: Duration,
    /// When present, overrides the process-wide WhereAmI. Only for testing.
    test_whereami_opt: Option<&'static WhereAmI>,
    /// The [`DicerClientFeatureRolloutFlag`] instance used to control whether various features are
    /// enabled for the Slicelet. Boxed as `dyn` so that tests can inject their own
    /// [`DicerClientFeatureRolloutFlag`]s.
    feature_rollout_flag: Box<dyn DicerClientFeatureRolloutFlag>,
}

impl SliceletBuilderImpl {
    /// See `SliceletBuilder::set_slicelet_hostname`.
    pub fn set_slicelet_hostname(mut self, hostname: String) -> Self {
        self.slicelet_hostname = Some(hostname);
        self
    }

    /// See `SliceletBuilder::set_slicelet_uuid`.
    pub fn set_slicelet_uuid(mut self, uuid: Uuid) -> Self {
        self.slicelet_uuid = Some(uuid);
        self
    }

    /// See `SliceletBuilder::set_slicelet_kubernetes_namespace`.
    pub fn set_slicelet_kubernetes_namespace(mut self, namespace: String) -> Self {
        self.slicelet_kubernetes_namespace = Some(namespace);
        self
    }

    /// See `SliceletBuilder::set_server_tls_options`.
    pub fn set_server_tls_options(mut self, tls_options: TlsOptions) -> Self {
        self.server_tls_options = Some(tls_options);
        self
    }

    /// See `SliceletBuilder::build`.
    pub fn build(self) -> Result<SliceletImpl, Status> {
        let readiness_provider: ReadinessProvider = self.readiness_provider.unwrap_or_else(|| {
            // By default, report the process-wide readiness probe status.
            Box::new(|| ReadinessProbeTracker::current_pod_status() == StatusCode::OK)
        });
        let whereami = match self.test_whereami_opt {
            Some(w) => Ok(w),
            None => WhereAmI::get_ref().map_err(|_| {
                Status::failed_precondition(
                    "required cluster location information is not available",
                )
            }),
        };
        slicelet_internal::verify_slicelet_support_in_current_cluster(
            self.watch_from_data_plane,
            &whereami,
        )?;

        let mut slicelet_created: MutexGuard<bool> = SLICELET_CREATED.lock().unwrap();
        // Enforce that only one Slicelet can be created per process, unless
        // allow_multiple_instances is set (via DicerTestEnvironment).
        if *slicelet_created && !self.allow_multiple_instances {
            return Err(Status::failed_precondition(
                "A Slicelet already exists. You can only have one Slicelet per process.",
            ));
        }
        *slicelet_created = true;

        // The Target carrying the information for the assigner to distinguish the Slicelets from
        // different clusters or app instances.
        //
        // TODO(<internal bug>): We only include this information for data plane Slicelets of Kubernetes
        // targets, since we need Slicelets from multiple clusters to be part of the same target for
        // SMK migrations, and also because we do not want to put existing control plane Slicelets
        // at risk of taking a WhereAmI dependency that they don't need today. However we should
        // eventually include cluster URI information everywhere once it is has matured, and take
        // necessary steps to check its validity (that it does in fact align with the local
        // Assigner's cluster URI) before including it in control plane Slicelet target identifiers.
        let fully_qualified_target_if_needed: Target = if self.watch_from_data_plane {
            // The Slicelet is in the data plane watching the assigner in the general cluster.
            //
            // If the target is a Kubernetes target, capture the URI of the cluster that this
            // Slicelet is running in and annotate the Kubernetes target with this URI. If the URI
            // is not available, it is not safe to construct the Slicelet, as Dicer will not be able
            // to distinguish the Slicelet from those running in the other clusters (WhereAmI is
            // a documented hard dependency for data plane Slicelets).
            //
            // If the target is an AppTarget then the cluster URI is ignored. Note however that we
            // still return an error if the cluster URI is not available. This is intentional:
            // WhereAmI is a hard dependency for Dicer use in the data plane which we intend to
            // generally leverage (e.g., at least monitoring and alerting), so we intentionally do
            // not relax this dependency on WhereAmI for AppTargets in the data plane.
            match &whereami {
                Ok(w) => match target_variant(&self.target) {
                    TargetVariant::Kubernetes(_) => {
                        // It's fine to treat the absence of the cluster URI as the empty string,
                        // since the validation of the URI in `new_kubernetes_target` will fail for
                        // the empty string.
                        let cluster_uri: String = w
                            .kubernetes_location
                            .as_ref()
                            .and_then(|kl| kl.kubernetes_cluster_uri.clone())
                            .unwrap_or_default();
                        new_kubernetes_target(cluster_uri, self.target.name())
                            .map_err(|e| Status::invalid_argument(e.to_string()))?
                    }
                    TargetVariant::App(_) => self.target,
                },
                Err(_) => {
                    return Err(Status::failed_precondition(
                        "Slicelet was configured to connect to Dicer from the data plane \
                        (databricks.dicer.client.watchFromDataPlane was set), but is unable to \
                        connect because the required cluster location information is not available \
                        in the binary (provided by WhereAmI via environment variables). This \
                        indicates a critical issue with your release which should be rolled back \
                        immediately. See <internal link> for more information.",
                    ))
                }
            }
        } else {
            // The Slicelet will be watching the assigner in the local cluster and there is no need
            // to attach cluster URI to the Target. See TODO(<internal bug>).
            self.target
        };

        // Export the Slicelet's build info.
        record_build_info(
            &fully_qualified_target_if_needed,
            ClientType::Slicelet,
            &self.branch_name,
        );

        let slicelet_hostname: String = match self.slicelet_hostname {
            Some(hostname) => hostname,
            None => env::var("POD_IP").map_err(|_| {
                Status::invalid_argument(
                    "Unable to determine Slicelet host name. You must explicitly call \
                     set_slicelet_hostname if the POD_IP environment variable is unset.",
                )
            })?,
        };

        let slicelet_uuid: Uuid = match self.slicelet_uuid {
            Some(uuid) => uuid,
            None => {
                let pod_uid: String = env::var("POD_UID").map_err(|_| {
                    Status::invalid_argument(
                        "Unable to determine Slicelet UUID. You must explicitly call \
                         set_slicelet_uuid if the POD_UID environment variable is unset.",
                    )
                })?;
                Uuid::try_parse(&pod_uid).map_err(|e| {
                    Status::invalid_argument(format!("POD_UID {pod_uid} is not a valid UUID: {e}"))
                })?
            }
        };

        let slicelet_kubernetes_namespace: String = match self.slicelet_kubernetes_namespace {
            Some(namespace) => namespace,
            None => env::var("NAMESPACE").map_err(|_| {
                Status::invalid_argument(
                    "Unable to determine Kubernetes namespace. You must explicitly call \
                     set_slicelet_kubernetes_namespace if the NAMESPACE environment variable is \
                     unset.",
                )
            })?,
        };

        let subscriber_debug_name: String =
            SliceletImpl::get_debug_name(&fully_qualified_target_if_needed, &slicelet_hostname);
        let target_metric_labels =
            TargetMetricLabels::from_target(&fully_qualified_target_if_needed);
        let slicekeyhandles_created_counter =
            DICER_SLICELET_SLICEKEYHANDLES_CREATED_TOTAL.get_or_create_owned(&target_metric_labels);
        let slicekeyhandles_outstanding_gauge =
            DICER_SLICELET_SLICEKEYHANDLES_OUTSTANDING.get_or_create_owned(&target_metric_labels);

        let load_distribution_reporting_enabled: bool = self.feature_rollout_flag.is_enabled(
            SLICELET_LOAD_DISTRIBUTION_REPORT_FLAG_NAME,
            &fully_qualified_target_if_needed,
        );
        let load_distribution_cdf_point_budget: usize = if load_distribution_reporting_enabled {
            LOAD_DISTRIBUTION_CDF_POINT_BUDGET_PER_SLICELET
        } else {
            0
        };
        let load_accumulator: Arc<SliceletMetricsAccumulator> =
            Arc::new(SliceletMetricsAccumulator::new(
                system_clock(),
                fully_qualified_target_if_needed.clone(),
                load_distribution_cdf_point_budget,
                self.load_distribution_max_key_length_bytes,
            )?);
        let key_cardinality_estimator =
            Arc::new(SliceletKeyCardinalityEstimator::new(system_clock()));

        // Validate assigner configuration from builder.
        if self.assigner_host.is_empty() {
            return Err(Status::invalid_argument(format!(
                "{} not configured",
                DICER_ASSIGNER_HOST.name()
            )));
        }
        if self.assigner_port == 0 {
            return Err(Status::invalid_argument(format!(
                "{} not configured",
                DICER_ASSIGNER_RPC_PORT.name()
            )));
        }

        let logger = PrefixLogger::new("Slicelet", subscriber_debug_name.as_str());

        // Determine the Slicelet's alternative target, combining the name of its target with the
        // app instance from its App Identifier. This field is being used to migrate all existing
        // KubernetesTargets to AppTargets. As a first step, a Slicelet sends what its AppTarget
        // would be based on its App Identifier. Once the target is populating a consistent value
        // for this field, the Assigner will use the alternative target as the canonical identifier
        // instead of the target. Eventually, all client-side callsites will be updated to use
        // AppTarget and the alternative target will be removed.
        // TODO(<internal bug>): Remove the alternative target once all client-side callsites use AppTarget.
        let alternative_app_target_opt: Option<AppTarget> = match DicerAppIdentifier::get_from_env()
        {
            Ok(Some(app_identifier)) => {
                match new_app_target(
                    fully_qualified_target_if_needed.name(),
                    app_identifier.instance_id(),
                ) {
                    Ok(target) => match target_variant(&target) {
                        TargetVariant::App(app_target) => Some(app_target.clone()),
                        TargetVariant::Kubernetes(_) => {
                            return Err(Status::internal(format!(
                                "new_app_target must return an AppTarget, but got: {target:?}"
                            )));
                        }
                    },
                    Err(e) => {
                        prefix_warn!(
                            logger,
                            "Failed to populate alternativeTarget from App Identifier: {e}."
                        );
                        None
                    }
                }
            }
            Ok(None) => {
                prefix_warn!(
                    logger,
                    "No App Identifier available, so an alternativeTarget could not be populated."
                );
                None
            }
            Err(e) => {
                prefix_warn!(
                    logger,
                    "Failed to populate alternativeTarget from App Identifier: {e}."
                );
                None
            }
        };

        let slice_lookup_config: SliceLookupConfig = SliceLookupConfigBuilder::new(
            ClientType::Slicelet,
            fully_qualified_target_if_needed.clone(),
        )
        .with_client_id(Some(slicelet_uuid))
        // TODO(<internal bug>): Use client-side feature flag to gradually rollout Rust client-side rate
        // limiting.
        .with_enable_rate_limiting(self.enable_rate_limiting)
        .with_watch_rpc_timeout(self.watch_rpc_timeout)?
        .with_alternative_target(alternative_app_target_opt)
        .build();
        let client_config: InternalClientConfig = InternalClientConfig::new(
            slice_lookup_config,
            subscriber_debug_name,
            WatchAddress::from_host_port(
                self.assigner_host,
                self.assigner_port,
                self.client_tls_options.is_some(),
            ),
            self.client_tls_options.clone(),
            self.watch_from_data_plane,
            DEFAULT_WATCH_STUB_CACHE_TIME,
            /* source_ip= */ None,
        );

        let state: Arc<Mutex<SliceletState>> = Arc::new(Mutex::new(SliceletState {
            state_enum: StateEnum::Init,
            squid: None,
            watch_server: None,
        }));

        let subscriber_data_source = Arc::new(SliceletSubscriberDataSource {
            state: Arc::clone(&state),
            load_accumulator: Arc::clone(&load_accumulator),
            key_cardinality_estimator: Arc::clone(&key_cardinality_estimator),
            readiness_provider,
            slicelet_kubernetes_namespace: slicelet_kubernetes_namespace.clone(),
            target: fully_qualified_target_if_needed.clone(),
            logger: logger.clone(),
        });
        let subscriber_data_source_for_lookup: Arc<dyn SubscriberDataSource> =
            subscriber_data_source.clone();
        let lookup = Arc::new(SliceLookup::new(client_config, subscriber_data_source_for_lookup)?);

        Ok(SliceletImpl {
            inner: Arc::new(SliceletInner {
                state,
                slicekeyhandles_created_counter,
                slicekeyhandles_outstanding_gauge,
                slicelet_hostname,
                slicelet_uuid,
                load_accumulator,
                key_cardinality_estimator,
                lookup,
                target: fully_qualified_target_if_needed,
                server_tls_options: self.server_tls_options,
                slicelet_rpc_port: self.slicelet_rpc_port,
                logger,
            }),
        })
    }
}

/// Test-only extensions for configuring [`SliceletBuilderImpl`].
impl SliceletBuilderImpl {
    /// Overrides the Assigner host and port that otherwise come from the
    /// `databricks.dicer.assigner.host` and `databricks.dicer.assigner.rpc.port` static flags.
    /// Only tests should call this. See `SliceletBuilderForTest::with_test_assigner`.
    pub fn with_test_assigner(mut self, host: String, port: u16) -> Self {
        self.assigner_host = host;
        self.assigner_port = port;
        self
    }

    /// See `SliceletBuilderForTest::with_test_assigner_dbns_address`.
    pub fn with_test_assigner_dbns_address(mut self, dbns_address: String) -> Self {
        self.assigner_host = dbns_address;
        self
    }

    /// Overrides the watch settings that otherwise come from the
    /// `databricks.dicer.client.watchFromDataPlane` and `databricks.dicer.slicelet.rpc.port` static
    /// flags. Only tests should call this. See `SliceletBuilderForTest::with_test_watch_config`.
    pub fn with_test_watch_config(mut self, from_data_plane: bool, rpc_port: u16) -> Self {
        self.watch_from_data_plane = from_data_plane;
        self.slicelet_rpc_port = rpc_port;
        self
    }

    /// Overrides readiness for tests. The provider must not block.
    pub fn with_readiness_provider(mut self, provider: ReadinessProvider) -> Self {
        self.readiness_provider = Some(provider);
        self
    }

    /// See `SliceletBuilder::with_test_whereami`.
    pub fn with_test_whereami(mut self, whereami: &'static WhereAmI) -> Self {
        self.test_whereami_opt = Some(whereami);
        self
    }

    /// Allows the build to succeed even if a Slicelet already exists in this process. By default
    /// only one Slicelet may exist per process. Only tests should call this.
    pub fn allow_multiple_instances(mut self) -> Self {
        self.allow_multiple_instances = true;
        self
    }

    /// Test-only: the TLS identity the built Slicelet would dial the Assigner with.
    pub fn assigner_tls_options_for_test(&self) -> Option<&TlsOptions> {
        self.client_tls_options.as_ref()
    }

    /// Test-only: the TLS identity the built Slicelet would serve its watch server with.
    pub fn watch_server_tls_options_for_test(&self) -> Option<&TlsOptions> {
        self.server_tls_options.as_ref()
    }
}

/// Resets the [`DicerClientFeatureRolloutFlag`] in the Slicelet builder to a test instance with
/// feature enablement rules injected.
///
/// This is a free-standing function rather than a method on [`SliceletBuilderImpl`], so that it
/// is not forwarded by `SliceletBuilder` and stays out of customers' reach. Only test code should
/// call it.
pub fn set_dicer_client_feature_rollout_flag_for_test(
    mut builder: SliceletBuilderImpl,
    test_flag: impl DicerClientFeatureRolloutFlag + 'static,
) -> SliceletBuilderImpl {
    builder.feature_rollout_flag = Box::new(test_flag);
    builder
}
