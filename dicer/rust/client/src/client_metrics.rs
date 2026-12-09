use std::cmp::Ordering;
use std::time::Duration;

use convert_case::{Case, Casing};
use derive_more::Display;
use prometheus_client::encoding::EncodeLabelSet;
use tonic::Code;
use dicer_rust_common::{AssignerServiceInfo, ClientType, Generation, TargetMetricLabels};
use dicer_rust_external_types::Target;
use raf_metrics::{counter, gauge, histogram};

/// Prometheus labels for metrics that are broken down by target and client type.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
pub(crate) struct SliceLookupMetricLabels {
    // These need to be camel case to be consistent with the label names used in Scala.
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    clientType: String,
}

impl SliceLookupMetricLabels {
    pub(crate) fn new(target: &Target, client_type: ClientType) -> SliceLookupMetricLabels {
        let target_labels = TargetMetricLabels::from_target(target);
        SliceLookupMetricLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            clientType: client_type.to_string(),
        }
    }
}

/// Prometheus labels for metrics that are broken down by target and source.
///
/// The struct is nearly identical to TargetMetricLabels, but we have to use a separate struct
/// to keep compatibility with the Scala implementation, where "client_type" has the label name
/// "source" in some metrics.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
pub(crate) struct TargetAndSourceMetricLabels {
    // These need to be camel case to be consistent with the label names used in Scala.
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    source: ClientType,
    assignerName: String,
    assignerInstanceId: String,
}

/// The `assignerName` label value recorded when assigner service info is missing from the
/// assignment. This could be missing when the Assigner was unable to determine its service
/// info or is running an outdated binary.
pub(crate) const UNKNOWN_ASSIGNER_NAME: &str = "";

/// The `assignerInstanceId` label value recorded when assigner service info is missing from the
/// assignment. Missing for the same reasons as [`UNKNOWN_ASSIGNER_NAME`].
pub(crate) const UNKNOWN_ASSIGNER_INSTANCE_ID: &str = "";

impl TargetAndSourceMetricLabels {
    /// Creates the labels for an assignment.
    ///
    /// # Arguments
    ///
    /// * `target` - the target for which the assignment is being recorded.
    /// * `client_type` - the type of client that is recording the assignment.
    /// * `assigner_service_info_opt` - the service info of the Assigner that generated the
    ///   assignment, or `None` if the assignment did not carry it.
    pub(crate) fn new(
        target: &Target,
        client_type: ClientType,
        assigner_service_info_opt: Option<&AssignerServiceInfo>,
    ) -> TargetAndSourceMetricLabels {
        let target_labels = TargetMetricLabels::from_target(target);
        let assigner_name: &str = assigner_service_info_opt
            .map(AssignerServiceInfo::name)
            .unwrap_or(UNKNOWN_ASSIGNER_NAME);
        let assigner_instance_id: &str = assigner_service_info_opt
            .map(AssignerServiceInfo::instance_id)
            .unwrap_or(UNKNOWN_ASSIGNER_INSTANCE_ID);
        TargetAndSourceMetricLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            source: client_type,
            assignerName: assigner_name.to_string(),
            assignerInstanceId: assigner_instance_id.to_string(),
        }
    }
}

counter!(
    pub(crate) DICER_CLIENT_NUM_SLICE_LOOKUPS_TOTAL,
    "The number of slice lookups created in this process",
    SliceLookupMetricLabels
);

gauge!(
    pub(crate) DICER_CLIENT_NUM_ACTIVE_SLICE_LOOKUPS,
    "The number of active slice lookups in this process",
    SliceLookupMetricLabels
);

/// Labels for SliceLookup cache result metric, matching Scala's
/// `dicer_client_num_slice_lookup_cache_hits_total`.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct SliceLookupCacheResultLabels {
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    configMatched: String,
}

impl SliceLookupCacheResultLabels {
    fn new(target: &Target, config_matched: bool) -> SliceLookupCacheResultLabels {
        let target_labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
        SliceLookupCacheResultLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            configMatched: config_matched.to_string(),
        }
    }
}

counter!(
    DICER_CLIENT_NUM_SLICE_LOOKUP_CACHE_HITS_TOTAL,
    "SliceLookup cache hits when creating clients, i.e. the target was found in the cache. \
     configMatched=true means an existing lookup's config also matched, so it was reused, \
     configMatched=false means a new lookup was created due to config mismatch.",
    SliceLookupCacheResultLabels
);

