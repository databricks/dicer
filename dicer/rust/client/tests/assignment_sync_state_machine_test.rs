use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use tokio::sync::mpsc;
use tonic::Status;
use caching_rust_util::protocol_duration::ProtocolDuration;
use caching_rust_util::{caching_error_code, Clock};
use caching_rust_util_state_machine::{
    StateMachine,
    StateMachineDriver,
    StateMachineOutput,
};
use caching_rust_util_testing::fake_clock::FakeClock;
use dicer_rust_client::assignment_sync_state_machine::{
    AssignmentSyncStateMachine,
    DriverAction,
    Event,
    ReadFailure,
    ReadSuccess,
    SendRequestData,
};
use dicer_rust_client::{
    InternalClientConfig,
    SliceLookupConfig,
    SliceLookupConfigBuilder,
    WatchAddress,
    DEFAULT_WATCH_STUB_CACHE_TIME,
};
use dicer_rust_common::{
    Assignment,
    ClientRequest,
    ClientResponse,
    ClientType,
    Generation,
    Incarnation,
    Redirect,
    SubscriberData,
    SyncAssignmentState,
    TargetMetricLabels,
    UnixTimeVersion,
};
use dicer_rust_external_types::target::new_kubernetes_target;
use dicer_rust_external_types::{HighSliceKey, SliceKey, Target};
use dicer_rust_friend::Squid;
use dicer_rust_testing::data_helpers::test_squid;
use raf_metrics_testing::{
    get_counter_value,
    verify_encoded_counter,
    verify_encoded_gauge,
};

/// Test driver wrapper for AssignmentSyncStateMachine that records actions.
struct TestAssignmentSyncDriver {
    /// Sender for actions.
    action_sender: mpsc::UnboundedSender<DriverAction>,

    /// Receiver for actions emitted by the state machine.
    action_receiver: mpsc::UnboundedReceiver<DriverAction>,

    /// The state machine driver.
    driver: StateMachineDriver<AssignmentSyncStateMachine>,
}

impl TestAssignmentSyncDriver {
    /// Creates a new test driver with a fake clock.
    fn new(clock: Clock, config: InternalClientConfig) -> Self {
        // Create a mpsc channel to capture actions emitted by the state machine.
        let (action_sender, action_receiver) = mpsc::unbounded_channel();

        let default_watch_address: WatchAddress =
            config.watch_stub_manager_config().watch_address().clone();
        let state_machine = AssignmentSyncStateMachine::new(
            config.slice_lookup_config().clone(),
            &config.subscriber_debug_name,
            default_watch_address,
            clock.clone(),
        )
        .expect("state machine construction should succeed");

        let driver = StateMachineDriver::new(
            clock,
            state_machine,
            caching_error_code::AlertOwnerTeam::CachingTeam,
        );

        Self {
            action_sender,
            action_receiver,
            driver,
        }
    }

    /// Starts the state machine driver.
    fn start(&mut self) {
        let action_sender = self.action_sender.clone();
        let started: bool = self.driver.start(move |actions: Vec<DriverAction>| {
            for action in actions.into_iter() {
                action_sender.send(action).unwrap();
            }
        });
        assert!(started);
    }

    /// Sends an event to the state machine.
    fn handle_event(&self, event: Event) {
        self.driver.event_handler().handle_event(event);
    }

    /// Flushes the state machine by performing a read.
    async fn flush(&self) {
        self.driver.read(|_machine| ()).await;
    }

    /// Returns when the current watch address started being used.
    async fn get_watch_address_used_since(&self) -> SystemTime {
        self.driver
            .read(|machine| machine.watch_address_used_since())
            .await
    }

    /// Returns the current watch address of the state machine.
    async fn get_watch_address(&self) -> String {
        self.driver.read(|machine| machine.watch_address()).await
    }

    /// Returns the last successful heartbeat time of the state machine.
    async fn get_last_successful_heartbeat(&self) -> SystemTime {
        self.driver
            .read(|machine| machine.last_successful_heartbeat())
            .await
    }

    /// Drains all actions received so far.
    async fn drain_actions(&mut self) -> Vec<DriverAction> {
        self.flush().await;
        let mut actions = Vec::new();
        while let Ok(action) = self.action_receiver.try_recv() {
            actions.push(action);
        }
        actions
    }
}

/// Creates a test InternalClientConfig with the given target, watch RPC timeout, and rate
/// limiting flag.
fn create_test_config(
    target: Target,
    watch_rpc_timeout: Duration,
    enable_rate_limiting: bool,
) -> InternalClientConfig {
    let slice_lookup_config: SliceLookupConfig =
        SliceLookupConfigBuilder::new(ClientType::Clerk, target)
            .with_watch_rpc_timeout(watch_rpc_timeout)
            .unwrap()
            .with_min_retry_delay(Duration::from_millis(100))
            .with_max_retry_delay(Duration::from_secs(30))
            .with_enable_rate_limiting(enable_rate_limiting)
            .build();
    InternalClientConfig::new(
        slice_lookup_config,
        "test-clerk".to_string(),
        WatchAddress::from_address("http://localhost:8080"),
        /* tls_options= */ None,
        /* watch_from_data_plane= */ false,
        DEFAULT_WATCH_STUB_CACHE_TIME,
        /* source_ip= */ None,
    )
}

/// Create a test Assignment with the given generation.
fn create_test_assignment(generation: Generation) -> Result<Assignment, Status> {
    let resources: Vec<Arc<Squid>> = vec![Arc::new(test_squid(0)), Arc::new(test_squid(1))];

    Assignment::builder(/*is_frozen=*/ false, generation)?
        .add_slice_assignment(
            SliceKey::MIN,
            HighSliceKey::Infinity,
            &resources,
            generation,
            /*primary_rate_load_opt=*/ Some(15.7),
            /*subslice_annotations_by_resource=*/ HashMap::new(),
        )?
        .build()
}

/// Helper to create a ClientResponse with the given state and redirect.
fn create_response(
    sync_state: SyncAssignmentState,
    suggested_rpc_timeout: Duration,
    redirect: Redirect,
) -> ClientResponse {
    ClientResponse::new(
        sync_state,
        ProtocolDuration::try_from(suggested_rpc_timeout).unwrap(),
        redirect,
    )
}

/// Verifies the value of dicer_slice_lookups_in_backoff for the given target labels.
fn verify_slice_lookups_in_backoff(target: &Target, expected: i64) {
    let labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
    verify_encoded_gauge(
        "dicer_slice_lookups_in_backoff",
        "The number of SliceLookup instances that are currently backing off",
        &[
            ("targetCluster", labels.targetCluster.as_str()),
            ("targetName", labels.targetName.as_str()),
            ("targetInstanceId", labels.targetInstanceId.as_str()),
        ],
        expected,
    );
}

