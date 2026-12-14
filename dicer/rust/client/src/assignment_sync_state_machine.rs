use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use backoff::backoff::Backoff;
use backoff::ExponentialBackoff;
use prometheus_client::metrics::gauge::Gauge;
use tonic::transport::Uri;
use tonic::Status;
use caching_rust_util::exponential_backoff::create_exponential_backoff;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::token_bucket::TokenBucket;
use caching_rust_util::{
    caching_error_code,
    prefix_debug,
    prefix_degraded_alert,
    prefix_error,
    prefix_info,
    prefix_warn,
    Clock,
};
use caching_rust_util_state_machine::*;
use dicer_rust_common::{
    should_serve_request_target,
    Assignment,
    ClientRequest,
    ClientResponse,
    Generation,
    Redirect,
    SyncAssignmentState,
    TargetMetricLabels,
};

use crate::client_metrics::{
    record_late_watch_response,
    record_watch_request_outcome,
    ResponseHasAssignment,
    ResponseOutcome,
    SliceLookupMetricLabels,
    WatchRequestState,
    DICER_CLIENT_NUM_ACTIVE_SLICE_LOOKUPS,
    DICER_SLICE_LOOKUPS_IN_BACKOFF,
};
use crate::{SliceLookupConfig, WatchAddress};

/// Events that can be received and processed by the state machine. Content for each variant is
/// boxed or shared behind an `Arc` to avoid enum padding due to excessive variant sizes for
/// variants. (Enums in Rust are sized to fit the largest variant).
pub enum Event {
    /// A read request has successfully completed with the given response.
    ReadSuccessReceived(Box<ReadSuccess>),

    /// A read request has failed with the given error.
    ReadFailureReceived(Box<ReadFailure>),

    /// A watch request has been received from a client.
    WatchRequestReceived(Arc<ClientRequest>),

    /// Cancellation event indicating that the state machine should stop processing events.
    CancellationRequested,
}

/// Actions that the driver can take in response to events. Content for each variant is boxed to
/// avoid enum padding due to excessive variant sizes for variants. (Enums in Rust are sized to fit
/// the largest variant).
pub enum DriverAction {
    /// Informs the driver of an assignment that should be used locally.
    UseAssignment(Box<Assignment>),

    /// Asks the driver to send a read request to sync with the remote server.
    SendRequest(Box<SendRequestData>),
}

/// Encapsulates the data needed to create and send a request to the remote server, including the
/// in-memory metadata (i.e. `redirect` and `op_id`) needed to correlate the response with the
/// request. The driver is responsible for providing the subscriber data and creating the
/// [`ClientRequest`].
pub struct SendRequestData {
    pub redirect: Redirect,
    pub op_id: u64,
    pub sync_assignment_state: SyncAssignmentState,
    pub watch_rpc_timeout: Duration,
}

/// Encapsulates a successful response from the remote server, including the response itself
/// and the in-memory metadata (i.e `address_opt` and `op_id`) for the request that was sent.
pub struct ReadSuccess {
    pub address_opt: Option<Uri>,
    pub op_id: u64,
    pub response: ClientResponse,
}

/// Encapsulates a failed response from the remote server, including the error
/// and the in-memory metadata (i.e `op_id`) for the request that was sent.
pub struct ReadFailure {
    pub op_id: u64,
    pub error: Status,
}

/// The passive state machine controlling assignment syncing.
///
/// If the watch RPC response is slower than `slice_lookup_config.watch_rpc_timeout`, we add
/// hedging: assume the request failed and retry, but still incorporate the response from the old
/// request if we hear back and it is newer. At a high level the behavior is:
///
/// - If the response corresponds to the last request sent, initiate a new request immediately.
/// - Otherwise send a new request if the last has been inflight for more than watch RPC timeout.
///   Note that at the RPC layer we have an additional buffer during which we will receive and
///   process responses.
/// - On watch RPC errors or timeout, we retry with exponential backoff. On failure we clear any
///   redirect first, so the retry falls back to the default routing path (typically a random watch
///   server) and may go to a different server than the failed request.
/// - Incorporate assignment state from any response as long as it has a higher generation than
///   the one we already know about.
/// - Apply the redirect to the next request if we receive one. This happens when the preferred
///   assigner has changed, and the new assigner may not have a newer assignment yet, so we apply
///   the redirect even if the response doesn't have a higher generation.
pub struct AssignmentSyncStateMachine {
    /// The lookup configuration parameters used by the Clerk/Slicelet.
    slice_lookup_config: SliceLookupConfig,

