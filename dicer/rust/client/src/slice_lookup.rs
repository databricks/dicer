use std::collections::{BTreeMap, HashMap};
use std::str::FromStr;
use std::sync::Arc;
use std::time::{Duration, SystemTime};

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use prost::Message;
use tonic::metadata::{Ascii, MetadataMap, MetadataValue};
use tonic::transport::Uri;
use tonic::{Code, Request, Response, Status};
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::watch_cell::{Ref, WatchCell, Watcher};
use caching_rust_util::{
    caching_error_code,
    prefix_degraded_alert,
    prefix_info,
    prefix_warn,
    system_clock,
};
use caching_rust_util_state_machine::{EventHandler, StateMachineDriver};
use dicer_common_proto_common_proto::dicer::assignment_service_client::AssignmentServiceClient;
use dicer_common_proto_common_proto::dicer::assignment_service_server::AssignmentService;
use dicer_common_proto_common_proto::dicer::{ClientRequestP, ClientResponseP};
use dicer_rust_common::{
    AssignerServiceInfo,
    Assignment,
    AssignmentCellValue,
    ClerkSubscriberSlicezData,
    ClientRequest,
    ClientResponse,
    ClientType,
    Generation,
    HandlerLocation,
    SliceletSubscriberSlicezData,
    SubscriberData,
    SubscriberHandler,
    TargetMetricLabels,
    HEADER_DICER_INTERNAL_CLIENT_ID,
    HEADER_DICER_INTERNAL_TARGET_CLUSTER_URI,
    HEADER_DICER_INTERNAL_TARGET_INSTANCE_ID,
    HEADER_DICER_INTERNAL_TARGET_NAME,
    LATEST_VERSION,
};
use dicer_rust_external_types::target::{get_instance_id, get_target_cluster};
use dicer_rust_external_types::{Slice, SliceKey, Target};
use dicer_rust_friend::Squid;
use raf_client::GrpcChannel;

use crate::assignment_sync_state_machine::{
    AssignmentSyncStateMachine,
    DriverAction,
    Event,
    ReadFailure,
    ReadSuccess,
    SendRequestData,
};
use crate::client_metrics::{
    update_on_new_assignment,
    SliceLookupMetricLabels,
    WatchRequestMetricLabels,
    DICER_ASSIGNMENT_PROPAGATION_LATENCY_MS,
    DICER_CLIENT_NUM_SLICE_LOOKUPS_TOTAL,
    DICER_CLIENT_REQUEST_PROTO_SIZE_BYTES_HISTOGRAM,
    DICER_CLIENT_WATCH_REQUESTS,
};
use crate::client_slicez::{ClientTargetSlicezData, ClientTargetSlicezDataExporter};
use crate::internal_client_config::InternalClientConfig;
use crate::slice_lookup_config::{SliceLookupConfig, DEADLINE_BUFFER};
use crate::watch_stub_manager::WatchStubManager;
use crate::watch_stub_manager_config::WatchStubManagerConfig;
use crate::WatchAddress;

/// The header that can be attached to a request to specify the hostname and port of the target pod
/// to route it to. Only works for N/S traffic traveling through S2S Proxy.
///
/// If the header does not denote a valid backend pod, the request will be routed to an arbitrary
/// backend pod.
///
/// This header name must be written with only lowercase letters, as that's required by
/// `MetadataKey`. Otherwise, our `MetadataMap.insert` call below will panic.
const UPSTREAM_HOST_PORT_HEADER: &str = "x-databricks-upstream-host-port";

/// Supplies point-in-time local subscriber data for watch requests.
pub trait SubscriberDataSource: Send + Sync {
    /// Returns the current subscriber data.
    ///
    /// # Contract
    ///
    /// After [`SliceLookup::start`] succeeds, implementations should return `Some` until the
    /// owning lookup is dropped.
    fn snapshot(&self) -> Option<SubscriberData>;
}