/// Verifies the value of dicer_client_watch_request_outcomes_total for the given target, request
/// state and response outcome.
fn verify_watch_request_outcomes(
    target: &Target,
    request_state: &str,
    response_outcome: &str,
    response_has_assignment: &str,
    expected: u64,
) {
    let labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
    verify_encoded_counter(
        "dicer_client_watch_request_outcomes_total",
        "Count of watch request outcomes for a Dicer client, labeled by the assignment state the \
         client attached to the request (requestState), how that request resolved \
         (responseOutcome), and whether the response carried an assignment \
         (responseHasAssignment, noResponse when no response arrived). Every request resolves into \
         exactly one outcome. dicer_client_watch_requests_total covers the same requests at the \
         more general gRPC level, while this metric provides the more detailed, internal \
         assignment-sync view.",
        &[
            ("targetCluster", labels.targetCluster.as_str()),
            ("targetName", labels.targetName.as_str()),
            ("targetInstanceId", labels.targetInstanceId.as_str()),
            ("clientType", &ClientType::Clerk.to_string()),
            ("requestState", request_state),
            ("responseOutcome", response_outcome),
            ("responseHasAssignment", response_has_assignment),
        ],
        expected,
    );
}

/// Returns the value of dicer_client_late_watch_responses_total for the given target, or `None`
/// when no late response has been counted.
fn late_watch_response_count(target: &Target) -> Option<u64> {
    let labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
    get_counter_value(
        "dicer_client_late_watch_responses_total",
        &[
            ("targetCluster", labels.targetCluster.as_str()),
            ("targetName", labels.targetName.as_str()),
            ("targetInstanceId", labels.targetInstanceId.as_str()),
            ("clientType", &ClientType::Clerk.to_string()),
        ],
    )
}

/// Returns the value of dicer_client_watch_request_outcomes_total for the given target, request
/// state and response outcome, or `None` when that bucket has never been incremented.
fn watch_request_outcome_count(
    target: &Target,
    request_state: &str,
    response_outcome: &str,
    response_has_assignment: &str,
) -> Option<u64> {
    let labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
    get_counter_value(
        "dicer_client_watch_request_outcomes_total",
        &[
            ("targetCluster", labels.targetCluster.as_str()),
            ("targetName", labels.targetName.as_str()),
            ("targetInstanceId", labels.targetInstanceId.as_str()),
            ("clientType", &ClientType::Clerk.to_string()),
            ("requestState", request_state),
            ("responseOutcome", response_outcome),
            ("responseHasAssignment", response_has_assignment),
        ],
    )
}

#[tokio::test]
async fn test_response_for_superseded_request_is_counted_as_late_response() {
    // Test plan: Verify a response arriving for a request that already timed out is counted as a
    // late response rather than as a second outcome for that request. The `timedOut` outcome
    // itself is covered end to end in `SliceLookupSuiteBase`; only answering one specific request
    // needs the state machine, as follows:
    //    1. Leave the first request unanswered until its internal deadline passes, and verify it is
    //       recorded as `noAssignment`/`timedOut` and that no late response is counted yet.
    //    2. Let the backoff retry go out, deliver a response for the superseded request, and verify
    //       it lands in the late response counter and adds no further outcome.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock: FakeClock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let target = Target::new("test-target-timed-out-outcome").unwrap();
    let config: InternalClientConfig = create_test_config(target.clone(), watch_rpc_timeout, false);

    // Wait long enough for the first backoff-delayed retry to become eligible and be emitted.
    let retry_delay: Duration = config.slice_lookup_config().min_retry_delay * 2;

    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    let first_op_id: u64 = match actions.last() {
        Some(DriverAction::SendRequest(data)) => {
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(Generation::EMPTY)
            );
            data.op_id
        }
        _ => panic!("Expected SendRequest action"),
    };

    fake_clock.advance(watch_rpc_timeout);
    driver.drain_actions().await;
    verify_watch_request_outcomes(&target, "noAssignment", "timedOut", "noResponse", 1);
    assert_eq!(late_watch_response_count(&target), None);

    // The retry supersedes the timed-out request, so a late response to it is counted as a late
    // response instead of as another outcome for that request.
    fake_clock.advance(retry_delay);
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(matches!(actions.last(), Some(DriverAction::SendRequest(_))));
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: first_op_id,
        response: create_response(
            SyncAssignmentState::KnownGeneration(Generation::EMPTY),
            watch_rpc_timeout,
            Redirect::EMPTY,
        ),
    })));
    driver.drain_actions().await;
    assert_eq!(watch_request_outcome_count(&target, "noAssignment", "inSync", "false"), None);
    verify_watch_request_outcomes(&target, "noAssignment", "timedOut", "noResponse", 1);
    assert_eq!(late_watch_response_count(&target), Some(1));
}

#[tokio::test]
async fn test_failure_for_superseded_request_is_not_counted() {
    // Test plan: Verify a failure arriving for a request that already timed out is not counted. The
    // `rpcError` outcome itself is covered end to end in `SliceLookupSuiteBase`; only failing one
    // specific request needs the state machine, as follows:
    //    1. Leave the first request unanswered until its internal deadline passes, and verify it is
    //       recorded as `noAssignment`/`timedOut`.
    //    2. Let the backoff retry go out, fail the superseded request, and verify no further
    //       outcome is counted.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock: FakeClock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let target = Target::new("test-target-superseded-failure").unwrap();
    let config: InternalClientConfig = create_test_config(target.clone(), watch_rpc_timeout, false);

    // Wait long enough for the first backoff-delayed retry to become eligible and be emitted.
    let retry_delay: Duration = config.slice_lookup_config().min_retry_delay * 2;

    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    let first_op_id: u64 = match actions.last() {
        Some(DriverAction::SendRequest(data)) => data.op_id,
        _ => panic!("Expected SendRequest action"),
    };

    fake_clock.advance(watch_rpc_timeout);
    driver.drain_actions().await;
    verify_watch_request_outcomes(&target, "noAssignment", "timedOut", "noResponse", 1);

    // The retry supersedes the timed-out request, so its RPC failing later is not counted.
    fake_clock.advance(retry_delay);
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(matches!(actions.last(), Some(DriverAction::SendRequest(_))));
    driver.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
        op_id: first_op_id,
        error: Status::unavailable("connection refused"),
    })));
    driver.drain_actions().await;
    assert_eq!(
        watch_request_outcome_count(&target, "noAssignment", "rpcError", "noResponse"),
        None
    );
    verify_watch_request_outcomes(&target, "noAssignment", "timedOut", "noResponse", 1);
    // A failure is not a response, so it is not counted as a late response either.
    assert_eq!(late_watch_response_count(&target), None);
}