    /// The address the state machine watches when no redirect is active, which is also the watch
    /// address and sync source it reports in that case.
    default_watch_address: WatchAddress,

    /// Lifecycle state. Only active state contributes to the active lookup gauge.
    state: State,

    /// The current assignment known to the state machine.
    assignment_opt: Option<Assignment>,

    /// Incrementing counter used to correlate responses with requests. Note that this is simply
    /// passed around in-memory between SliceLookup and AssignmentSyncStateMachine (see the docs
    /// on `SendRequestData`, [`ReadSuccess`] and [`ReadFailure`] for more details).
    last_op_id: u64,

    /// The known assignment generation and corresponding address known by the last contacted
    /// remote server. Used to determine whether we should include a diff assignment in our next
    /// request to the remote server. If we are contacting a different address in the next request,
    /// we don't try to send a diff assignment as we have no idea what generation the server knows
    /// about.
    remote_server_known_generation: RemoteKnownGeneration,

    /// Tracks state corresponding to the latest read RPC outstanding from the driver to the remote
    /// server. Set to None on initialization and during failure backoff.
    latest_read_state_opt: Option<ReadState>,

    /// Timeout for the next watch RPC. Initialized from the client config and updated every time
    /// a response is received from the remote server.
    watch_rpc_timeout: Duration,

    /// The redirect to apply to the next request: the address to which the next request should
    /// be sent. If [`Redirect::EMPTY`], we fall back to the default behavior of sending to a
    /// random server. This field is set based on the redirect field in the client response, and
    /// reset to [`Redirect::EMPTY`] if the request fails.
    redirect: Redirect,

    /// Scheduler that determines when the next read request can occur, considering both backoff
    /// delays and rate limiting.
    read_scheduler: ReadScheduler,

    /// The address used by the latest watch request. `None` indicates the default watch address.
    last_watch_address_opt: Option<Uri>,

    /// The time since the current watch address has been used.
    last_watch_address_used_since: SystemTime,

    /// The time when the latest successful watch heartbeat was received.
    last_successful_heartbeat: SystemTime,

    /// Logger for alert metrics and structured log output.
    logger: PrefixLogger,
}

/// Lifecycle states for assignment syncing.
#[derive(PartialEq, Eq)]
enum State {
    /// The driver has not advanced this state machine.
    Unstarted,
    /// This state machine contributes to the active lookup gauge.
    Active,
    /// This state machine no longer processes events or advances.
    Cancelled,
}

impl AssignmentSyncStateMachine {
    /// Creates a state machine syncing the assignment for the lookup `slice_lookup_config`
    /// describes.
    ///
    /// # Arguments
    ///
    /// * `slice_lookup_config` - The lookup configuration parameters used by the Clerk/Slicelet.
    /// * `subscriber_debug_name` - The debug name of the Clerk/Slicelet, shown in logs.
    /// * `default_watch_address` - The address the state machine watches when no redirect is
    ///   active.
    /// * `clock` - The clock used to time watch address changes.
    pub fn new(
        slice_lookup_config: SliceLookupConfig,
        subscriber_debug_name: &str,
        default_watch_address: WatchAddress,
        clock: Clock,
    ) -> Result<Self, Status> {
        let remote_server_known_generation = RemoteKnownGeneration {
            address_opt: None,
            generation: Generation::EMPTY,
        };

        let watch_rpc_timeout: Duration = slice_lookup_config.watch_rpc_timeout;

        let target_metric_labels: TargetMetricLabels =
            TargetMetricLabels::from_target(&slice_lookup_config.target);
        let logger = PrefixLogger::new("AssignmentSyncStateMachine", subscriber_debug_name);

        let read_scheduler = ReadScheduler::new(
            slice_lookup_config.enable_rate_limiting,
            slice_lookup_config.min_retry_delay,
            slice_lookup_config.max_retry_delay,
            target_metric_labels,
            logger.clone(),
        )?;

        Ok(Self {
            slice_lookup_config,
            default_watch_address,
            state: State::Unstarted,
            assignment_opt: None,
            last_op_id: 0,
            remote_server_known_generation,
            latest_read_state_opt: None,
            watch_rpc_timeout,
            redirect: Redirect::EMPTY,
            read_scheduler,
            last_watch_address_opt: None,
            last_watch_address_used_since: clock.now(),
            last_successful_heartbeat: SystemTime::UNIX_EPOCH,
            logger,
        })
    }