/// An abstraction that syncs assignments with an upstream server and exposes
/// the latest known assignment. For a Slicelet, the upstream server is the
/// Assigner, and the messages exchanged also act as heartbeats so that the
/// Assigner knows the Slicelet is still alive, and load reports, so the
/// Assigner can load balance its assignments. For a Clerk, the upstream server
/// is usually the Slicelet (in some rare cases, the Assigner), and the messages
/// are used purely for assignment sync. Additional data conveyed to the
/// upstream server is supplied via a [`SubscriberDataSource`].
///
/// To facilitate these different use cases, the `SliceLookup` is parameterized
/// by the assignment cell value type, which is augmented with additional state
/// that is specific to the client type. A `assignment_cell_value_factory`
/// function is provided to enrich the assignment value as needed. For example,
/// the `SliceletAssignmentCellValue` type is augmented with the information
/// about Slices assigned to the current Slicelet.
pub struct SliceLookup<A: AssignmentCellValue> {
    /// The lookup configuration parameters used by the Clerk/Slicelet.
    slice_lookup_config: SliceLookupConfig,

    /// The debug name of the Clerk/Slicelet, shown in logs.
    subscriber_debug_name: String,

    /// The manager supplying the stubs the lookup watches through, or the config of the dedicated
    /// manager the lookup builds for itself.
    // The lookup builds a dedicated manager in `SliceLookup::start`, not in the constructor:
    // building one creates a gRPC channel, which panics outside a Tokio runtime. Building it there
    // also surfaces a failure as an `Err` from `start`.
    watch_stub_manager_source: WatchStubManagerSource,

    /// A watch cell storing the latest known assignment.
    assignment_cell: WatchCell<A>,

    /// Assignment sync state machine driver.
    driver: StateMachineDriver<AssignmentSyncStateMachine>,

    /// Provides the subscriber data to be included in the watch requests.
    subscriber_data_source: Arc<dyn SubscriberDataSource>,

    /// The handler that receives the watch calls from remote clients.
    handler: Arc<SubscriberHandler>,

    /// Logger prefixed with the subscriber debug name.
    logger: PrefixLogger,
}

impl<A: AssignmentCellValue> SliceLookup<A> {
    /// Creates a `SliceLookup` that watches through its own dedicated [`WatchStubManager`], built
    /// from `config`'s [`crate::WatchStubManagerConfig`] when [`SliceLookup::start`] is called.
    ///
    /// You MUST call [`SliceLookup::start`] before calling any other methods.
    ///
    /// See [`SliceLookup::new_with_watch_stub_manager`] for details on the other parameters.
    ///
    /// # Arguments
    ///
    /// * `config` - The internal configuration parameters used by the Clerk/Slicelet.
    ///
    /// Currently always returns `Ok`. RAF validates the watch target and discovery configuration
    /// in [`SliceLookup::start`].
    pub fn new(
        config: InternalClientConfig,
        subscriber_data_source: Arc<dyn SubscriberDataSource>,
    ) -> Result<SliceLookup<A>, Status> {
        let slice_lookup_config: SliceLookupConfig = config.slice_lookup_config().clone();
        let watch_stub_manager_config: WatchStubManagerConfig =
            config.watch_stub_manager_config().clone();
        Self::new_internal(
            slice_lookup_config,
            config.subscriber_debug_name,
            subscriber_data_source,
            WatchStubManagerSource::Dedicated(watch_stub_manager_config),
        )
    }