#[tokio::test]
async fn test_state_machine_deadline_exceeded() {
    // Test plan: Verify that if the AssignmentSyncStateMachine doesn't get a response by the
    // deadline, it will hedge and retry with backoff delay. Do this by first setting up a redirect,
    // verifying that a request is sent to the redirected address, and then simulate a timeout of
    // the redirected request. At the deadline there should be no immediate retry; after backoff
    // delay, we should retry using the default address. Then, if we later get back a successful
    // response to the original request, it will be incorporated into the state machine.

    // Use a fake clock with an arbitrary start time.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let target = Target::new("test-target-deadline").unwrap();
    let config: InternalClientConfig = create_test_config(target.clone(), watch_rpc_timeout, false);
    let default_watch_address: String = config
        .watch_stub_manager_config()
        .watch_address()
        .to_string();

    // Wait long enough for the first backoff-delayed retry to become eligible and be emitted.
    let retry_delay: Duration = config.slice_lookup_config().min_retry_delay * 2;

    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    // Initially, verify that there is a single SendRequest action with empty redirect address and
    // empty known generation.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    assert!(matches!(actions[0], DriverAction::SendRequest(_)));

    let first_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(first_request.redirect, Redirect::EMPTY);
    assert_eq!(
        &first_request.sync_assignment_state,
        &SyncAssignmentState::KnownGeneration(Generation::EMPTY)
    );

    // Verify that the watch_address, watch_address_used_since and last_successful_heartbeat are
    // updated to the initial values.
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, start_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);

    // Advance the clock a bit so that we can verify the watch_address_used_since and
    // last_successful_heartbeat get updated.
    fake_clock.advance(Duration::from_secs(1));
    let expected_redirect_success_time: SystemTime = start_time + Duration::from_secs(1);

    // Inject a response with a redirect. We will test later that after the request times out, we
    // send the next request to the default address.
    let redirect_uri: tonic::transport::Uri = "http://fake-redirect:9090".parse().unwrap();
    let redirect: Redirect = Redirect::new(Some(redirect_uri.clone())).expect("valid redirect");
    let response: ClientResponse = create_response(
        SyncAssignmentState::KnownGeneration(Generation::EMPTY),
        watch_rpc_timeout,
        redirect.clone(),
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: first_request.op_id,
        response,
    })));

    // The state machine should send a request to the redirected address.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    let redirected_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(redirected_request.redirect, redirect, "Request should be sent to redirect address");
    assert_eq!(
        &redirected_request.sync_assignment_state,
        &SyncAssignmentState::KnownGeneration(Generation::EMPTY)
    );

    // Verify that the watch_address, watch_address_used_since and last_successful_heartbeat are
    // updated to the expected values after the redirect success.
    assert_eq!(driver.get_watch_address().await, redirect_uri.to_string());
    assert_eq!(driver.get_watch_address_used_since().await, expected_redirect_success_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, expected_redirect_success_time);

    // The request deadline is `watchRpcTimeout`. Advancing the clock less than that shouldn't
    // trigger retry.
    fake_clock.advance(watch_rpc_timeout - Duration::from_millis(100));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty(), "No actions should be generated before deadline");

    // Advancing to the deadline should enter backoff, but should not create another SendRequest
    // immediately.
    verify_slice_lookups_in_backoff(&target, 0);
    fake_clock.advance(Duration::from_millis(100));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(
        actions.is_empty(),
        "No actions should be generated immediately at deadline; retry should be backoff-delayed"
    );
    verify_slice_lookups_in_backoff(&target, 1);

    // Advance enough for the backoff retry to be scheduled and emitted.
    fake_clock.advance(retry_delay);
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    assert!(matches!(actions[0], DriverAction::SendRequest(_)));

    let fallback_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    // The fallback request should go to the default address.
    assert_eq!(
        fallback_request.redirect,
        Redirect::EMPTY,
        "Fallback request should go to default address"
    );

    // Compute the expected fallback retry time.
    let fallback_retry_time: SystemTime =
        expected_redirect_success_time + watch_rpc_timeout + retry_delay;

    // Verify that the driver falls back to the default watch address and updates
    // watch_address_used_since, while last_successful_heartbeat is unchanged.
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, fallback_retry_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, expected_redirect_success_time);

    // Advance the clock a bit so that we can verify the last_successful_heartbeat gets updated.
    fake_clock.advance(Duration::from_secs(1));

    // Now, try to send a successful response to an old request. A successful response with
    // `KnownAssignment` with a newer generation, and a redirect with the same generation, should be
    // incorporated. The new assignment will trigger `DriverAction.UseAssignment`, but we shouldn't
    // try to send another request. When we send the next request though, the redirect should be
    // used.
    //
    // We use a distinct `stale_redirect` here so that the final assertion below can confirm the
    // next request carries the redirect from the latest response (`response3`), not this stale
    // one.
    let stale_redirect_uri: tonic::transport::Uri = "http://stale-redirect:9090".parse().unwrap();
    let stale_redirect: Redirect = Redirect::new(Some(stale_redirect_uri)).expect("valid redirect");
    let incarnation: Incarnation = Incarnation::new(2).unwrap();
    let asn_generation: Generation =
        Generation::new(incarnation, UnixTimeVersion::from_unix_millis(6).unwrap());
    let assignment: Assignment = create_test_assignment(asn_generation).unwrap();
    let response2: ClientResponse = create_response(
        SyncAssignmentState::KnownAssignment(assignment.to_diff(Generation::EMPTY).unwrap()),
        watch_rpc_timeout,
        stale_redirect,
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: Some(redirect_uri.clone()),
        op_id: redirected_request.op_id,
        response: response2,
    })));

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    assert!(matches!(actions[0], DriverAction::UseAssignment(_)));

    let use_assignment_action: &Assignment = match &actions[0] {
        DriverAction::UseAssignment(assignment) => assignment,
        _ => panic!("Expected UseAssignment action"),
    };
    assert_eq!(use_assignment_action, &assignment);

    let expected_retry_success_time: SystemTime = fallback_retry_time + Duration::from_secs(1);
    // Verify that last_successful_heartbeat is updated to the expected value, while
    // watch_address_used_since stays on the fallback retry time.
    assert_eq!(driver.get_watch_address_used_since().await, fallback_retry_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, expected_retry_success_time);

    // Send failed responses: one with invalid, newer `opId`, the other with an older request. A
    // failed response that doesn't correspond to the last request should be ignored.
    driver.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
        op_id: fallback_request.op_id + 10,
        error: Status::deadline_exceeded("timeout"),
    })));
    driver.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
        op_id: redirected_request.op_id,
        error: Status::deadline_exceeded("timeout"),
    })));

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty(), "Invalid/old failures should be ignored");
    assert_eq!(driver.get_watch_address_used_since().await, fallback_retry_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, expected_retry_success_time);

    // Inject a response to the latest request. Verify that the new request that is sent uses
    // `asnGeneration` and `redirect.addressOpt`.
    let response3: ClientResponse = create_response(
        SyncAssignmentState::KnownGeneration(Generation::EMPTY),
        watch_rpc_timeout,
        redirect.clone(),
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: fallback_request.op_id,
        response: response3,
    })));

    // Verify that the new request uses the assignment generation and redirect address.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    assert!(matches!(actions[0], DriverAction::SendRequest(_)));

    let final_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(
        &final_request.sync_assignment_state,
        &SyncAssignmentState::KnownGeneration(asn_generation),
        "Request should include known generation"
    );
    assert_eq!(final_request.redirect, redirect, "Request should use redirect address");
    // Verify that the watch address is the redirected address.
    assert_eq!(driver.get_watch_address().await, redirect_uri.to_string());
}