/// Records a SliceLookup cache lookup target hit.
///
/// # Arguments
///
/// * `target` - the target for which the cache lookup was performed.
/// * `config_matched` - true if an existing `SliceLookup` was reused (cache hit with matching
///   config), false if a new `SliceLookup` was created due to config mismatch.
pub(crate) fn record_slice_lookup_cache_target_hit(target: &Target, config_matched: bool) {
    DICER_CLIENT_NUM_SLICE_LOOKUP_CACHE_HITS_TOTAL
        .get_or_create_owned(&SliceLookupCacheResultLabels::new(target, config_matched))
        .inc();
}

/// Prometheus labels for watch channel metrics, labeled by client name (e.g.
/// "dicer-clerk-<target>").
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
pub(crate) struct WatchChannelMetricLabels {
    clientName: String,
}

impl WatchChannelMetricLabels {
    pub(crate) fn new(client_name: String) -> WatchChannelMetricLabels {
        WatchChannelMetricLabels {
            clientName: client_name,
        }
    }
}

counter!(
    pub(crate) DICER_CLIENT_WATCH_CHANNELS_CREATED,
    "The number of watch channels created by Dicer clients in this process.",
    WatchChannelMetricLabels
);

gauge!(
    pub(crate) DICER_SLICE_LOOKUPS_IN_BACKOFF,
    "The number of SliceLookup instances that are currently backing off",
    TargetMetricLabels
);

gauge!(
    pub(crate) DICER_ASSIGNMENT_LATEST_GENERATION_NUMBER,
    "The latest generation number for a target",
    TargetAndSourceMetricLabels
);

gauge!(
    pub(crate) DICER_ASSIGNMENT_LATEST_STORE_INCARNATION,
    "The latest store incarnation for a target",
    TargetAndSourceMetricLabels
);

counter!(
    pub(crate) DICER_ASSIGNMENT_NUMBER_NEW_GENERATIONS_TOTAL,
    "The number of new generations for a target",
    TargetAndSourceMetricLabels
);

/// Removes the per-(target, source, assigner service info) labels from the gauge metrics so that
/// a stopped client or changed assigner service info does not leave stale samples in the
/// Prometheus scrape.
///
/// Only Gauges are removed; Counters (e.g. `DICER_ASSIGNMENT_NUMBER_NEW_GENERATIONS_TOTAL`) are
/// intentionally left in place because we typically observe counters by `rate()` queries and
/// leaving them in place doesn't affect the dashboards or alerts.
///
/// # Arguments
///
/// * `target` - the target whose labels should be removed.
/// * `source` - the source label associated with the calling client.
/// * `assigner_service_info_opt` - the service info of the Assigner whose samples should be
///   removed, or `None` if the assignment did not carry it.
pub(crate) fn remove_gauges_for_target(
    target: &Target,
    source: ClientType,
    assigner_service_info_opt: Option<&AssignerServiceInfo>,
) {
    let labels = TargetAndSourceMetricLabels::new(target, source, assigner_service_info_opt);
    DICER_ASSIGNMENT_LATEST_GENERATION_NUMBER.remove(&labels);
    DICER_ASSIGNMENT_LATEST_STORE_INCARNATION.remove(&labels);
}

/// Updates the Prometheus metrics for the latest generation number, latest store incarnation, and
/// number of new generations. Cleans up stale metrics when the assigner service info changes so
/// at most one series per (target, source) is exported.
///
/// This function can be called concurrently by multiple Clerks for the same target. Concurrent
/// writes to gauges will cause the last-written value to win. In the scenario one Clerk removes
/// gauges for a target and simultaneously another Clerk attempts to write to the gauge, this will
/// result in either the deleted series being recreated or the write being dropped. This is
/// acceptable because once both Clerks are updated with the newest assignment, the metrics will
/// converge to the same state with no stale series.
///
/// # Arguments
///
/// * `generation` - the generation of the new assignment.
/// * `target` - the target.
/// * `source` - the source of the metric.
/// * `previous_assigner_service_info_opt` - the service info previously recorded for this
///   (target, source), or `None` if it was unknown.
/// * `assigner_service_info_opt` - the service info of the Assigner that generated the assignment,
///   or `None` if the assignment did not carry it.
pub(crate) fn update_on_new_assignment(
    generation: Generation,
    target: &Target,
    source: ClientType,
    previous_assigner_service_info_opt: Option<&AssignerServiceInfo>,
    assigner_service_info_opt: Option<&AssignerServiceInfo>,
) {
    // Remove gauge if the assigner service info has changed. The service info can change if the
    // Assigner rolls back to a version with a different service info or possibly (but unlikely)
    // if the client received an assignment from a different Assigner service instance.
    if previous_assigner_service_info_opt != assigner_service_info_opt {
        remove_gauges_for_target(target, source, previous_assigner_service_info_opt);
    }

    let labels = TargetAndSourceMetricLabels::new(target, source, assigner_service_info_opt);
    DICER_ASSIGNMENT_LATEST_GENERATION_NUMBER
        .get_or_create_owned(&labels)
        .set(generation.number().to_unix_millis());
    DICER_ASSIGNMENT_LATEST_STORE_INCARNATION
        .get_or_create_owned(&labels)
        .set(generation.incarnation().value());
    DICER_ASSIGNMENT_NUMBER_NEW_GENERATIONS_TOTAL
        .get_or_create_owned(&labels)
        .inc();
}

