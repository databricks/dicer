use std::env;
use std::fmt::{self, Debug, Formatter};
use std::net::IpAddr;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard};
use std::time::Duration;

use tonic::Status;
use caching_rust_util::caching_error_code::RUST_DICER_CLIENT_FEATURE_ROLLOUT_CONFIG_INVALID;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::watch_cell::Watcher;
use caching_rust_util::{prefix_degraded_alert, prefix_info, prefix_warn};
use common_conf_rust_static_flag::static_flag;
use common_conf_rust_whereami::{WhereAmI, WhereAmIExt};
use dicer_rust_client_feature_rollouts::{
    AllDisabledFlag,
    DicerClientFeatureRolloutFlag,
    DicerClientFeatureRolloutFlagImpl,
    CLERK_CACHING_FLAG_NAME,
    CLERK_WATCH_RATE_LIMITING_FLAG_NAME,
};
use dicer_rust_common::{
    record_build_info,
    Assignment,
    AssignmentCellValue,
    ClerkAssignmentCellValue,
    ClientType,
    Generation,
    SubscriberData,
};
use dicer_rust_external_types::target::{
    get_target_cluster,
    new_kubernetes_target,
    target_variant,
    AppTarget,
    TargetVariant,
};
use dicer_rust_external_types::{ResourceAddress, SliceKey, Target};
use raf_tls::TlsOptions;
use uuid::Uuid;

use crate::client_slicez::CLIENT_SLICEZ;
use crate::ports::SLICELET_ASSIGNMENT_SERVER_PORT;
use crate::{
    record_client_uuid_status,
    ClerkMetrics,
    ClientUuidStatus,
    InternalClientConfig,
    ResourceRouter,
    RetryTokenImpl,
    SliceLookup,
    SliceLookupCache,
    SliceLookupConfig,
    SliceLookupConfigBuilder,
    SubscriberDataSource,
    WatchAddress,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};

/// The default lifetime for cached stubs.
const STUB_CACHE_LIFETIME: Duration = Duration::from_hours(1);

static_flag!(
    DICER_SLICELET_RPC_PORT,
    "databricks.dicer.slicelet.rpc.port",
    u16,
    SLICELET_ASSIGNMENT_SERVER_PORT,
    "The port on which Slicelets listen for assignment watch RPCs from Clerks"
);