#[tokio::test]
async fn test_assignment_sync_state_machine_event_cancellation_requested() {
    // Test plan: Verify that when the state machine receives a `CancellationRequested` event, it
    // stops generating any actions and decrements the active lookup gauge only once, as follows:
    // - Use the same clock to create another `active_driver` which will not be cancelled, start
    //   both drivers, and wait for both to send the initial watch requests.
    // - Cancel the `driver`.
    // - Trigger a `ReadSuccessReceived` with an empty generation and a redirect for `driver` and
    //   then `active_driver`. Verify that only the latter generates a new redirect request.
    // - Advance the clock to the redirected request deadline and verify that the active driver
    //   enters backoff without retrying immediately.
    // - Advance the clock past backoff delay and verify that only the active driver generates a
    //   retry request.
    // - Trigger a `ReadSuccessReceived` with a valid assignment. Verify that only the active
    //   driver generates a `UseAssignment` action.
    // - Trigger a `ReadFailureReceived` and advance the clock beyond backoff. Verify that only the
    //   active driver generates a retry request.

    // Use a fake clock with an arbitrary start time.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(20_000);
    let fake_clock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let target = Target::new("test-target-cancellation").unwrap();
    let config: InternalClientConfig = create_test_config(target.clone(), watch_rpc_timeout, false);
    let default_watch_address: String = config
        .watch_stub_manager_config()
        .watch_address()
        .to_string();

    // Wait long enough for the first backoff-delayed retry to become eligible and be emitted.
    let retry_delay: Duration = config.slice_lookup_config().min_retry_delay * 2;

    // Setup: Create a driver which will be cancelled.
    let mut driver = TestAssignmentSyncDriver::new(clock.clone(), config.clone());
    // Setup: Create another driver which will not be cancelled and will be always active.
    let mut active_driver = TestAssignmentSyncDriver::new(clock.clone(), config.clone());

    let verify_active_lookups = |expected: i64| {
        let labels: TargetMetricLabels = TargetMetricLabels::from_target(&target);
        verify_encoded_gauge(
            "dicer_client_num_active_slice_lookups",
            "The number of active slice lookups in this process",
            &[
                ("targetCluster", labels.targetCluster.as_str()),
                ("targetName", labels.targetName.as_str()),
                ("targetInstanceId", labels.targetInstanceId.as_str()),
                ("clientType", "clerk"),
            ],
            expected,
        );
    };

    // Setup: Start both drivers, and wait for the first watch requests from both.
    driver.start();
    active_driver.start();

    let actions = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    let active_actions = active_driver.drain_actions().await;
    assert_eq!(active_actions.len(), 1);
    verify_active_lookups(2);

    let first_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };

    // Verify that the watch_address, watch_address_used_since and last_successful_heartbeat are
    // updated to the initial values for both drivers.
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, start_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);
    assert_eq!(active_driver.get_watch_address().await, default_watch_address);
    assert_eq!(active_driver.get_watch_address_used_since().await, start_time);
    assert_eq!(active_driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);

    // Setup: Cancel the `driver`.
    driver.handle_event(Event::CancellationRequested);
    driver.flush().await;
    verify_active_lookups(1);
    driver.handle_event(Event::CancellationRequested);
    driver.flush().await;
    verify_active_lookups(1);

    // Advance the clock a bit so that we can verify that the redirect success time changes.
    fake_clock.advance(Duration::from_secs(1));
    let redirected_success_time = start_time + Duration::from_secs(1);

    // Setup: For both drivers, trigger a `ReadSuccessReceived` with a response with an empty
    // assignment and a redirect.
    let redirect_uri: tonic::transport::Uri = "http://fake-redirect:9090".parse().unwrap();
    let redirect: Redirect = Redirect::new(Some(redirect_uri.clone())).expect("valid redirect");
    let response_for_driver: ClientResponse = create_response(
        SyncAssignmentState::KnownGeneration(Generation::EMPTY),
        watch_rpc_timeout,
        redirect.clone(),
    );
    let response_for_active_driver: ClientResponse = create_response(
        SyncAssignmentState::KnownGeneration(Generation::EMPTY),
        watch_rpc_timeout,
        redirect.clone(),
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: first_request.op_id,
        response: response_for_driver,
    })));
    active_driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: first_request.op_id,
        response: response_for_active_driver,
    })));

    // Verify: `driver` should not send any new requests while `active_driver` should send a second
    // request to the redirected address.
    let actions = driver.drain_actions().await;
    assert!(actions.is_empty(), "Cancelled driver should not generate actions");

    let active_actions = active_driver.drain_actions().await;
    assert_eq!(active_actions.len(), 1);
    let redirected_request: &SendRequestData = match &active_actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(redirected_request.redirect, redirect);

    // Verify that the watch_address, watch_address_used_since and last_successful_heartbeat are
    // updated to the expected values after the redirect success, only for the active driver.
    assert_eq!(active_driver.get_watch_address().await, redirect_uri.to_string());
    assert_eq!(active_driver.get_watch_address_used_since().await, redirected_success_time);
    assert_eq!(active_driver.get_last_successful_heartbeat().await, redirected_success_time);
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, start_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);

    // Flush events before advancing time so they're processed with correct timestamp.
    driver.flush().await;
    active_driver.flush().await;

    // Setup: Advance to the deadline. The active driver should enter backoff, but should not
    // emit a retry immediately.
    verify_slice_lookups_in_backoff(&target, 0);
    fake_clock.advance(watch_rpc_timeout);
    // Verify: `driver` should not send any new requests while `active_driver` should also not have
    // sent a retry yet (it is in backoff).
    let actions = driver.drain_actions().await;
    assert!(actions.is_empty(), "Cancelled driver should not generate retry actions");
    let active_actions = active_driver.drain_actions().await;
    assert!(
        active_actions.is_empty(),
        "Active driver should not retry immediately at deadline; retry should be backoff-delayed"
    );
    verify_slice_lookups_in_backoff(&target, 1);

    // Advance enough for backoff retry to be emitted.
    fake_clock.advance(retry_delay);

    // Verify: `driver` should not send any new requests while `active_driver` should send a retry
    // request.
    let actions = driver.drain_actions().await;
    assert!(actions.is_empty(), "Cancelled driver should not generate retry actions");

    let active_actions = active_driver.drain_actions().await;
    assert_eq!(active_actions.len(), 1);
    let retry_request: &SendRequestData = match &active_actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };

    // Compute the expected fallback retry time.
    let fallback_retry_time: SystemTime = redirected_success_time + watch_rpc_timeout + retry_delay;

    // Verify that the active driver falls back to the default watch address and updates
    // watch_address_used_since, while last_successful_heartbeat is unchanged.
    assert_eq!(active_driver.get_watch_address().await, default_watch_address);
    assert_eq!(active_driver.get_watch_address_used_since().await, fallback_retry_time);
    assert_eq!(active_driver.get_last_successful_heartbeat().await, redirected_success_time);
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, start_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);

    // Advance the clock a bit so that we can verify that last_successful_heartbeat get updated.
    fake_clock.advance(Duration::from_secs(1));

    // Setup: For both drivers, trigger a `ReadSuccessReceived` with a response which has a valid
    // assignment.
    let incarnation: Incarnation = Incarnation::new(2).unwrap();
    let asn_generation: Generation =
        Generation::new(incarnation, UnixTimeVersion::from_unix_millis(6).unwrap());
    let assignment: Assignment = create_test_assignment(asn_generation).unwrap();
    let response2_for_driver: ClientResponse = create_response(
        SyncAssignmentState::KnownAssignment(assignment.to_diff(Generation::EMPTY).unwrap()),
        watch_rpc_timeout,
        Redirect::EMPTY,
    );
    let response2_for_active_driver: ClientResponse = create_response(
        SyncAssignmentState::KnownAssignment(assignment.to_diff(Generation::EMPTY).unwrap()),
        watch_rpc_timeout,
        Redirect::EMPTY,
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: redirected_request.op_id,
        response: response2_for_driver,
    })));
    active_driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: redirected_request.op_id,
        response: response2_for_active_driver,
    })));

    // Verify: `driver` should not generate any actions while `active_driver` should generate a
    // `UseAssignment` action.
    let actions = driver.drain_actions().await;
    assert!(actions.is_empty(), "Cancelled driver should not generate UseAssignment actions");

    let active_actions = active_driver.drain_actions().await;
    assert_eq!(active_actions.len(), 1);
    assert!(
        matches!(active_actions[0], DriverAction::UseAssignment(_)),
        "Active driver should generate UseAssignment action"
    );

    // Compute the expected retry success time.
    let expected_retry_success_time: SystemTime = fallback_retry_time + Duration::from_secs(1);

    // Verify that last_successful_heartbeat is updated to the expected value for the active driver,
    // while the watch address stays on the fallback default address.
    assert_eq!(active_driver.get_watch_address().await, default_watch_address);
    assert_eq!(active_driver.get_watch_address_used_since().await, fallback_retry_time);
    assert_eq!(active_driver.get_last_successful_heartbeat().await, expected_retry_success_time);
    assert_eq!(driver.get_watch_address().await, default_watch_address);
    assert_eq!(driver.get_watch_address_used_since().await, start_time);
    assert_eq!(driver.get_last_successful_heartbeat().await, SystemTime::UNIX_EPOCH);

    // Setup: For both drivers, trigger a `ReadFailureReceived`.
    driver.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
        op_id: retry_request.op_id,
        error: Status::deadline_exceeded("timeout"),
    })));
    active_driver.handle_event(Event::ReadFailureReceived(Box::new(ReadFailure {
        op_id: retry_request.op_id,
        error: Status::deadline_exceeded("timeout"),
    })));

    // Flush events before advancing time so they're processed with correct timestamp.
    driver.flush().await;
    active_driver.flush().await;

    // Verify: `driver` should not send any more requests while `active_driver` should send a retry
    // request after advancing the clock beyond the backoff period.
    fake_clock.advance(Duration::from_hours(1));

    let actions = driver.drain_actions().await;
    assert!(actions.is_empty(), "Cancelled driver should not generate retry actions after backoff");

    let active_actions = active_driver.drain_actions().await;
    assert_eq!(active_actions.len(), 1);
    assert!(
        matches!(active_actions[0], DriverAction::SendRequest(_)),
        "Active driver should generate retry SendRequest after backoff"
    );
}