    /// Returns the time since which the current watch address has been used.
    pub fn watch_address_used_since(&self) -> SystemTime {
        self.last_watch_address_used_since
    }

    /// Returns the current watch address. Falls back to the default watch
    /// address when no per-request redirect override is active.
    pub fn watch_address(&self) -> String {
        match &self.last_watch_address_opt {
            Some(uri) => uri.to_string(),
            None => self.default_watch_address.to_string(),
        }
    }

    /// Returns the time when the latest successful heartbeat was received.
    pub fn last_successful_heartbeat(&self) -> SystemTime {
        self.last_successful_heartbeat
    }

    /// Called when a read request succeeds. If the response contains a new assignment, incorporate
    /// it. Otherwise, just log a warning.
    fn on_read_success(
        &mut self,
        now: SystemTime,
        response_address_opt: Option<Uri>,
        op_id: u64,
        response: ClientResponse,
        output: &mut StateMachineOutput<DriverAction>,
    ) {
        self.last_successful_heartbeat = now;

        // Read the client's generation before `incorporate_sync_state` below, so the comparison
        // recorded for the metric reflects what the client held when the response arrived.
        let client_generation_at_response: Generation = match self.assignment_opt.as_ref() {
            Some(assignment) => assignment.generation(),
            None => Generation::EMPTY,
        };

        let sync_source_debug_name: String = response_address_opt
            .clone()
            .map(|address| address.to_string())
            .unwrap_or_else(|| self.default_watch_address.to_string());

        let is_new_assignment: bool =
            self.incorporate_sync_state(response.sync_state(), &sync_source_debug_name, output);

        // Incorporate the redirect to be applied to the next request.
        self.redirect = response.redirect().clone();

        let response_generation: Generation = response.sync_state().known_generation();

        let is_latest: bool = self.is_latest_op_id(op_id, "read success");
        if !is_latest {
            // Not the latest request, we want to incorporate new state, but not sent a new request
            // immediately. `incorporate_sync_state` above already applied the response, so count
            // it: the request it answers was counted as `ResponseOutcome::TimedOut` when its
            // deadline passed, and counting it there again would double count the request.
            record_late_watch_response(
                &self.slice_lookup_config.target,
                self.slice_lookup_config.client_type(),
            );
            if is_new_assignment {
                // If the server is persistently slow, we still want to try to incorporate
                // additional state. Our heuristic is that if we received a new assignment, we
                // should update the `remote_server_known_generation` so we don't send the same
                // diff assignment on every request, and also update the watch timeout.
                self.remote_server_known_generation = RemoteKnownGeneration {
                    address_opt: response_address_opt,
                    generation: response_generation,
                };
                self.watch_rpc_timeout = response.suggested_rpc_timeout();
            }
        } else {
            // Only record a response outcome when `is_latest` is true: a non-latest request was
            // already counted as `ResponseOutcome::TimedOut` when its deadline passed and a retry
            // was set up. `latest_read_state_opt` should be non-empty there.
            if let Some(latest_read_state) = &self.latest_read_state_opt {
                let outcome: ResponseOutcome = ResponseOutcome::from_generations(
                    client_generation_at_response,
                    response_generation,
                );
                let has_assignment: ResponseHasAssignment = match response.sync_state() {
                    SyncAssignmentState::KnownAssignment(_) => ResponseHasAssignment::True,
                    SyncAssignmentState::KnownGeneration(_) => ResponseHasAssignment::False,
                };
                record_watch_request_outcome(
                    &self.slice_lookup_config.target,
                    self.slice_lookup_config.client_type(),
                    latest_read_state.request_state,
                    outcome,
                    has_assignment,
                );
            }
            // The latest request, clear the outstanding read state and schedule a new request.
            self.latest_read_state_opt = None;
            self.read_scheduler.exit_backoff();
            self.watch_rpc_timeout = response.suggested_rpc_timeout();
            // Keep track of the latest generation known to the remote server.
            self.remote_server_known_generation = RemoteKnownGeneration {
                address_opt: response_address_opt,
                generation: response_generation,
            };
            // Trigger the next read immediately.
            self.read_scheduler.schedule_next_read(now, false);
        }
    }