    /// Creates a `SliceLookup` that watches through `watch_stub_manager`. Passing one
    /// [`WatchStubManager`] to several lookups makes all of them watch over its connections instead
    /// of each opening its own.
    ///
    /// You MUST call [`SliceLookup::start`] before calling any other methods.
    ///
    /// # Arguments
    ///
    /// * `slice_lookup_config` - The lookup configuration parameters used by the Clerk/Slicelet.
    /// * `subscriber_debug_name` - The debug name of the Clerk/Slicelet, shown in logs.
    /// * `subscriber_data_source` - Source of local subscriber data included in watch requests.
    /// * `watch_stub_manager` - Supplies the stubs the lookup watches through. Which connection is
    ///   watched is therefore governed by the manager's own [`crate::WatchStubManagerConfig`].
    ///
    /// Currently always returns `Ok`.
    pub fn new_with_watch_stub_manager(
        slice_lookup_config: SliceLookupConfig,
        subscriber_debug_name: String,
        subscriber_data_source: Arc<dyn SubscriberDataSource>,
        watch_stub_manager: WatchStubManager,
    ) -> Result<SliceLookup<A>, Status> {
        Self::new_internal(
            slice_lookup_config,
            subscriber_debug_name,
            subscriber_data_source,
            WatchStubManagerSource::Supplied(watch_stub_manager),
        )
    }

    /// Creates a `SliceLookup` that watches through the manager `watch_stub_manager_source`
    /// supplies, or through a dedicated one it describes, built in [`SliceLookup::start`].
    fn new_internal(
        slice_lookup_config: SliceLookupConfig,
        subscriber_debug_name: String,
        subscriber_data_source: Arc<dyn SubscriberDataSource>,
        watch_stub_manager_source: WatchStubManagerSource,
    ) -> Result<SliceLookup<A>, Status> {
        // Report the address of the manager the lookup watches through. A dedicated manager is
        // built in `start` from the config `watch_stub_manager_source` holds.
        let default_watch_address: WatchAddress = match &watch_stub_manager_source {
            WatchStubManagerSource::Dedicated(manager_config) => {
                manager_config.watch_address().clone()
            }
            WatchStubManagerSource::Supplied(manager) => manager.watch_address().clone(),
        };
        let clock = system_clock();
        let state_machine = AssignmentSyncStateMachine::new(
            slice_lookup_config.clone(),
            &subscriber_debug_name,
            default_watch_address,
            clock.clone(),
        )?;
        let driver = StateMachineDriver::new(
            clock,
            state_machine,
            caching_error_code::AlertOwnerTeam::CachingTeam,
        );

        let handler_location: HandlerLocation =
            Self::get_handler_location(slice_lookup_config.client_type());
        let handler: Arc<SubscriberHandler> = Arc::new(SubscriberHandler::new(
            system_clock(),
            handler_location,
            slice_lookup_config.target.clone(),
        ));

        let logger = PrefixLogger::new("SliceLookup", subscriber_debug_name.as_str());
        let metric_labels = SliceLookupMetricLabels::new(
            &slice_lookup_config.target,
            slice_lookup_config.client_type(),
        );
        DICER_CLIENT_NUM_SLICE_LOOKUPS_TOTAL
            .get_or_create_owned(&metric_labels)
            .inc();
        Ok(SliceLookup {
            slice_lookup_config,
            subscriber_debug_name,
            watch_stub_manager_source,
            assignment_cell: WatchCell::new(A::default()),
            driver,
            subscriber_data_source,
            handler,
            logger,
        })
    }