#[test]
fn test_assignment_sync_state_machine_event_cancellation_requested_when_retry_is_due() {
    // Test plan: Verify that cancellation emits no actions or wakeup when a failed watch retry
    // is due, and that subsequent failures and advances remain inert.
    let system_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(20_000);
    let fake_clock: FakeClock = FakeClock::create(system_time);
    let instant: Instant = fake_clock.instant();
    let target: Target = Target::new("test-cancel-due-retry").unwrap();
    let config: InternalClientConfig = create_test_config(target, Duration::from_secs(5), false);
    let default_watch_address: WatchAddress =
        config.watch_stub_manager_config().watch_address().clone();
    let mut state_machine: AssignmentSyncStateMachine = AssignmentSyncStateMachine::new(
        config.slice_lookup_config().clone(),
        &config.subscriber_debug_name,
        default_watch_address,
        fake_clock.into_clock(),
    )
    .expect("state machine construction should succeed");
    let initial_output: StateMachineOutput<DriverAction> =
        state_machine.advance(instant, system_time, vec![]);
    assert_eq!(initial_output.actions().len(), 1);
    let op_id: u64 = match &initial_output.actions()[0] {
        DriverAction::SendRequest(request) => request.op_id,
        _ => panic!("Expected SendRequest action"),
    };
    let failure_output: StateMachineOutput<DriverAction> = state_machine.advance(
        instant,
        system_time,
        vec![Event::ReadFailureReceived(Box::new(ReadFailure {
            op_id,
            error: Status::unavailable("watch failed"),
        }))],
    );
    assert!(failure_output.actions().is_empty());
    let retry_time: Instant = failure_output
        .next_time_opt()
        .expect("retry should be scheduled");
    assert!(retry_time > instant);
    // The state machine schedules on wall-clock time, so move the wall clock by the same amount.
    let retry_system_time: SystemTime = system_time + retry_time.duration_since(instant);

    // Deliver cancellation before advancing the due retry.
    let cancel_output: StateMachineOutput<DriverAction> =
        state_machine.advance(retry_time, retry_system_time, vec![Event::CancellationRequested]);
    assert!(cancel_output.actions().is_empty());
    assert_eq!(cancel_output.next_time_opt(), None);
    let later_output: StateMachineOutput<DriverAction> = state_machine.advance(
        retry_time,
        retry_system_time,
        vec![Event::ReadFailureReceived(Box::new(ReadFailure {
            op_id,
            error: Status::unavailable("late failure"),
        }))],
    );
    assert!(later_output.actions().is_empty());
    assert_eq!(later_output.next_time_opt(), None);
    let advance_output: StateMachineOutput<DriverAction> =
        state_machine.advance(retry_time, retry_system_time, vec![]);
    assert!(advance_output.actions().is_empty());
    assert_eq!(advance_output.next_time_opt(), None);
}