    /// Returns whether the given `op_id` is the latest one, adding appropriate logging in cases
    /// that it is not. This can happen if the RPC is slow, where we hit the `watch_rpc_timeout`
    /// and send a new request, then receive a response to the old request.
    fn is_latest_op_id(&self, op_id: u64, log_description: &str) -> bool {
        match &self.latest_read_state_opt {
            None => {
                prefix_info!(
                    self.logger,
                    every_n_sec = 30,
                    "Got {} response for previous op_id {}, this may indicate the server is slow",
                    log_description,
                    op_id
                );
                false
            }
            Some(latest_read_state) => {
                if op_id > latest_read_state.op_id {
                    prefix_error!(
                        self.logger,
                        every_n_sec = 30,
                        "Got unexpected newer op_id on {}: {}",
                        log_description,
                        op_id
                    );
                    false
                } else if op_id == latest_read_state.op_id {
                    true
                } else {
                    prefix_info!(
                        self.logger,
                        every_n_sec = 30,
                        "Got {} response for previous op_id {}, latest is {:?}, \
                        this may indicate the server is slow",
                        log_description,
                        op_id,
                        latest_read_state,
                    );
                    false
                }
            }
        }
    }

    /// Called when a watch request is received. The watch request may include sync state including
    /// an assignment that is newer than the one currently known to the machine, in which case it
    /// is incorporated.
    fn on_watch_request(
        &mut self,
        request: &ClientRequest,
        output: &mut StateMachineOutput<DriverAction>,
    ) {
        if !should_serve_request_target(&self.slice_lookup_config.target, request.target()) {
            // If the assignment should not be served, ignore the request.
            prefix_warn!(
                self.logger,
                every_n_sec = 10,
                "Assignment sync node for target {:?} received request for target {:?}, ignoring",
                self.slice_lookup_config.target,
                request.target()
            );
        } else {
            self.incorporate_sync_state(
                request.sync_assignment_state(),
                request.subscriber_debug_name(),
                output,
            );
        }
    }

    /// Incorporates the given sync state. if it contains a new assignment, remembers it, requests
    /// that the driver use it by adding a `UseAssignment` action to the output builder and returns
    /// true. Otherwise, just returns false.
    fn incorporate_sync_state(
        &mut self,
        sync_state: &SyncAssignmentState,
        sync_source_debug_name: &str,
        output: &mut StateMachineOutput<DriverAction>,
    ) -> bool {
        match sync_state {
            SyncAssignmentState::KnownAssignment(diff_assignment) => {
                match Assignment::from_diff(self.assignment_opt.as_ref(), diff_assignment) {
                    Ok(new_assignment) => {
                        prefix_info!(
                            self.logger,
                            every_n_sec = 10,
                            "Using new assignment {:?} from {}",
                            new_assignment.generation(),
                            sync_source_debug_name
                        );
                        self.assignment_opt = Some(new_assignment.clone());
                        output.append_action(DriverAction::UseAssignment(Box::new(new_assignment)));
                        true
                    }
                    Err(unused_reason) => {
                        prefix_debug!(
                            self.logger,
                            every_n_sec = 10,
                            "Unable to use diff: {:?}",
                            unused_reason
                        );
                        false
                    }
                }
            }
            _ => false, // We haven't learned anything new, so there's nothing more to do.
        }
    }

    /// Updates internal state such that the state machine retries the watch request with
    /// exponential backoff.
    ///
    /// # Caveat
    /// Backoff is reset after any latest successful read response (see [`Self::on_read_success`]).
    /// So while failures always back off, intermittent success/failure cycles can return delay
    /// to the minimum retry delay (with jitter), rather than continuing to grow exponentially.
    /// This is intentional: we want fast recovery from transient issues while still enforcing
    /// a minimum delay to avoid overwhelming the server with retries.
    fn setup_retry(&mut self, now: SystemTime) {
        self.latest_read_state_opt = None;
        // We hit an error, clear the redirect to fall back to talking to a random watch server.
        self.redirect = Redirect::EMPTY;
        self.read_scheduler.schedule_next_read(now, true);
    }