    /// Starts the background watch request loop.
    ///
    /// # Errors
    ///
    /// * Returns [`Status::invalid_argument`] if the lookup builds its own [`WatchStubManager`]
    ///   (see [`SliceLookup::new`]) and RAF cannot construct its default watch channel (e.g., due to
    ///   an invalid watch address, unavailable discovery support, or invalid TLS configuration).
    /// * Returns [`Status::failed_precondition`] if the `SliceLookup` has already been started.
    ///
    /// # Panics
    ///
    /// This method panics if:
    /// * Not called within a Tokio environment
    pub fn start(
        &self,
        assignment_cell_value_factory: impl Fn(Assignment) -> A + Send + 'static,
    ) -> Result<(), Status> {
        // Panic immediately if not in a Tokio runtime, so that the caller (e.g. Slicelet::start)
        // can provide a helpful error message on startup.
        let handle: tokio::runtime::Handle =
            tokio::runtime::Handle::try_current().expect("must be called within a Tokio runtime");

        // Build the action handler's captures before `driver.start`; on a repeated `start` they are
        // dropped unused. That is cheap: a supplied manager is only cloned, a direct-URI channel
        // connects only on its first RPC, and a DBNS channel reuses the target subscription the
        // first `start` created in the global endpoints cache; its per-channel tasks are aborted or
        // exit when it is dropped. The channels-created metric still counts it.
        let watch_stub_manager: WatchStubManager = match &self.watch_stub_manager_source {
            WatchStubManagerSource::Dedicated(manager_config) => {
                WatchStubManager::new(manager_config.clone())?
            }
            WatchStubManagerSource::Supplied(manager) => manager.clone(),
        };
        let event_handler: EventHandler<AssignmentSyncStateMachine> =
            self.driver.event_handler().clone();
        let target_metric_labels =
            TargetMetricLabels::from_target(&self.slice_lookup_config.target);
        let slice_lookup_config: SliceLookupConfig = self.slice_lookup_config.clone();
        let subscriber_debug_name: String = self.subscriber_debug_name.clone();
        let assignment_cell: WatchCell<A> = self.assignment_cell.clone();
        let logger: PrefixLogger = self.logger.clone();
        let subscriber_data_source: Arc<dyn SubscriberDataSource> =
            Arc::clone(&self.subscriber_data_source);

        if !self.driver.start(move |actions: Vec<DriverAction>| {
            for action in actions {
                match action {
                    DriverAction::UseAssignment(assignment) => {
                        use_assignment(
                            *assignment,
                            &assignment_cell,
                            &assignment_cell_value_factory,
                            &slice_lookup_config.target,
                            slice_lookup_config.client_type(),
                            &target_metric_labels,
                            &logger,
                        );
                    }
                    DriverAction::SendRequest(send_data) => {
                        send_request(
                            *send_data,
                            subscriber_data_source.as_ref(),
                            &watch_stub_manager,
                            &event_handler,
                            &slice_lookup_config,
                            &subscriber_debug_name,
                            &logger,
                        );
                    }
                }
            }
        }) {
            return Err(Status::failed_precondition("SliceLookup was already started"));
        }

        // Start the handler after successfully starting the driver.
        self.handler.start(&handle);

        prefix_info!(
            self.logger,
            "SliceLookup started for target {:?}",
            self.slice_lookup_config.target
        );
        Ok(())
    }

    /// Returns a watcher for the assignment cell.
    pub fn assignment_watcher(&self) -> &Watcher<A> {
        self.assignment_cell.watcher()
    }

    /// Creates a `SliceletAssignmentServer` to serve watch requests from Dicer clients.
    pub(crate) fn create_assignment_server(&self) -> SliceletAssignmentServer<A> {
        SliceletAssignmentServer {
            event_handler: self.driver.event_handler().clone(),
            subscriber_handler: Arc::clone(&self.handler),
            assignment_cell: self.assignment_cell.clone(),
        }
    }

    /// Returns the location for the subscriber handler.
    fn get_handler_location(client_type: ClientType) -> HandlerLocation {
        match client_type {
            ClientType::Slicelet => HandlerLocation::Slicelet,
            ClientType::Clerk => HandlerLocation::Clerk,
        }
    }
}

#[async_trait::async_trait]
impl<A: AssignmentCellValue> ClientTargetSlicezDataExporter for SliceLookup<A> {
    fn get_debug_name(&self) -> &str {
        &self.subscriber_debug_name
    }