#[test]
fn test_assignment_sync_state_machine_event_cancellation_requested_in_batch() {
    // Test plan: Verify that cancellation preserves assignment actions from earlier events in
    // the batch, ignores later events, and schedules neither a watch request nor a wakeup.
    let system_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(20_000);
    let fake_clock: FakeClock = FakeClock::create(system_time);
    let instant: Instant = fake_clock.instant();
    let target: Target = Target::new("test-cancel-batch").unwrap();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let config: InternalClientConfig = create_test_config(target, watch_rpc_timeout, false);
    let default_watch_address: WatchAddress =
        config.watch_stub_manager_config().watch_address().clone();
    let mut state_machine: AssignmentSyncStateMachine = AssignmentSyncStateMachine::new(
        config.slice_lookup_config().clone(),
        &config.subscriber_debug_name,
        default_watch_address,
        fake_clock.into_clock(),
    )
    .expect("state machine construction should succeed");
    let initial_output: StateMachineOutput<DriverAction> =
        state_machine.advance(instant, system_time, vec![]);
    assert_eq!(initial_output.actions().len(), 1);
    let op_id: u64 = match &initial_output.actions()[0] {
        DriverAction::SendRequest(request) => request.op_id,
        _ => panic!("Expected SendRequest action"),
    };
    let incarnation: Incarnation = Incarnation::new(2).unwrap();
    let assignments: Vec<Assignment> = (1..=3)
        .map(|version: i64| -> Assignment {
            create_test_assignment(Generation::new(
                incarnation,
                UnixTimeVersion::from_unix_millis(version).unwrap(),
            ))
            .unwrap()
        })
        .collect();
    let read_success = |assignment: &Assignment| -> Event {
        Event::ReadSuccessReceived(Box::new(ReadSuccess {
            address_opt: None,
            op_id,
            response: create_response(
                SyncAssignmentState::KnownAssignment(
                    assignment.to_diff(Generation::EMPTY).unwrap(),
                ),
                watch_rpc_timeout,
                Redirect::EMPTY,
            ),
        }))
    };
    let output: StateMachineOutput<DriverAction> = state_machine.advance(
        instant,
        system_time,
        vec![
            read_success(&assignments[0]),
            read_success(&assignments[1]),
            Event::CancellationRequested,
            read_success(&assignments[2]),
        ],
    );
    assert_eq!(output.actions().len(), 2);
    for (action, expected) in output.actions().iter().zip(&assignments[..2]) {
        match action {
            DriverAction::UseAssignment(assignment) => assert_eq!(assignment.as_ref(), expected),
            _ => panic!("Expected UseAssignment action"),
        }
    }
    assert_eq!(output.next_time_opt(), None);
    let later_output: StateMachineOutput<DriverAction> =
        state_machine.advance(instant + watch_rpc_timeout, system_time + watch_rpc_timeout, vec![]);
    assert!(later_output.actions().is_empty());
    assert_eq!(later_output.next_time_opt(), None);
}

#[tokio::test]
async fn test_request_containing_assignment_for_different_target_ignored() {
    // Test plan: verify that a new sync state machine does not erroneously incorporate the
    // assignment for a target which it does not own, even if it has no assignment itself.

    // Use fixed timestamps generated by a fake clock to avoid non-deterministic actions requested
    // by the state machine (will hedge requests if too much time elapses before a response).
    let uri1 = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01";
    let target = new_kubernetes_target(uri1, "test-target").unwrap();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);
    let config: InternalClientConfig = create_test_config(target.clone(), watch_rpc_timeout, false);

    let fake_clock = FakeClock::create(SystemTime::now());
    let clock: Clock = fake_clock.clone().into_clock();
    let mut driver = TestAssignmentSyncDriver::new(clock.clone(), config);
    driver.start();

    // Drain initial SendRequest action produced when state machine starts.
    let initial_actions = driver.drain_actions().await;
    assert_eq!(initial_actions.len(), 1);
    assert!(matches!(initial_actions[0], DriverAction::SendRequest(_)));

    // Send a request containing an assignment for a different target name. Despite not having any
    // assignment, the state machine should not request that the driver incorporate the assignment.
    let not_served_target = new_kubernetes_target(uri1, "other-target").unwrap();
    let incarnation: Incarnation = Incarnation::new(3).unwrap();
    let assignment1: Assignment = create_test_assignment(Generation::new(
        incarnation,
        UnixTimeVersion::from_unix_millis(42).unwrap(),
    ))
    .unwrap();

    driver.handle_event(Event::WatchRequestReceived(Arc::new(
        ClientRequest::new(
            not_served_target,
            SyncAssignmentState::KnownAssignment(assignment1.to_diff(Generation::EMPTY).unwrap()),
            "another-client",
            watch_rpc_timeout,
            SubscriberData::Clerk,
            /* supports_serialized_assignment */ true,
            None,
            /* alternative_target_opt */ None,
            /* cluster_uri_opt */ None,
            /* region_uri_opt */ None,
        )
        .unwrap(),
    )));

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty(), "Not-served target should not produce any actions");

    // On the other hand, sending the same assignment with a matching target should be incorporated.
    driver.handle_event(Event::WatchRequestReceived(Arc::new(
        ClientRequest::new(
            target.clone(),
            SyncAssignmentState::KnownAssignment(assignment1.to_diff(Generation::EMPTY).unwrap()),
            "another-client",
            watch_rpc_timeout,
            SubscriberData::Clerk,
            /* supports_serialized_assignment */ true,
            None,
            /* alternative_target_opt */ None,
            /* cluster_uri_opt */ None,
            /* region_uri_opt */ None,
        )
        .unwrap(),
    )));

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::UseAssignment(assignment) => {
            assert_eq!(assignment.generation(), assignment1.generation());
        }
        _ => panic!("Expected UseAssignment action"),
    }

    // Sending a newer assignment for a target with the same name but different cluster (which is
    // still served) should also be incorporated.
    let assignment2: Assignment = create_test_assignment(Generation::new(
        incarnation,
        UnixTimeVersion::from_unix_millis(43).unwrap(),
    ))
    .unwrap();

    let uri2 = "kubernetes-cluster:test-env/cloud1/public/region1/clustertype1/kjfna2";
    let served_target = new_kubernetes_target(uri2, "test-target").unwrap();

    driver.handle_event(Event::WatchRequestReceived(Arc::new(
        ClientRequest::new(
            served_target,
            SyncAssignmentState::KnownAssignment(assignment2.to_diff(Generation::EMPTY).unwrap()),
            "another-client",
            watch_rpc_timeout,
            SubscriberData::Clerk,
            /* supports_serialized_assignment */ true,
            None,
            /* alternative_target_opt */ None,
            /* cluster_uri_opt */ None,
            /* region_uri_opt */ None,
        )
        .unwrap(),
    )));

    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::UseAssignment(assignment) => {
            assert_eq!(assignment.generation(), assignment2.generation());
        }
        _ => panic!("Expected UseAssignment action"),
    }
}