    /// Called when a read request fails. If the request is the latest one, set up a retry.
    fn on_read_failure(&mut self, now: SystemTime, op_id: u64) {
        if !self.is_latest_op_id(op_id, "read failure") {
            // This is a failure response to an old request. Ignore it.
        } else {
            // Only record a response outcome when it is the latest `op_id`: a non-latest request
            // was already counted as `ResponseOutcome::TimedOut` when its deadline passed.
            // `latest_read_state_opt` should be non-empty here. Record before `setup_retry` below
            // clears the read state carrying the request's state.
            if let Some(latest_read_state) = &self.latest_read_state_opt {
                record_watch_request_outcome(
                    &self.slice_lookup_config.target,
                    self.slice_lookup_config.client_type(),
                    latest_read_state.request_state,
                    ResponseOutcome::RpcError,
                    ResponseHasAssignment::NoResponse,
                );
            }
            self.setup_retry(now);
        }
    }

    /// Determines if any actions are required based on the passage of time, adding those actions
    /// to the supplied output builder.
    ///
    /// Responsible for ensuring that there is always an outstanding watch request, except when
    /// backing off due to previous errors.
    ///
    /// Returns an error if unexpected internal errors occur, caller should fire an alert.
    fn on_advance_internal(
        &mut self,
        instant: Instant,
        system_time: SystemTime,
        output: &mut StateMachineOutput<DriverAction>,
    ) {
        if let Some(latest_read_state) = &self.latest_read_state_opt {
            // There is an outstanding request.
            if system_time >= latest_read_state.deadline {
                // The outstanding request is at or past its deadline. Count it as
                // `ResponseOutcome::TimedOut`, then clear `latest_read_state_opt` by calling
                // `setup_retry` to ensure that a new watch request is initiated or scheduled below.
                // A late response to this request will not be counted again.
                prefix_warn!(
                    self.logger,
                    every_n_sec = 30,
                    "Watch assignment hit internal deadline, will retry"
                );
                record_watch_request_outcome(
                    &self.slice_lookup_config.target,
                    self.slice_lookup_config.client_type(),
                    latest_read_state.request_state,
                    ResponseOutcome::TimedOut,
                    ResponseHasAssignment::NoResponse,
                );
                self.setup_retry(system_time);
            }
        }
        if let Some(latest_read_state) = &self.latest_read_state_opt {
            // There is an outstanding request. Make sure the state machine is advanced when it's at
            // its deadline. (Note that `latest_read_state_opt` would have been cleared above were
            // we already at or past the deadline.)
            output.ensure_advance_by_wall_time(latest_read_state.deadline, instant, system_time);
        } else if self.read_scheduler.try_acquire_read_permission(system_time) {
            // No read is outstanding, and we're due to start one.
            self.last_op_id += 1;
            let op_id: u64 = self.last_op_id;
            let deadline: SystemTime = system_time + self.watch_rpc_timeout;

            let sync_state: SyncAssignmentState = match self.assignment_opt.as_ref() {
                Some(assignment)
                    if assignment.generation() > self.remote_server_known_generation.generation
                        && self.redirect.address_opt()
                            == self.remote_server_known_generation.address_opt.as_ref() =>
                {
                    prefix_info!(
                        self.logger,
                        every_n_sec = 10,
                        "Sending assignment with generation {:?} > {:?} to remote server",
                        assignment.generation(),
                        self.remote_server_known_generation.generation
                    );
                    SyncAssignmentState::KnownAssignment(
                        match assignment.to_diff(self.remote_server_known_generation.generation) {
                            Ok(diff) => diff,
                            Err(error) => {
                                prefix_degraded_alert!(
                                    self.logger,
                                    caching_error_code::RUST_ASSIGNMENT_SYNC_STATE_MACHINE_UNEXPECTED_ERROR,
                                    log_every_n_sec = 30,
                                    "Unexpected error creating diff assignment: {:?}",
                                    error
                                );
                                return;
                            }
                        },
                    )
                }
                _ => {
                    let known_generation: Generation = match self.assignment_opt.as_ref() {
                        Some(assignment) => assignment.generation(),
                        None => Generation::EMPTY,
                    };
                    SyncAssignmentState::KnownGeneration(known_generation)
                }
            };

            // Remembered on the read state so that whichever outcome resolves this request - a
            // response or the internal deadline - is attributed to the state the request carried.
            // An `Assignment` always has a non-empty generation, so an empty one means the client
            // holds none and is asking from scratch.
            let request_state: WatchRequestState = match &sync_state {
                SyncAssignmentState::KnownAssignment(_) => WatchRequestState::KnownAssignment,
                SyncAssignmentState::KnownGeneration(generation) => {
                    if *generation == Generation::EMPTY {
                        WatchRequestState::NoAssignment
                    } else {
                        WatchRequestState::GenerationOnly
                    }
                }
            };
            self.latest_read_state_opt = Some(ReadState {
                op_id,
                deadline,
                request_state,
            });

            // Update the last watch address if it's different from the current one.
            if self.last_watch_address_opt.as_ref() != self.redirect.address_opt() {
                self.last_watch_address_opt = self.redirect.address_opt().cloned();
                self.last_watch_address_used_since = system_time;
            }

            output.append_action(DriverAction::SendRequest(Box::new(SendRequestData {
                redirect: self.redirect.clone(),
                op_id,
                sync_assignment_state: sync_state,
                watch_rpc_timeout: self.watch_rpc_timeout,
            })));
            output.ensure_advance_by_wall_time(deadline, instant, system_time);
        } else {
            // No read is outstanding, too early to schedule. Call back at the next schedule time.
            output.ensure_advance_by_wall_time(
                self.read_scheduler.get_scheduled_time(),
                instant,
                system_time,
            );
        }
    }