static_flag!(
    CLIENT_BRANCH_NAME,
    "databricks.branch.name",
    String,
    "".to_string(),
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

/// SliceLookup instances which may be reused across Clerk instances. This is a defensive measure
/// to protect backend services against misconfigured clients which create too many Clerk
/// instances. Without this cache, a client may create an unbounded number of Clerks (and thus
/// SliceLookups), each of which perform their own assignment sync in the background. Eventually,
/// this may be enough to overload the backend.
///
/// Note that we cache SliceLookups instead of ClerkImpls due to the lack of a meaningful
/// equivalence relation for the Clerk's stub factory; most stub factories are created using
/// anonymous functions, so reference equality would be too strict to ever catch a misbehaving
/// client. See [`SliceLookupCache`] for more details.
static LOOKUP_CACHE: LazyLock<SliceLookupCache> = LazyLock::new(SliceLookupCache::new);

/// The next Clerk number to use in [`get_debug_name`].
static NEXT_CLERK_NUM: Mutex<i32> = Mutex::new(0);

/// Internal implementation of the Clerk.
pub struct ClerkImpl<S> {
    /// Sends heartbeats to the Slicelet in the background and tracks the latest assignment.
    lookup: Arc<SliceLookup<ClerkAssignmentCellValue>>,

    /// Routes keys to stubs using the assignment.
    resource_router: ResourceRouter<S>,

    /// An identifier for the Clerk for debugging purposes.
    debug_name: String,

    /// Memoized Prometheus metrics for this Clerk's target.
    clerk_metrics: ClerkMetrics,
}

impl<S> ClerkImpl<S>
where
    S: Clone + Send + Sync + 'static,
{
    /// See `get_stub_for_key` in `clerk.rs`.
    pub fn get_stub_for_key(&self, key: &SliceKey) -> anyhow::Result<Option<S>> {
        self.clerk_metrics
            .increment_get_stub_for_key_call_count_without_secondary_key();
        self.resource_router.get_stub_for_key(key)
    }

    /// See `get_all_stubs_for_key` in `clerk.rs`.
    pub fn get_all_stubs_for_key(&self, key: &SliceKey) -> anyhow::Result<Vec<S>> {
        self.resource_router.get_all_stubs_for_key(key)
    }

    /// Two-level sharding variant of [`Self::get_stub_for_key`]. See
    /// `get_stub_for_key_two_level` in the two-level sharding friend crate.
    pub fn get_stub_for_key_two_level(
        &self,
        primary_key: &SliceKey,
        secondary_key: &SliceKey,
    ) -> anyhow::Result<Option<S>> {
        self.clerk_metrics
            .increment_get_stub_for_key_call_count_with_secondary_key();
        self.resource_router
            .get_stub_for_key_two_level(primary_key, secondary_key)
    }

    /// Returns a stub from either the slice's assigned resources or its fallback resource, given
    /// the state of the [`RetryTokenImpl`]. On each call it picks a random unpicked assigned
    /// resource and updates the returned [`RetryTokenImpl`] so that future calls with the same token
    /// avoid picking the same resource.
    ///
    /// Once all assigned resources have been picked, it returns the fallback resource (if any).
    /// Once the assigned resources and the fallback resource have been picked, it returns a random
    /// assigned resource.
    ///
    /// A slice's fallback resource is a resource that is unassigned to the slice, chosen
    /// deterministically per slice so that all Clerks fall back to the same resource.
    ///
    /// Returns `None` when the Clerk has no assignment.
    ///
    /// The following example shows how `get_next_stub_for_key` behaves across successive calls. It
    /// assumes the requested key is assigned to [Pod1, Pod2, Pod3], the slice's fallback resource
    /// is Pod4, and the assignment does not change between calls. If the first call picks Pod1:
    ///
    /// 1. The first call returns Pod1.
    /// 2. The second call returns a random pick from [Pod2, Pod3].
    /// 3. The third call returns the remaining unpicked assigned resource (Pod2 or Pod3).
    /// 4. The fourth call returns Pod4, the fallback resource.
    /// 5. The rest of the calls (>= 5) always return a random pick from [Pod1, Pod2, Pod3].
    ///
    /// # Returns
    ///
    /// * `Ok(Some((stub, token)))` - The next stub to try and the retry token to pass to the next
    ///   call.
    /// * `Ok(None)` - The Clerk has no assignment.
    /// * `Err(e)` - The stub factory failed to create a stub, or no eligible resource could be
    ///   selected.
    pub fn get_next_stub_for_key(
        &self,
        key: &SliceKey,
        retry_token_opt: Option<RetryTokenImpl>,
    ) -> anyhow::Result<Option<(S, RetryTokenImpl)>> {
        self.resource_router
            .get_next_stub_for_key(key, retry_token_opt, &self.clerk_metrics)
    }

    /// See `ready` in `clerk.rs`.
    pub async fn ready(&self) -> Result<(), Status> {
        self.lookup
            .assignment_watcher()
            .changed_since(Generation::EMPTY)
            .await
            .map_err(|err| {
                Status::internal(format!("Clerk failed to wait for initial assignment: {}", err))
            })
    }
}

impl<S> ClerkImpl<S> {
    /// Test-only: returns the latest generation of the assignment known to this Clerk.
    pub fn latest_generation_for_test(&self) -> Option<Generation> {
        self.lookup
            .assignment_watcher()
            .get()
            .assignment_opt()
            .map(|assignment| assignment.generation())
    }

    /// Test-only: checks the invariants of the precomputed two-level sharding state for the
    /// latest assignment known to this Clerk. Passes trivially when no assignment has been
    /// received yet.
    ///
    /// Returns an `INTERNAL` status if an invariant is violated.
    pub fn check_invariants_for_test(&self) -> Result<(), Status> {
        self.lookup
            .assignment_watcher()
            .get()
            .check_invariants_for_test()
    }
}

/// Builder for constructing a [`ClerkImpl`].
pub struct ClerkImplBuilder {
    target: Target,
    slicelet_hostname: String,
    tls_options: Option<TlsOptions>,

    // Allow overriding the port for watch RPCs.
    slicelet_port_override: Option<u16>,

    // Overrides the client's watch-request rate-limiting policy. `Some(true)` forces rate limiting
    // on; `Some(false)` forces it off. `None` does not override the rate-limiting policy.
    enable_rate_limiting_override: Option<bool>,

    // Allow setting watch_from_data_plane flag for data plane direct clerks.
    watch_from_data_plane: bool,

    /// Alternative AppTarget identity used during target migration.
    alternative_target_opt: Option<AppTarget>,

    /// Identifies the factory that created this Clerk in metrics.
    factory_context: &'static str,

    /// Whether this Clerk may reuse a cached [`SliceLookup`]. MultiClerk disables this so each
    /// child owns an independent lookup, even after the caching rollout is complete.
    /// During rollout, the target must also be enabled by the client feature rollout flag.
    reuse_lookups: bool,

    // Local (source) address to bind this Clerk's watch connection to, so it egresses through the
    // interface owning that address. `None` (the default) leaves the source address to the kernel.
    source_ip: Option<IpAddr>,

    // The [`DicerClientFeatureRolloutFlag`] instance used to control whether various features are
    // enabled for the Clerk. Boxed as `dyn` so that tests can inject their own
    // [`DicerClientFeatureRolloutFlag`]s.
    feature_rollout_flag: Box<dyn DicerClientFeatureRolloutFlag>,
}

impl ClerkImplBuilder {
    pub fn new(target: Target, tls_options: Option<TlsOptions>, slicelet_hostname: String) -> Self {
        let feature_rollout_flag: Box<dyn DicerClientFeatureRolloutFlag> =
            DicerClientFeatureRolloutFlagImpl::create().unwrap_or_else(|status: Status| {
                let logger = PrefixLogger::new("Clerk", target.to_string());
                prefix_degraded_alert!(
                    logger,
                    RUST_DICER_CLIENT_FEATURE_ROLLOUT_CONFIG_INVALID,
                    "Feature rollout config cannot be loaded ({}), disabling all feature rollout \
                     flags",
                    status.message(),
                );
                Box::new(AllDisabledFlag)
            });
        Self {
            target,
            slicelet_hostname,
            tls_options,
            slicelet_port_override: None,
            enable_rate_limiting_override: *DICER_ENABLE_RATE_LIMITING_OVERRIDE.get(),
            watch_from_data_plane: false,
            alternative_target_opt: None,
            factory_context: "clerk",
            reuse_lookups: true,
            source_ip: None,
            feature_rollout_flag,
        }
    }

    /// Builds a [`ClerkImpl`] with the given stub factory.
    pub fn build<S>(
        self,
        stub_factory: impl Fn(&ResourceAddress) -> anyhow::Result<S> + Send + Sync + 'static,
    ) -> Result<ClerkImpl<S>, Status>
    where
        S: Clone + Send + Sync + 'static,
    {
        let target_best_effort_fully_qualified: Target =
            try_insert_inferred_target_cluster(self.target);
        let reuse_lookups: bool = self.reuse_lookups
            && self
                .feature_rollout_flag
                .is_enabled(CLERK_CACHING_FLAG_NAME, &target_best_effort_fully_qualified);
        let subscriber_debug_name: String = get_debug_name(&target_best_effort_fully_qualified);
        let logger = PrefixLogger::new("Clerk", subscriber_debug_name.as_str());

        let port: u16 = match self.slicelet_port_override {
            Some(override_port) => override_port,
            None => {
                let configured_port: u16 = *DICER_SLICELET_RPC_PORT.get();
                if configured_port == 0 {
                    return Err(Status::invalid_argument(format!(
                        "{} not configured",
                        DICER_SLICELET_RPC_PORT.name()
                    )));
                }
                configured_port
            }
        };

        let watch_address =
            WatchAddress::from_host_port(self.slicelet_hostname, port, self.tls_options.is_some());

        // Resolve client UUID from POD_UID env var.
        // TODO(<internal bug>): Make required once all deployments set POD_UID env variable.
        let (client_id_opt, uuid_status): (Option<Uuid>, ClientUuidStatus) =
            match env::var("POD_UID").ok() {
                Some(pod_uid) => match Uuid::try_parse(&pod_uid) {
                    Ok(uuid) => (Some(uuid), ClientUuidStatus::Valid),
                    Err(_) => {
                        prefix_warn!(logger, "Malformed POD_UID: {}", pod_uid);
                        (None, ClientUuidStatus::Malformed)
                    }
                },
                None => (None, ClientUuidStatus::Missing),
            };
        record_client_uuid_status(
            &target_best_effort_fully_qualified,
            ClientType::Clerk,
            uuid_status,
        );

        // The conf override, when set, takes precedence over the rollout flag, so that a service
        // can force rate limiting on or off regardless of the rollout.
        let enable_rate_limiting: bool = match self.enable_rate_limiting_override {
            Some(enabled) => enabled,
            None => self.feature_rollout_flag.is_enabled(
                CLERK_WATCH_RATE_LIMITING_FLAG_NAME,
                &target_best_effort_fully_qualified,
            ),
        };

        let slice_lookup_config: SliceLookupConfig = SliceLookupConfigBuilder::new(
            ClientType::Clerk,
            target_best_effort_fully_qualified.clone(),
        )
        .with_alternative_target(self.alternative_target_opt)
        .with_client_id(client_id_opt)
        .with_enable_rate_limiting(enable_rate_limiting)
        .build();

        let client_config: InternalClientConfig = InternalClientConfig::new(
            slice_lookup_config,
            subscriber_debug_name.clone(),
            watch_address.clone(),
            self.tls_options.clone(),
            self.watch_from_data_plane,
            DEFAULT_WATCH_STUB_CACHE_TIME,
            self.source_ip,
        );

        let lookup_factory = || -> Result<Arc<SliceLookup<ClerkAssignmentCellValue>>, Status> {
            let lookup: Arc<SliceLookup<ClerkAssignmentCellValue>> = Arc::new(SliceLookup::new(
                client_config.clone(),
                Arc::new(ClerkSubscriberDataSource),
            )?);

            // Start the lookup with an assignment cell value factory.
            lookup.start(|assignment: Assignment| ClerkAssignmentCellValue::new(assignment))?;

            // Register the lookup with the global ClientSlicez instance.
            CLIENT_SLICEZ.register(lookup.clone());

            Ok(lookup)
        };

        // Note: `lookup` is already started and registered with the global ClientSlicez instance.
        let lookup: Arc<SliceLookup<ClerkAssignmentCellValue>> = if reuse_lookups {
            // Important things to note when we get a "cache hit".
            // 1. A hit generally indicates an error by the caller, as they should be creating
            //    Clerks once per target and reusing them.
            // 2. The `subscriber_debug_name` used by the lookup will not be the same as the one
            //    used for this ClerkImpl, creating some mismatches in the logs and z-pages.
            LOOKUP_CACHE.get_or_else_create(&client_config, lookup_factory)?
        } else {
            lookup_factory()?
        };

        // Create the resource router with the assignment watcher and stub factory.
        let resource_router: ResourceRouter<S> = ResourceRouter::new(
            lookup.assignment_watcher().clone(),
            Box::new(stub_factory),
            STUB_CACHE_LIFETIME,
        );

        // Record build info metrics for the Clerk.
        record_build_info(
            &target_best_effort_fully_qualified,
            ClientType::Clerk,
            CLIENT_BRANCH_NAME.get(),
        );

        // Spawn a task that logs when the initial assignment is received to help debugging.
        {
            let watcher: Watcher<ClerkAssignmentCellValue> = lookup.assignment_watcher().clone();
            let logger_for_task: PrefixLogger = logger.clone();
            tokio::spawn(async move {
                match watcher.changed_since(Generation::EMPTY).await {
                    Ok(()) => {
                        let generation: Generation = watcher.get().version();
                        prefix_info!(
                            logger_for_task,
                            "Initial clerk assignment received: {:?}",
                            generation
                        );
                    }
                    Err(_) => {
                        prefix_warn!(
                            logger_for_task,
                            "Clerk dropped before receiving initial assignment."
                        );
                    }
                }
            });
        }

        // Memoize Prometheus metric children for this Clerk's target and factory.
        let clerk_metrics: ClerkMetrics =
            ClerkMetrics::new(&target_best_effort_fully_qualified, self.factory_context);
        clerk_metrics.increment_clerk_created_count();

        prefix_info!(logger, "Starting Clerk, awaiting assignment from {}", watch_address);
        Ok(ClerkImpl {
            lookup,
            resource_router,
            debug_name: subscriber_debug_name,
            clerk_metrics,
        })
    }

    /// Prevents this Clerk from sharing a lookup, regardless of the rollout flag.
    pub fn disable_reuse_lookups(&mut self) {
        self.reuse_lookups = false;
    }

    /// Overrides the Slicelet watch server port used by this builder.
    pub fn set_slicelet_port_override(&mut self, port: u16) {
        self.slicelet_port_override = Some(port);
    }

    /// Configures whether this Clerk runs in the data plane and watches assignments from the
    /// Dicer Assigner running in the region's general cluster.
    pub fn set_watch_from_data_plane(&mut self, watch_from_data_plane: bool) {
        self.watch_from_data_plane = watch_from_data_plane;
    }

    /// Configures a direct Assigner watch, including its migration identity and metrics context.
    pub fn configure_direct_clerk(
        &mut self,
        watch_from_data_plane: bool,
        alternative_target_opt: Option<AppTarget>,
    ) {
        self.watch_from_data_plane = watch_from_data_plane;
        self.alternative_target_opt = alternative_target_opt;
        self.factory_context = "dataPlaneDirectClerk";
    }

    /// Binds this Clerk's watch connection to `source_ip` as its local (source) address, so the
    /// watch egresses through the interface owning that address rather than the default route's.
    ///
    /// `source_ip` is part of the [`crate::WatchStubManagerConfig`] half of the
    /// [`SliceLookupCache`] key, so a Clerk that binds a source address never shares a
    /// [`SliceLookup`] (and therefore a connection) with one that does not, or with one bound to a
    /// different address.
    pub fn set_source_ip(&mut self, source_ip: IpAddr) {
        self.source_ip = Some(source_ip);
    }
}

/// Resets the [`DicerClientFeatureRolloutFlag`] in the Clerk builder to a test instance with
/// feature enablement rules injected.
///
/// This is a free-standing function rather than a method on [`ClerkImplBuilder`], so that it stays
/// out of the builder's API. Only test code should call it.
pub fn set_clerk_feature_rollout_flag_for_test(
    builder: &mut ClerkImplBuilder,
    test_flag: impl DicerClientFeatureRolloutFlag + 'static,
) {
    builder.feature_rollout_flag = Box::new(test_flag);
}

/// Provides the subscriber data to be included in the watch requests for Clerks.
struct ClerkSubscriberDataSource;

impl SubscriberDataSource for ClerkSubscriberDataSource {
    fn snapshot(&self) -> Option<SubscriberData> {
        Some(SubscriberData::Clerk)
    }
}

/// Given a Clerk target, returns a unique name that is useful for debugging.
///
/// The format is `C{num}-{target}-{pod_ip}` if POD_IP environment variable is available,
/// otherwise the format is `C{num}-{target}`.
fn get_debug_name(target: &Target) -> String {
    let num: i32 = {
        let mut next_clerk_num: MutexGuard<i32> =
            NEXT_CLERK_NUM.lock().expect("NEXT_CLERK_NUM lock poisoned");
        let num: i32 = *next_clerk_num;
        *next_clerk_num = num.wrapping_add(1);
        num
    };
    match env::var("POD_IP") {
        Ok(pod_ip) if !pod_ip.is_empty() => {
            format!("C{num}-{target:?}-{pod_ip}")
        }
        _ => {
            format!("C{num}-{target:?}")
        }
    }
}

/// - If the `target` is not a Kubernetes target, returns it untouched.
/// - If the `target` is not qualified with a cluster URI, queries the WhereAmI environment
///   variable and returns a qualified Target by overriding `target` with the local cluster URI
/// - If `target` is already qualified with a cluster URI, returns it untouched.
/// - If `target` is unqualified but the location is unavailable, still returns the unqualified
///   Target and lets the caller proceed as we don't want to take a hard dependency on WhereAmI
///   yet.
fn try_insert_inferred_target_cluster(target: Target) -> Target {
    match target_variant(&target) {
        TargetVariant::Kubernetes(_) => match get_target_cluster(&target) {
            Some(_) => target,
            None => {
                let cluster_uri: Option<String> = WhereAmI::get_ref()
                    .ok()
                    .and_then(|whereami| whereami.kubernetes_location.as_ref())
                    .and_then(|kl| kl.kubernetes_cluster_uri.clone());
                match cluster_uri {
                    Some(cluster_uri) => {
                        new_kubernetes_target(cluster_uri, target.name()).unwrap_or(target)
                    }
                    None => target,
                }
            }
        },

        // App targets are always fully qualified by `instance_id`.
        TargetVariant::App(_) => target,
    }
}

impl<S> Debug for ClerkImpl<S> {
    fn fmt(&self, f: &mut Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.debug_name)
    }
}