/// The assignment state a client attached to an outgoing watch request. The Display value is the
/// Prometheus label and must match the Scala implementation.
#[derive(Copy, Clone, Debug, Display, Eq, PartialEq)]
pub(crate) enum WatchRequestState {
    /// The client holds no assignment, so it is asking for one from scratch.
    #[display("noAssignment")]
    NoAssignment,

    /// The client holds an assignment but sent only its generation.
    #[display("generationOnly")]
    GenerationOnly,

    /// The client holds an assignment and sent a diff of it to catch the server up.
    #[display("knownAssignment")]
    KnownAssignment,
}

/// How a watch request resolved. The Display value is the Prometheus label and must match the Scala
/// implementation.
#[derive(Copy, Clone, Debug, Display, Eq, PartialEq)]
pub(crate) enum ResponseOutcome {
    /// The server reported the generation the client holds, so the two are in sync.
    #[display("inSync")]
    InSync,

    /// The server reported an older generation than the client holds.
    #[display("serverBehind")]
    ServerBehind,

    /// The server reported a newer generation than the client holds.
    #[display("serverAhead")]
    ServerAhead,

    /// The request hit its internal deadline before any response arrived.
    #[display("timedOut")]
    TimedOut,

    /// The watch RPC returned an error instead of a response. For the specific failed status, see
    /// `dicer_client_watch_requests_total`.
    #[display("rpcError")]
    RpcError,
}

impl ResponseOutcome {
    /// Classifies a successful watch response by comparing the generation the server reported
    /// against the one the client held when the response arrived. Applies whether the response
    /// carried an assignment or only a generation.
    pub(crate) fn from_generations(
        client_generation_at_response: Generation,
        response_generation: Generation,
    ) -> ResponseOutcome {
        match response_generation.cmp(&client_generation_at_response) {
            Ordering::Equal => ResponseOutcome::InSync,
            Ordering::Less => ResponseOutcome::ServerBehind,
            Ordering::Greater => ResponseOutcome::ServerAhead,
        }
    }
}

/// Whether a watch response carried an assignment, alongside the case where no response arrived at
/// all. The Display value is the Prometheus label and must match the Scala implementation.
#[derive(Copy, Clone, Debug, Display, Eq, PartialEq)]
pub(crate) enum ResponseHasAssignment {
    /// The response carried an assignment.
    #[display("true")]
    True,

    /// The response carried only a generation, with no assignment.
    #[display("false")]
    False,

    /// No response arrived: the request hit its internal deadline or its RPC returned an error.
    #[display("noResponse")]
    NoResponse,
}

/// Labels for the watch request outcome metric, matching Scala's
/// `dicer_client_watch_request_outcomes_total`.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct WatchRequestOutcomeLabels {
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    clientType: String,
    requestState: String,
    responseOutcome: String,
    responseHasAssignment: String,
}

impl WatchRequestOutcomeLabels {
    fn new(
        target: &Target,
        client_type: ClientType,
        request_state: WatchRequestState,
        outcome: ResponseOutcome,
        has_assignment: ResponseHasAssignment,
    ) -> WatchRequestOutcomeLabels {
        let target_labels: TargetMetricLabels = TargetMetricLabels::from_target(target);
        WatchRequestOutcomeLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            clientType: client_type.to_string(),
            requestState: request_state.to_string(),
            responseOutcome: outcome.to_string(),
            responseHasAssignment: has_assignment.to_string(),
        }
    }
}