    async fn get_slicez_data(&self) -> ClientTargetSlicezData {
        let (slicelets_data, clerks_data): (
            Vec<SliceletSubscriberSlicezData>,
            Vec<ClerkSubscriberSlicezData>,
        ) = self.handler.get_slicez_data().await;
        let (watch_address, watch_address_used_since, last_successful_heartbeat): (
            String,
            SystemTime,
            SystemTime,
        ) = self
            .driver
            .read(|machine| {
                (
                    machine.watch_address(),
                    machine.watch_address_used_since(),
                    machine.last_successful_heartbeat(),
                )
            })
            .await;
        let assignment_ref: Ref<A> = self.assignment_watcher().get();
        let assignment_opt: Option<Assignment> = assignment_ref.assignment_opt().cloned();

        match self.subscriber_data_source.snapshot() {
            Some(SubscriberData::Slicelet(slicelet_data)) => {
                // Compute load per slice stats.
                let reported_load_per_slice: HashMap<Slice, f64> = slicelet_data
                    .attributed_metrics()
                    .iter()
                    .map(|load| (load.slice().clone(), load.primary_rate_load()))
                    .collect();
                let unattributed_load_by_slice: HashMap<Slice, f64> = slicelet_data
                    .unattributed_metrics_opt()
                    .map(|load| HashMap::from([(load.slice().clone(), load.primary_rate_load())]))
                    .unwrap_or_default();

                // Compute load per resource stats.
                let reported_load_per_resource: HashMap<Squid, f64> = HashMap::from([(
                    slicelet_data.squid().clone(),
                    reported_load_per_slice.values().sum(),
                )]);

                // Compute top key stats.
                let top_keys: BTreeMap<SliceKey, f64> = slicelet_data
                    .attributed_metrics()
                    .iter()
                    .chain(slicelet_data.unattributed_metrics_opt())
                    .flat_map(|load| load.top_keys().iter())
                    .map(|key_load| {
                        (key_load.key().clone(), key_load.underestimated_primary_rate_load())
                    })
                    .collect();

                ClientTargetSlicezData {
                    target: self.slice_lookup_config.target.clone(),
                    slicelets_data,
                    clerks_data,
                    assignment_opt,
                    reported_load_per_resource_opt: Some(reported_load_per_resource),
                    reported_load_per_slice_opt: Some(reported_load_per_slice),
                    top_keys_opt: Some(top_keys),
                    squid_opt: Some(slicelet_data.squid().clone()),
                    unattributed_load_by_slice_opt: Some(unattributed_load_by_slice),
                    subscriber_debug_name: self.subscriber_debug_name.clone(),
                    watch_address,
                    watch_address_used_since,
                    last_successful_heartbeat,
                }
            }
            Some(SubscriberData::Clerk) | None => ClientTargetSlicezData {
                target: self.slice_lookup_config.target.clone(),
                slicelets_data,
                clerks_data,
                assignment_opt,
                reported_load_per_resource_opt: None,
                reported_load_per_slice_opt: None,
                top_keys_opt: None,
                squid_opt: None,
                unattributed_load_by_slice_opt: None,
                subscriber_debug_name: self.subscriber_debug_name.clone(),
                watch_address,
                watch_address_used_since,
                last_successful_heartbeat,
            },
        }
    }
}

/// The implementation of `AssignmentService` for Slicelets.
///
/// This server handles watch requests from Clerks, allowing them to discover the latest assignment
/// information from this Slicelet, and processing assignments sent from Clerks.
pub(crate) struct SliceletAssignmentServer<A: AssignmentCellValue> {
    /// Used to incorporate assignments from incoming watch requests.
    event_handler: EventHandler<AssignmentSyncStateMachine>,

    /// Handler that serves the watch requests.
    subscriber_handler: Arc<SubscriberHandler>,

    /// Holds the latest assignment known to this Slicelet.
    assignment_cell: WatchCell<A>,
}