    /// Cancels syncing and releases any contribution to the active lookup gauge.
    fn on_cancel(&mut self) {
        if self.state == State::Active {
            DICER_CLIENT_NUM_ACTIVE_SLICE_LOOKUPS
                .get_or_create_owned(&SliceLookupMetricLabels::new(
                    &self.slice_lookup_config.target,
                    self.slice_lookup_config.client_type(),
                ))
                .dec();
        }
        self.state = State::Cancelled;
    }
}

impl StateMachine for AssignmentSyncStateMachine {
    type Event = Event;
    type Action = DriverAction;

    fn advance(
        &mut self,
        instant: Instant,
        system_time: SystemTime,
        events: Vec<Event>,
    ) -> StateMachineOutput<DriverAction> {
        if self.state == State::Cancelled {
            return StateMachineOutput::new(); // Returns an empty output.
        }
        if self.state == State::Unstarted {
            self.state = State::Active;
            DICER_CLIENT_NUM_ACTIVE_SLICE_LOOKUPS
                .get_or_create_owned(&SliceLookupMetricLabels::new(
                    &self.slice_lookup_config.target,
                    self.slice_lookup_config.client_type(),
                ))
                .inc();
        }
        let mut output: StateMachineOutput<DriverAction> = StateMachineOutput::new();

        // Process all events.
        for event in events {
            match event {
                Event::ReadSuccessReceived(read_success) => {
                    self.on_read_success(
                        system_time,
                        read_success.address_opt,
                        read_success.op_id,
                        read_success.response,
                        &mut output,
                    );
                }
                Event::ReadFailureReceived(read_failure) => {
                    self.on_read_failure(system_time, read_failure.op_id);
                }
                Event::WatchRequestReceived(watch_request) => {
                    self.on_watch_request(&watch_request, &mut output);
                }
                Event::CancellationRequested => {
                    self.on_cancel();
                    // Preserve actions from events processed before cancellation in this batch.
                    return output;
                }
            }
        }

        self.on_advance_internal(instant, system_time, &mut output);

        output
    }
}

impl Drop for AssignmentSyncStateMachine {
    fn drop(&mut self) {
        self.on_cancel();
    }
}