counter!(
    DICER_CLIENT_WATCH_REQUEST_OUTCOMES_TOTAL,
    "Count of watch request outcomes for a Dicer client, labeled by the assignment state the \
     client attached to the request (requestState), how that request resolved \
     (responseOutcome), and whether the response carried an assignment \
     (responseHasAssignment, noResponse when no response arrived). Every request resolves into \
     exactly one outcome. dicer_client_watch_requests_total covers the same requests at the more \
     general gRPC level, while this metric provides the more detailed, internal assignment-sync \
     view.",
    WatchRequestOutcomeLabels
);

counter!(
    DICER_CLIENT_LATE_WATCH_RESPONSES_TOTAL,
    "Count of watch responses that were not for the latest watch request, because a retry \
     superseded the request they answer after its internal deadline passed. That request was \
     already counted as timedOut in dicer_client_watch_request_outcomes_total, so these responses \
     are counted here instead of there to keep that metric summing to requests sent. The response \
     could still be incorporated.",
    SliceLookupMetricLabels
);

/// Records how a watch request resolved, attributed to the assignment state the client attached to
/// it. This is the internal, assignment-sync view of a request; `record_watch_request` records the
/// same request at the more general gRPC level.
///
/// # Arguments
///
/// * `target` - the target being watched.
/// * `client_type` - the type of client that sent the request (Clerk or Slicelet).
/// * `request_state` - the assignment state the client attached to the request.
/// * `outcome` - how the request resolved, see `ResponseOutcome::from_generations` for successful
///   responses.
/// * `has_assignment` - whether the response carried an assignment, or
///   `ResponseHasAssignment::NoResponse` when none arrived.
pub(crate) fn record_watch_request_outcome(
    target: &Target,
    client_type: ClientType,
    request_state: WatchRequestState,
    outcome: ResponseOutcome,
    has_assignment: ResponseHasAssignment,
) {
    DICER_CLIENT_WATCH_REQUEST_OUTCOMES_TOTAL
        .get_or_create_owned(&WatchRequestOutcomeLabels::new(
            target,
            client_type,
            request_state,
            outcome,
            has_assignment,
        ))
        .inc();
}

/// Records a watch response that was not for the latest watch request. The request it answers was
/// already counted as `ResponseOutcome::TimedOut` by `record_watch_request_outcome`, so it is
/// counted here rather than there.
///
/// # Arguments
///
/// * `target` - the target being watched.
/// * `client_type` - the type of client that sent the request (Clerk or Slicelet).
pub(crate) fn record_late_watch_response(target: &Target, client_type: ClientType) {
    DICER_CLIENT_LATE_WATCH_RESPONSES_TOTAL
        .get_or_create_owned(&SliceLookupMetricLabels::new(target, client_type))
        .inc();
}

/// Returns the histogram buckets for assignment propagation latency in milliseconds.
/// Uses a growth factor of 1.4 in the range [1ms, 1s) and a growth factor of 2 beyond that
/// in the range [1s, 1024s (~17m)].
fn assignment_propagation_latency_buckets() -> Vec<f64> {
    let mut buckets: Vec<f64> = Vec::new();
    // Growth factor of 1.4 from 1ms to 1s
    let mut bucket: Duration = Duration::from_millis(1);
    while bucket < Duration::from_secs(1) {
        buckets.push(bucket.as_nanos() as f64 / 1_000_000.0);
        bucket = bucket * 1400 / 1000; // i.e. *= 1.4
    }
    // Growth factor of 2 from 1s to 1024s
    bucket = Duration::from_secs(1);
    while bucket <= Duration::from_secs(1024) {
        buckets.push(bucket.as_nanos() as f64 / 1_000_000.0);
        bucket *= 2;
    }
    buckets
}

histogram!(
    pub(crate) DICER_ASSIGNMENT_PROPAGATION_LATENCY_MS,
    "The latency from assignment generation to client application in milliseconds",
    assignment_propagation_latency_buckets(),
    TargetMetricLabels
);

/// Histogram buckets for ClientRequestP proto size in bytes.
/// Uses fine granularity (128 KiB steps) in the range [0, 1 MiB) where most requests are expected,
/// and coarser granularity (1 MiB steps) beyond that to capture outliers approaching the 4 MiB limit.
const CLIENT_REQUEST_SIZE_BUCKETS: [f64; 15] = {
    const KIB: f64 = 1024.0;
    const MIB: f64 = 1024.0 * KIB;

    let mut buckets: [f64; 15] = [0.0; 15];
    let mut i: usize = 0;

    // Fine-grained: 128 KiB increments from 128 KiB to 896 KiB (indices 0-6)
    while i < 7 {
        buckets[i] = (i as f64 + 1.0) * 128.0 * KIB;
        i += 1;
    }

    // Coarse-grained: 1 MiB increments from 1 MiB to 8 MiB (indices 7-14)
    while i < 15 {
        buckets[i] = (i as f64 - 6.0) * MIB;
        i += 1;
    }

    buckets
};