#[async_trait::async_trait]
impl<A: AssignmentCellValue> AssignmentService for SliceletAssignmentServer<A> {
    async fn watch(
        &self,
        request: Request<ClientRequestP>,
    ) -> Result<Response<ClientResponseP>, Status> {
        let proto_request: ClientRequestP = request.into_inner();
        let client_request: Arc<ClientRequest> =
            Arc::new(ClientRequest::from_proto(&proto_request)?);

        // Give the request to the sync state machine first, in case the Clerk tells us about an
        // assignment that is newer than ours. The state machine applies the event asynchronously,
        // so it clones the request.
        self.event_handler
            .handle_event(Event::WatchRequestReceived(Arc::clone(&client_request)));

        // Delegate to SubscriberHandler's business logic. The handler waits for a generation above
        // the request's known generation.
        let response_proto: ClientResponseP = self
            .subscriber_handler
            .handle_watch(client_request, self.assignment_cell.clone())
            .await?;

        Ok(Response::new(response_proto))
    }
}

/// Where a [`SliceLookup`] gets the [`WatchStubManager`] it watches through.
enum WatchStubManagerSource {
    /// The lookup builds its own manager from this config.
    Dedicated(WatchStubManagerConfig),

    /// The lookup watches through this manager, which the caller supplied and may share with other
    /// lookups.
    Supplied(WatchStubManager),
}

/// Applies a new assignment to the assignment cell and records metrics.
///
/// PRECONDITION: The new assignment's generation must be strictly greater than the previous  
/// assignment's generation, given the assignment cell is nonempty.
///
/// TODO(<internal bug>): Bring cross-language parity for recording assignment metrics.
fn use_assignment<A: AssignmentCellValue, F: Fn(Assignment) -> A>(
    assignment: Assignment,
    assignment_cell: &WatchCell<A>,
    assignment_cell_value_factory: &F,
    target: &Target,
    client_type: ClientType,
    target_metric_labels: &TargetMetricLabels,
    logger: &PrefixLogger,
) {
    let generation: Generation = assignment.generation();

    prefix_info!(logger, every_n_sec = 10, "Using new assignment {:?}", generation);

    // Record the assignment propagation latency.
    let latency_ms: f64 = std::time::SystemTime::now()
        .duration_since(generation.number().to_time())
        .unwrap_or(Duration::ZERO)
        .as_millis() as f64;
    DICER_ASSIGNMENT_PROPAGATION_LATENCY_MS
        .get_or_create_owned(target_metric_labels)
        .observe(latency_ms);

    // Get previous assigner service info.
    let prev_assignment: Ref<A> = assignment_cell.get();
    let prev_assigner_service_info_opt: Option<&AssignerServiceInfo> = prev_assignment
        .assignment_opt()
        .and_then(|assignment: &Assignment| assignment.assigner_service_info_opt());

    // Record the latest assignment metrics.
    update_on_new_assignment(
        generation,
        target,
        client_type,
        prev_assigner_service_info_opt,
        assignment.assigner_service_info_opt(),
    );

    // Set the assignment cell.
    assignment_cell.set(assignment_cell_value_factory(assignment));
}