/// Manages the scheduling of watch requests, taking into account both backoff delays and rate
/// limiting via the token bucket.
///
/// Our intent in rate-limiting requests is to protect the server in case of unexpected issues
/// (<internal bug>) but also the client; if we were to otherwise ensure an outstanding hanging get
/// without any rate limiting, a malicious server could try to induce high load on a client by
/// completing requests immediately.
struct ReadScheduler {
    /// Token bucket for rate limiting watch requests. When rate limiting is enabled, the bucket is
    /// configured with a specific rate and capacity. When disabled, the bucket is configured with
    /// an unlimited rate (`u64::MAX`) so that `try_acquire` always succeeds.
    token_bucket: TokenBucket,

    /// Exponential backoff for retrying watch requests on failures. Present if we're currently
    /// backing off, otherwise empty.
    backoff: Option<ExponentialBackoff>,

    /// The next time a read (i.e. watch) should be executed by the driver to the remote server.
    next_read_schedule_time: SystemTime,

    /// Minimum time to retry a failed RPC call for exponential backoff.
    min_retry_delay: Duration,

    /// Maximum time to retry a failed RPC call for exponential backoff.
    max_retry_delay: Duration,

    /// Cached metric child for slice lookups in backoff gauge.
    slice_lookups_in_backoff_gauge: Gauge,

    /// Logger for alert metrics and structured log output.
    logger: PrefixLogger,
}

impl ReadScheduler {
    /// The number of tokens consumed from the token bucket per read request.
    const TOKENS_PER_READ: u64 = 1;

    fn new(
        enable_rate_limiting: bool,
        min_retry_delay: Duration,
        max_retry_delay: Duration,
        target_metric_labels: TargetMetricLabels,
        logger: PrefixLogger,
    ) -> Result<Self, Status> {
        let slice_lookups_in_backoff_gauge: Gauge =
            DICER_SLICE_LOOKUPS_IN_BACKOFF.get_or_create_owned(&target_metric_labels);

        // The token bucket requires an initial refill timestamp. UNIX_EPOCH is a harmless
        // placeholder because we always perform a refill before acquiring tokens.
        let init_refill_time: SystemTime = SystemTime::UNIX_EPOCH;
        let token_bucket: TokenBucket = if enable_rate_limiting {
            // Allow a burst of 2 requests so a preferred assigner change can trigger an immediate
            // redirect. At a rate of 1 token per second, the bucket regains this burst within the
            // typical 2.5-second interval between watch requests.
            let capacity_in_seconds_of_rate: u64 = 2 * Self::TOKENS_PER_READ;
            let refill_rate_per_second: u64 = Self::TOKENS_PER_READ;
            TokenBucket::new(capacity_in_seconds_of_rate, refill_rate_per_second, init_refill_time)?
        } else {
            // When rate limiting is disabled, create a token bucket with an unlimited rate so that
            // `try_acquire` always succeeds.
            TokenBucket::new(
                TokenBucket::MAX_CAPACITY_IN_SECONDS_OF_RATE,
                TokenBucket::MAX_RATE,
                init_refill_time,
            )?
        };

        Ok(Self {
            token_bucket,
            backoff: None,
            next_read_schedule_time: SystemTime::UNIX_EPOCH, // Trigger immediate first request.
            min_retry_delay,
            max_retry_delay,
            slice_lookups_in_backoff_gauge,
            logger,
        })
    }

    /// Gets the scheduled time for the next read.
    fn get_scheduled_time(&self) -> SystemTime {
        self.next_read_schedule_time
    }