histogram!(
    pub(crate) DICER_CLIENT_REQUEST_PROTO_SIZE_BYTES_HISTOGRAM,
    "The size of ClientRequestP proto messages sent by a Dicer client in bytes",
    CLIENT_REQUEST_SIZE_BUCKETS,
    SliceLookupMetricLabels
);

/// Prometheus labels for watch request metrics with status (success/failure) and gRPC status code.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
pub(crate) struct WatchRequestMetricLabels {
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    clientType: String,
    status: String,
    grpc_status: String,
}

impl WatchRequestMetricLabels {
    /// Creates watch request metric labels, tracking whether it succeeded or failed and the
    /// specific gRPC status code.
    pub(crate) fn new(
        target: &Target,
        client_type: ClientType,
        status_code: Code,
    ) -> WatchRequestMetricLabels {
        let target_labels = TargetMetricLabels::from_target(target);
        let status = if status_code == Code::Ok {
            "success"
        } else {
            "failure"
        }
        .to_string();
        // Convert PascalCase error codes to SCREAMING_SNAKE_CASE to match Scala.
        // Note: This does not guarantee that Scala and Rust use the same error code names.
        let grpc_status = format!("{:?}", status_code).to_case(Case::UpperSnake);
        WatchRequestMetricLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            clientType: client_type.to_string(),
            status,
            grpc_status,
        }
    }
}

counter!(
    pub(crate) DICER_CLIENT_WATCH_REQUESTS,
    "Count of watch requests, labeled by status (success/failure) and gRPC status code",
    WatchRequestMetricLabels
);

/// Labels for client UUID status metric, matching Scala's `dicer_client_uuid_status_total`.
///
/// TODO(<internal bug>): Once all Dicer client deployments are confirmed to set POD_UID, this metric can
/// be retired.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct ClientUuidStatusLabels {
    targetName: String,
    clientType: String,
    clientUuidStatus: String,
}

counter!(
    DICER_CLIENT_UUID_STATUS,
    "Count of Dicer client instances created, labeled by target, client type, and UUID \
     resolution status (valid, missing, or malformed). Targets with missing client UUIDs \
     need their deployments updated to set POD_UID. Malformed UUIDs should be fixed.",
    ClientUuidStatusLabels
);

/// Status of client UUID resolution at client creation time.
#[derive(Clone, Copy)]
pub enum ClientUuidStatus {
    /// UUID was successfully resolved.
    Valid,
    /// No UUID configured and POD_UID env var not set.
    Missing,
    /// UUID string was present but failed to parse as a valid UUID.
    Malformed,
}

impl ClientUuidStatus {
    /// Returns the clientUuidStatus label value for this status. The values must match those of
    /// the Scala client's dicer_client_uuid_status_total metric.
    pub fn as_str(&self) -> &'static str {
        match self {
            ClientUuidStatus::Valid => "valid",
            ClientUuidStatus::Missing => "missing",
            ClientUuidStatus::Malformed => "malformed",
        }
    }
}

/// Records client UUID status.
pub fn record_client_uuid_status(
    target: &Target,
    client_type: ClientType,
    status: ClientUuidStatus,
) {
    DICER_CLIENT_UUID_STATUS
        .get_or_create_owned(&ClientUuidStatusLabels {
            targetName: target.name().to_string(),
            clientType: client_type.to_string(),
            clientUuidStatus: status.as_str().to_string(),
        })
        .inc();
}

/// TEST-ONLY: Gets the slice lookup counter value for the given target and client type.
pub fn get_slice_lookups_counter_value_for_test(target: &Target, client_type: ClientType) -> u64 {
    DICER_CLIENT_NUM_SLICE_LOOKUPS_TOTAL
        .get_or_create_owned(&SliceLookupMetricLabels::new(target, client_type))
        .get()
}

/// TEST-ONLY: Gets the slice lookup cache hit counter value for the given target and
/// config_matched flag.
pub fn get_slice_lookup_cache_target_hits_counter_value_for_test(
    target: &Target,
    config_matched: bool,
) -> u64 {
    DICER_CLIENT_NUM_SLICE_LOOKUP_CACHE_HITS_TOTAL
        .get_or_create_owned(&SliceLookupCacheResultLabels::new(target, config_matched))
        .get()
}