/// Performs a Watch RPC to the remote server using the given request.
fn send_request(
    send_data: SendRequestData,
    subscriber_data_source: &dyn SubscriberDataSource,
    watch_stub_manager: &WatchStubManager,
    event_handler: &EventHandler<AssignmentSyncStateMachine>,
    slice_lookup_config: &SliceLookupConfig,
    subscriber_debug_name: &str,
    logger: &PrefixLogger,
) {
    // Get the subscriber data from the data source.
    let subscriber_data = match subscriber_data_source.snapshot() {
        Some(data) => data,
        None => {
            // Slice lookup may not have been started yet, or may have been cancelled, do nothing
            // but log a warning.
            prefix_warn!(
                logger,
                every_n_sec = 30,
                "Subscriber data source returned None, slice lookup may not have been started yet, \
                or may have been cancelled."
            );
            return;
        }
    };

    // Create the ClientRequest.
    let request = match ClientRequest::new(
        slice_lookup_config.target.clone(),
        send_data.sync_assignment_state,
        subscriber_debug_name,
        send_data.watch_rpc_timeout,
        subscriber_data,
        /* supports_serialized_assignment */ true,
        Some(LATEST_VERSION),
        slice_lookup_config.alternative_target_opt.clone(),
        slice_lookup_config.client_cluster_uri_opt().cloned(),
        slice_lookup_config.client_region_uri_opt().cloned(),
    ) {
        Ok(req) => req,
        Err(err) => {
            prefix_degraded_alert!(
                logger,
                caching_error_code::RUST_SLICE_LOOKUP_UNEXPECTED_ERROR,
                log_every_n_sec = 30,
                "Unexpected error creating client request: {:?}",
                err
            );
            return;
        }
    };

    let address_opt: Option<Uri> = send_data.redirect.address_opt().cloned();
    let stub: AssignmentServiceClient<GrpcChannel> =
        watch_stub_manager.get_stub_for_address(address_opt.as_ref(), logger);
    // A data-plane manager's stubs all reach S2S Proxy, so a redirect reaches its address only
    // through the forwarding header. Decide this from the manager that supplied `stub`, since a
    // supplied manager's config can differ from this lookup's.
    let upstream_host_port_header_opt: Option<MetadataValue<Ascii>> =
        if watch_stub_manager.watch_from_data_plane() {
            upstream_host_port_header_value(address_opt.as_ref(), logger)
        } else {
            None
        };
    let op_id: u64 = send_data.op_id;
    let event_handler: EventHandler<AssignmentSyncStateMachine> = event_handler.clone();
    let slice_lookup_config: SliceLookupConfig = slice_lookup_config.clone();
    let logger: PrefixLogger = logger.clone();

    // Spawn a tokio background task to perform the RPC.
    tokio::spawn(async move {
        let result: Result<ClientResponse, Status> = perform_request(
            stub,
            request,
            upstream_host_port_header_opt,
            &slice_lookup_config,
            &logger,
        )
        .await;

        // Send result back to state machine as an event.
        match result {
            Ok(response) => {
                DICER_CLIENT_WATCH_REQUESTS
                    .get_or_create_owned(&WatchRequestMetricLabels::new(
                        &slice_lookup_config.target,
                        slice_lookup_config.client_type(),
                        Code::Ok,
                    ))
                    .inc();

                event_handler.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
                    address_opt,
                    op_id,
                    response,
                })));
            }
            Err(error) => {
                DICER_CLIENT_WATCH_REQUESTS
                    .get_or_create_owned(&WatchRequestMetricLabels::new(
                        &slice_lookup_config.target,
                        slice_lookup_config.client_type(),
                        error.code(),
                    ))
                    .inc();

                prefix_info!(logger, every_n_sec = 30, "Watch request failed: {:?}", error);

                event_handler.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
                    op_id,
                    error,
                })));
            }
        }
    });
}

/// Executes a request to the upstream server and returns the parsed response. Sets a deadline for
/// the RPC equal to the request timeout plus the DEADLINE_BUFFER. This buffer allows the server
/// time to cleanly terminate the stream before it is cancelled by the client.
///
/// When `upstream_host_port_header_opt` is set, it is sent as the S2S Proxy forwarding header.
async fn perform_request(
    mut stub: AssignmentServiceClient<GrpcChannel>,
    request: ClientRequest,
    upstream_host_port_header_opt: Option<MetadataValue<Ascii>>,
    slice_lookup_config: &SliceLookupConfig,
    logger: &PrefixLogger,
) -> Result<ClientResponse, Status> {
    let deadline: Duration = request.timeout() + DEADLINE_BUFFER;
    let request_proto: ClientRequestP = request.to_proto();
    // Record the size of client requests being sent.
    let proto_size_bytes = request_proto.encoded_len();
    DICER_CLIENT_REQUEST_PROTO_SIZE_BYTES_HISTOGRAM
        .get_or_create_owned(&SliceLookupMetricLabels::new(
            &slice_lookup_config.target,
            slice_lookup_config.client_type(),
        ))
        .observe(proto_size_bytes as f64);
    let mut rpc_request = Request::new(request_proto);
    rpc_request.set_timeout(deadline);

    // If watching a redirect from the data plane, add the forwarding header to the request.
    if let Some(header_value) = upstream_host_port_header_opt {
        rpc_request
            .metadata_mut()
            .insert(UPSTREAM_HOST_PORT_HEADER, header_value);
    }

    insert_identification_headers(rpc_request.metadata_mut(), slice_lookup_config, logger);

    let response_proto: ClientResponseP = stub.watch(rpc_request).await?.into_inner();
    ClientResponse::from_proto(&response_proto)
}