    /// Checks if a read is allowed and acquires a token if it is. Returns `false` if the caller is
    /// still in the backoff period or if no token is available in the token bucket (i.e., returns
    /// false if `now` < [`Self::get_scheduled_time`]). Otherwise, refills the token bucket and
    /// acquires a token, allowing the read to proceed.
    fn try_acquire_read_permission(&mut self, now: SystemTime) -> bool {
        if now < self.next_read_schedule_time {
            // Either still in backoff period or token bucket not yet refilled — read is not
            // allowed.
            false
        } else {
            // Otherwise, we refill the bucket and acquire one token. Since `schedule_next_read`
            // guarantees that the token bucket has at least one token when
            // `next_read_schedule_time` is reached, `try_acquire` should always succeed.
            self.token_bucket.refill(now);
            if !self.token_bucket.try_acquire(Self::TOKENS_PER_READ) {
                // Note: This alert is used to indicate potential future bugs in
                // `schedule_next_read`, and it cannot be triggered by the current code in tests.
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::DICER_CLIENT_READ_SCHEDULER_ERROR,
                    log_every_n_sec = 30,
                    "Token not available at {:?} (read scheduled time: {:?}). This indicates a bug \
                    in ReadScheduler::schedule_next_read.",
                    now,
                    self.next_read_schedule_time
                );
            }
            // Even if `try_acquire` fails (probably due to a bug), we still allow sending watch
            // requests to ensure dicer clients don't fall behind.
            true
        }
    }

    /// Schedules the next read request, taking into account both backoff delays (if requested) and
    /// token bucket rate limiting. This method ensures that `get_scheduled_time` is always set to a
    /// time when a token will be available.
    ///
    /// # Arguments
    ///
    /// * `now` - The current time, used as the base for computing the desired schedule time and for
    ///   refilling the token bucket.
    /// * `use_backoff` - Whether to apply exponential backoff delay, and increase the backoff for
    ///   next time. Use [`Self::exit_backoff`] to reset the backoff.
    fn schedule_next_read(&mut self, now: SystemTime, use_backoff: bool) {
        let backoff_delay: Duration = if use_backoff {
            self.enter_backoff();
            // `next_backoff` should never return `None`, since we did not configure a max elapsed
            // time for the `ExponentialBackoff`. Regardless, we use `unwrap_or` instead of
            // `unwrap` out of paranoia.
            let backoff_delay: Duration = self
                .backoff
                .as_mut()
                .and_then(|backoff| backoff.next_backoff())
                .unwrap_or(self.max_retry_delay);
            prefix_info!(
                self.logger,
                "Backing off for {:?} before attempting next watch request",
                backoff_delay
            );
            backoff_delay
        } else {
            Duration::ZERO
        };
        let desired_time: SystemTime = now + backoff_delay;
        // `time_when_refilled` should never return an error, since we request 1 token, which is
        // within the bucket's capacity. Out of paranoia, fall back to scheduling at least one
        // second out.
        let token_available_time: SystemTime = self
            .token_bucket
            .time_when_refilled(Self::TOKENS_PER_READ)
            .unwrap_or_else(|error| {
                // Note: This alert is used to indicate potential future bugs in
                // `schedule_next_read`, and it cannot be triggered by the current code in tests.
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::DICER_CLIENT_READ_SCHEDULER_ERROR,
                    log_every_n_sec = 30,
                    "{}. This indicates a bug in ReadScheduler::schedule_next_read.",
                    error.message()
                );
                now + self.min_retry_delay
            });
        // Schedule the next read no earlier than when a token is available.
        self.next_read_schedule_time = desired_time.max(token_available_time);
    }

    /// Updates the state to indicate that we're currently backing off due to encountering errors.
    ///
    /// This is a no-op if we're already backing off.
    fn enter_backoff(&mut self) {
        if self.backoff.is_none() {
            self.backoff =
                Some(create_exponential_backoff(self.min_retry_delay, self.max_retry_delay));
            self.slice_lookups_in_backoff_gauge.inc();
        }
    }

    /// Updates the state to indicate that we're no longer backing off.
    ///
    /// This is a no-op if we're not currently backing off.
    fn exit_backoff(&mut self) {
        if self.backoff.is_some() {
            self.backoff = None;
            self.slice_lookups_in_backoff_gauge.dec();
        }
    }
}

impl Drop for ReadScheduler {
    fn drop(&mut self) {
        // Ensure the backoff gauge is decremented when a scheduler is dropped while backing off.
        self.exit_backoff();
    }
}

/// Indicates the assignment generation known at the given address.
#[derive(Debug, PartialEq)]
struct RemoteKnownGeneration {
    /// The address of the remote server, or `None` for the default watch address.
    address_opt: Option<Uri>,
    /// The latest generation known to be held by that server.
    generation: Generation,
}

/// Tracks metadata for an outstanding read request.
#[derive(Debug)]
struct ReadState {
    op_id: u64,
    deadline: SystemTime,
    request_state: WatchRequestState,
}