#[tokio::test]
async fn test_server_can_extend_watch_rpc_timeout_beyond_initial_config() {
    // Test plan: Verify that the watch RPC deadline is dynamic — when a server
    // response carries a `suggested_rpc_timeout` larger than the initial
    // `config.watch_rpc_timeout`, that larger value is used as the next SendRequest's
    // `watch_rpc_timeout`, and the per-RPC deadline (`SendRequestData.watch_rpc_timeout
    // + DEADLINE_BUFFER`, set by `perform_request` via `Request::set_timeout`)
    // grows past what any fixed channel-level cap derived from the initial
    // config would allow. Pins the F1 invariant: the watch stub must not bake
    // a channel-level timeout sized from the *initial* watch_rpc_timeout
    // because the hanging-get protocol allows the server to extend it
    // arbitrarily upward (`suggested_rpc_timeout` is clamped only on the
    // lower bound by `MIN_WATCH_RPC_TIMEOUT`).
    //
    // Mechanics: start the state machine with `initial = 5s`; verify first
    // SendRequest carries 5s; feed back a response suggesting 30s; verify
    // the next SendRequest carries 30s. The 30s > 15s margin matches the
    // pre-fix channel cap (`initial + DEADLINE_BUFFER`), so a regression
    // that re-introduces a fixed channel cap would surface as a real-world
    // cancel at 15s while the per-RPC deadline is still asking for 40s.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();
    let initial_timeout: Duration = Duration::from_secs(5);
    let extended_timeout: Duration = Duration::from_secs(30);
    let target = Target::new("test-target-extended-timeout").unwrap();
    let config: InternalClientConfig = create_test_config(target.clone(), initial_timeout, false);

    // Wait long enough for the first backoff-delayed retry to become eligible and be emitted.
    let retry_delay: Duration = config.slice_lookup_config().min_retry_delay * 2;

    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    // First SendRequest carries the initial timeout from config.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    let first_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(
        first_request.watch_rpc_timeout, initial_timeout,
        "initial SendRequest must carry config.watch_rpc_timeout"
    );
    let first_op_id = first_request.op_id;

    // Feed back a response with a server-extended timeout. No redirect, so the
    // next request stays on the default address.
    let response: ClientResponse = create_response(
        SyncAssignmentState::KnownGeneration(Generation::EMPTY),
        extended_timeout,
        Redirect::EMPTY,
    );
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: first_op_id,
        response,
    })));

    // The next SendRequest must carry the server-suggested 30s, not the 5s
    // initial. Any regression that pins the per-RPC deadline (or a derived
    // channel cap) to the initial config would fail this assertion.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    let extended_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(
        extended_request.watch_rpc_timeout, extended_timeout,
        "SendRequest after server-suggested extension must propagate the new timeout"
    );

    // The request timeout is now `extended_timeout`. Advancing the clock less than that shouldn't
    // trigger backoff.
    fake_clock.advance(extended_timeout - Duration::from_millis(1));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty(), "No actions should be generated before deadline");
    verify_slice_lookups_in_backoff(&target, 0);

    // Advancing to the deadline should enter backoff, but should not send a new request
    // immediately.
    fake_clock.advance(Duration::from_millis(1));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(
        actions.is_empty(),
        "No actions should be generated immediately at deadline; retry should be backoff-delayed"
    );
    verify_slice_lookups_in_backoff(&target, 1);

    // Advance enough for the backoff retry to be scheduled and emitted.
    fake_clock.advance(retry_delay);
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    let retry_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    // Verify: retry request timeout is still `extended_timeout`.
    assert_eq!(retry_request.watch_rpc_timeout, extended_timeout);
}