/// Returns the value that should be specified for the `X-Databricks-Upstream-Host-Port` header
/// in the next request, or `None` if the header should not be specified.
fn upstream_host_port_header_value(
    upstream_uri: Option<&Uri>,
    logger: &PrefixLogger,
) -> Option<MetadataValue<Ascii>> {
    let upstream_uri: &Uri = upstream_uri.as_ref()?;

    // S2S Proxy requires the forwarding header to be the base64 encoding of the UTF-8
    // representation of a "host:port" string.
    //
    // Note: If "host:port" does not refer to a valid backend pod for whatever reason, S2S
    // Proxy will fallback to routing to an arbitrary backend pod.
    let (host, port): (&str, u16) = match (upstream_uri.host(), upstream_uri.port()) {
        (Some(host), Some(port)) => (host, port.as_u16()),
        _ => {
            prefix_warn!(
                logger,
                "Received a cross-cluster redirect address without a valid host and port: {}",
                upstream_uri
            );
            return None;
        }
    };

    let encoded_addr: String = BASE64_STANDARD.encode(format!("{host}:{port}"));
    MetadataValue::from_str(&encoded_addr)
        .map_err(|e| prefix_warn!(logger, "Failed to encode upstream host header: {}", e))
        .ok()
}

/// Inserts Dicer identification headers into watch requests, identifying the target and, if
/// available, the client.
/// TODO(<internal bug>): Once we rework Dicer Target definition to use a unified instance ID, we can
/// remove the cluster URI header.
fn insert_identification_headers(
    metadata: &mut MetadataMap,
    slice_lookup_config: &SliceLookupConfig,
    logger: &PrefixLogger,
) {
    // Inserts a header, logging a warning if encoding fails.
    fn try_insert(
        metadata: &mut MetadataMap,
        key: &'static str,
        value: &str,
        logger: &PrefixLogger,
    ) {
        match MetadataValue::try_from(value) {
            Ok(v) => {
                metadata.insert(key, v);
            }
            Err(e) => prefix_warn!(logger, "Failed to set {key} header for value {value}: {e}"),
        }
    }

    let target: &Target = &slice_lookup_config.target;

    try_insert(metadata, HEADER_DICER_INTERNAL_TARGET_NAME, target.name(), logger);

    if let Some(cluster_uri) = get_target_cluster(target) {
        try_insert(
            metadata,
            HEADER_DICER_INTERNAL_TARGET_CLUSTER_URI,
            &cluster_uri.to_string(),
            logger,
        );
    }

    if let Some(instance_id) = get_instance_id(target) {
        try_insert(metadata, HEADER_DICER_INTERNAL_TARGET_INSTANCE_ID, instance_id, logger);
    }

    // TODO(<internal bug>): Make this header required once client_id is guaranteed to be set.
    if let Some(client_id) = &slice_lookup_config.client_id_opt {
        try_insert(metadata, HEADER_DICER_INTERNAL_CLIENT_ID, &client_id.to_string(), logger);
    } else {
        prefix_warn!(logger, every_n_sec = 300, "Client ID not available, skipping header");
    }
}