#[tokio::test]
async fn test_watch_requests_rate_limit() {
    // Test plan: Verify that the watch request rate limiting allows a burst of 2 requests whenever
    // the bucket is full, then refills at a rate of 1 token per second:
    // - At time 0s: Send 2 rapid requests (exhausts the initial 2 tokens).
    // - Verify that a 3rd request at time 0s is rate-limited.
    // - At time 0.5s: Only 0.5 tokens have refilled, so a 3rd request is still rate-limited.
    // - At time 1s: 1 token has refilled, so a 3rd request is allowed.
    // - Verify that a 4th request immediately after the 3rd is rate-limited.
    // - At time 2s: Another token has refilled, so a 4th request is allowed.
    // - At time 4s: After 2 seconds of no activity, verify that a burst of 2 requests is allowed.

    // Use a fake clock with an arbitrary start time.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();

    let target = Target::new("test-target-rate-limit").unwrap();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);

    // Setup: Create a config with rate limiting enabled, and a `TestAssignmentSyncDriver`.
    let config: InternalClientConfig = create_test_config(target, watch_rpc_timeout, true);
    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    // Setup: Create an assignment to use in responses.
    let incarnation: Incarnation = Incarnation::new(1).unwrap();
    let asn_generation: Generation =
        Generation::new(incarnation, UnixTimeVersion::from_unix_millis(0).unwrap());
    let assignment: Assignment = create_test_assignment(asn_generation).unwrap();

    // Setup: First response includes the full assignment.
    let first_response: ClientResponse = create_response(
        SyncAssignmentState::KnownAssignment(assignment.to_diff(Generation::EMPTY).unwrap()),
        watch_rpc_timeout,
        Redirect::EMPTY,
    );

    // Setup: Closure for subsequent responses which only include the generation (no assignment
    // changes).
    let make_subsequent_response = || {
        create_response(
            SyncAssignmentState::KnownGeneration(asn_generation),
            watch_rpc_timeout,
            Redirect::EMPTY,
        )
    };

    // Verify: The state machine sends the first request at time 0.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    assert!(matches!(actions[0], DriverAction::SendRequest(_)));
    let first_request: &SendRequestData = match &actions[0] {
        DriverAction::SendRequest(data) => data,
        _ => panic!("Expected SendRequest action"),
    };
    assert_eq!(first_request.redirect, Redirect::EMPTY);
    assert_eq!(first_request.op_id, 1);
    assert_eq!(
        &first_request.sync_assignment_state,
        &SyncAssignmentState::KnownGeneration(Generation::EMPTY)
    );
    assert_eq!(first_request.watch_rpc_timeout, watch_rpc_timeout);

    // Verify: The state machine sends the second request after receiving a successful response at
    // time 0.
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 1,
        response: first_response,
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 2);
    match &actions[0] {
        DriverAction::UseAssignment(used_assignment) => {
            assert_eq!(used_assignment.as_ref(), &assignment);
        }
        _ => panic!("Expected UseAssignment action"),
    }
    match &actions[1] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 2);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: After receiving the second successful response, the state machine doesn't send
    // another request immediately because the bucket is empty (2 tokens exhausted).
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 2,
        response: make_subsequent_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty());

    // Setup: Advance the clock by 0.5s to refill 0.5 tokens.
    fake_clock.advance(Duration::from_millis(500));
    // Verify: At 0.5s, the bucket has only 0.5 tokens (need 1 token), so no 3rd request yet.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty());

    // Setup: Advance the clock by another 0.5s to refill 1 full token total.
    fake_clock.advance(Duration::from_millis(500));
    // Verify: At 1s, the bucket has 1 token, so a 3rd request can be sent.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 3);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: After the 3rd request, receiving a response should not trigger a 4th request
    // immediately (bucket is empty again).
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 3,
        response: make_subsequent_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty());

    // Setup: Advance the clock by 1s to refill 1 token.
    fake_clock.advance(Duration::from_secs(1));
    // Verify: At time 2s, the bucket has 1 token again, so a 4th request can be sent.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 4);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: After the 4th request, receiving a response should not trigger a 5th request
    // immediately (bucket is empty again).
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 4,
        response: make_subsequent_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty());

    // Setup: Advance the clock by 2 seconds to refill 2 tokens (bucket is now full).
    fake_clock.advance(Duration::from_secs(2));

    // Verify: At time 4s, the bucket has refilled to capacity, so we can send request 5.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 5);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: Immediately after request 5, respond and verify we can send request 6.
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 5,
        response: make_subsequent_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 6);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: After exhausting the burst again, no 7th request should be sent immediately.
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 6,
        response: make_subsequent_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert!(actions.is_empty());
}

#[tokio::test]
async fn test_watch_requests_not_rate_limited_when_disabled() {
    // Test plan: Verify that when rate limiting is disabled, multiple requests can be sent rapidly
    // without any delays:
    // - Create a config with enableRateLimiting = false.
    // - Try to trigger 1k rapid requests (more than the normal burst capacity of 2).
    // - Verify all 1k requests are sent immediately without rate limiting delays.

    // Use a fake clock with an arbitrary start time.
    let start_time: SystemTime = SystemTime::UNIX_EPOCH + Duration::from_secs(10_000);
    let fake_clock = FakeClock::create(start_time);
    let clock: Clock = fake_clock.clone().into_clock();

    let target = Target::new("test-target-no-rate-limit").unwrap();
    let watch_rpc_timeout: Duration = Duration::from_secs(5);

    // Create a config with rate limiting disabled, and a `TestAssignmentSyncDriver`.
    let config: InternalClientConfig = create_test_config(target, watch_rpc_timeout, false);
    let mut driver = TestAssignmentSyncDriver::new(clock, config);
    driver.start();

    // Setup: Create an assignment to use in responses.
    let incarnation: Incarnation = Incarnation::new(1).unwrap();
    let asn_generation: Generation =
        Generation::new(incarnation, UnixTimeVersion::from_unix_millis(0).unwrap());
    let assignment: Assignment = create_test_assignment(asn_generation).unwrap();

    // Setup: Closure to create a response for all requests.
    let make_response = || {
        create_response(
            SyncAssignmentState::KnownAssignment(assignment.to_diff(Generation::EMPTY).unwrap()),
            watch_rpc_timeout,
            Redirect::EMPTY,
        )
    };

    // Verify: The state machine sends the first request at time 0.
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 1);
    match &actions[0] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 1);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(Generation::EMPTY)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: Respond to the first request and verify UseAssignment + SendRequest for request 2.
    driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
        address_opt: None,
        op_id: 1,
        response: make_response(),
    })));
    let actions: Vec<DriverAction> = driver.drain_actions().await;
    assert_eq!(actions.len(), 2);
    match &actions[0] {
        DriverAction::UseAssignment(used_assignment) => {
            assert_eq!(used_assignment.as_ref(), &assignment);
        }
        _ => panic!("Expected UseAssignment action"),
    }
    match &actions[1] {
        DriverAction::SendRequest(data) => {
            assert_eq!(data.redirect, Redirect::EMPTY);
            assert_eq!(data.op_id, 2);
            assert_eq!(
                &data.sync_assignment_state,
                &SyncAssignmentState::KnownGeneration(asn_generation)
            );
            assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
        }
        _ => panic!("Expected SendRequest action"),
    }

    // Verify: Send 998 more rapid requests (1k total) and verify they are all sent immediately
    // without any rate limiting delays. This exceeds the normal burst capacity of 2 that would
    // apply if rate limiting were enabled. After the first UseAssignment, subsequent responses
    // with the same assignment won't produce UseAssignment actions.
    for op_id in 3..=1000 {
        driver.handle_event(Event::ReadSuccessReceived(Box::new(ReadSuccess {
            address_opt: None,
            op_id: op_id - 1,
            response: make_response(),
        })));
        let actions: Vec<DriverAction> = driver.drain_actions().await;
        assert_eq!(actions.len(), 1);
        match &actions[0] {
            DriverAction::SendRequest(data) => {
                assert_eq!(data.redirect, Redirect::EMPTY);
                assert_eq!(data.op_id, op_id);
                assert_eq!(
                    &data.sync_assignment_state,
                    &SyncAssignmentState::KnownGeneration(asn_generation)
                );
                assert_eq!(data.watch_rpc_timeout, watch_rpc_timeout);
            }
            _ => panic!("Expected SendRequest action"),
        }
    }
}
