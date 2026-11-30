use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use chrono::{DateTime, Duration, Utc};
use prometheus_client::metrics::counter::Counter;
use tonic::Status;
use caching_rust_util::ewma_counter::{
    Config as EwmaCounterConfig,
    EwmaCounter,
    Value as EwmaValue,
};
use caching_rust_util::ewma_quantile_summaries::EwmaQuantileSummaries;
use caching_rust_util::lossy_ewma_counter::{
    Config as LossyEwmaConfig,
    LossyEwmaCounter,
    LossyEwmaCounterImpl,
};
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::{caching_error_code, prefix_degraded_alert, Clock};
use dicer_rust_common::{
    Assignment,
    BuildSliceMap,
    CdfPoint,
    Generation,
    IntersectionEntry,
    KeyLoad,
    LoadDistribution,
    PartialSliceMapBuilder,
    SliceAssignment,
    SliceLoad,
    SliceMap,
    TargetMetricLabels,
};
use dicer_rust_external_types::{Slice, SliceKey, Target};
use dicer_rust_friend::Squid;
use raf_metrics::counter;

/// The decay half-life used for EWMA smoothing for load accumulation. Applies to the
/// EwmaCounter for primary rate load, LossyEwmaCounter for top keys, and EwmaQuantileSummaries for
/// load histogram.
const EWMA_HALF_LIFE: Duration = Duration::seconds(120);

/// The minimum estimated fraction of the total Slicelet load that a key must be responsible for
/// in order to be considered a top key.
/// Therefore, a key must both exceed `LossyEwmaConfig.TOP_KEYS_SUPPORT` within the Slice,
/// **and** exceed [`TOP_KEYS_MINIMUM_LOAD_FRACTION`] on the overall Slicelet, to be considered
/// a top key. Note that this means the number of top keys the Slicelet will send is bounded by
/// the reciprocal of this value.
const TOP_KEYS_MINIMUM_LOAD_FRACTION: f64 = 0.01;

/// The support for the [`LossyEwmaCounter`] tracking top keys.
const TOP_KEYS_SUPPORT: f64 = 0.05;

/// The error for the [`LossyEwmaCounter`] tracking top keys.
const TOP_KEYS_ERROR: f64 = 0.005;

/// Target quantile rank error as a fraction of total load.
const LOAD_DISTRIBUTION_RELATIVE_ERROR: f64 = 0.01;

/// Retained samples per Slice, allowing the summary's recommended 10 / error headroom.
const LOAD_DISTRIBUTION_SAMPLE_COUNT_UPPER_BOUND: usize = 1000;

counter!(
    DICER_SLICELET_LOAD_INCREMENT_CALLS_TOTAL,
    "The number of load increment calls, including nonpositive increments",
    TargetMetricLabels
);

counter!(
    DICER_SLICELET_ATTRIBUTED_LOAD_TOTAL,
    "Per-resource total attributed load information",
    TargetMetricLabels
);

counter!(
    DICER_SLICELET_UNATTRIBUTED_LOAD_TOTAL,
    "Per-resource unattributed load information",
    TargetMetricLabels
);

/// Accumulates load observed by a Slicelet.
///
/// - Granularity: load is tracked per assigned Slice. When assignment changes, load data for
///   unassigned Slices is discarded, as our assumption is that the Dicer Assigner will wait
///   for the assignment (and load measurements) to stabilize before reassigning Slices again.
///
/// - A single "primary rate" load measurement is currently supported. This is an [`EwmaCounter`]
///   that is incremented by the value specified by the Slice key handle.
///
/// - For debugging purposes, aggregate load data for all unassigned Slices is tracked, a
///   measurement that may eventually be used in a heuristic to disable load balancing in Dicer
///   when a significant fraction of the load is discarded. We intentionally do _not_ track
///   unassigned load at the Slice level, as doing so could result in excessive network, memory,
///   and CPU costs when a particular service is misconfigured (or Dicer is struggling) such that
///   there is a large number of misdirected requests.
///
/// - We intentionally do not attempt to perform load apportioning when assignments change. For
///   example, if a Slicelet was previously assigned [0, 10) and [20, 30), and subsequently is
///   assigned [5, 25), we do not attempt to carry forward some fraction of the load from [0, 10)
///   and [20, 30) to the new range, or guess at the probable load for [10, 20) which was previously
///   unassigned. We instead rely on the Dicer Assigner waiting until it has stable load information
///   before reassigning Slices.
///
/// # Concurrency strategy
///
///   The accumulator maintains a shallowly immutable map from Slices to [`SliceAccumulator`]s,
///   when assignment changes, the accumulator creates a new map and acquires the lock to swap it
///   in. Each [`SliceAccumulator`] is guarded by a mutex, allowing for concurrent access by
///   multiple threads. Load for different assigned Slices may also be concurrently modified
///   because of the fine-grained locks. We use this approach to minimize the overhead of
///   load reporting, because load reporting lies on the critical path for request processing
///   in Dicer-sharded services.
pub struct SliceletLoadAccumulator {
    clock: Clock,

    /// A reference to the current assignment for which load is being accumulated. When the
    /// assignment changes, a new accumulator is created and replaces the old one.
    ///
    /// We use Mutex<Arc> to allow concurrent reads of assignment data while ensuring thread-safe
    /// updates. The Arc enables multiple threads to access the same assignment data simultaneously
    /// after cloning it from the mutex, avoiding the need to hold the lock during load reporting.
    ///
    /// Note: We use a different concurrency strategy than the Scala code because the Rust standard
    /// library doesn't provide an equivalent to `Atomic<Arc<T>>`. While atomic pointers
    /// (`AtomicPtr`) exist, they require wrapping the `Arc` in a raw pointer and using unsafe code.
    /// The third-party crate [ArcSwap] offers this functionality, but our performance testing
    /// showed its performance is similar to `Mutex<Arc>` when using 8 Tokio worker threads and
    /// 1,000,000 concurrent operations (99% reads, 1% assignment writes):
    ///  - ArcSwap took 2.27 seconds
    ///  - `Mutex<Arc>` took 2.34 seconds.
    ///
    /// Additionally, ArcSwap hasn't been updated in over a year. Therefore, we choose to use
    /// `Mutex<Arc>` for now, as it is easier to reason about for correctness. We may revisit this
    /// decision if it proves insufficient in the future.
    assignment_accumulator: Mutex<Arc<AssignmentAccumulator>>,

    /// Accumulator for all unattributed load, i.e., load for keys that are not assigned to the
    /// current Slicelet.
    unattributed_accumulator: SliceAccumulator,

    /// Counts load-reporting calls, including nonpositive increments. Cached for the hot path.
    load_increment_calls_counter: Counter,

    /// The counter exporting the total attributed load for this accumulator. We memoize this
    /// counter so that we can increment them cheaply on the hot path.
    attributed_load_counter: Counter,

    /// The counter exporting the total unattributed load for this accumulator. We memoize this
    /// counter so that we can increment them cheaply on the hot path.
    unattributed_load_counter: Counter,

    /// Logger for alert metrics and structured log output.
    logger: PrefixLogger,

    /// Maximum number of CDF points reported across all assigned Slices per load report. The budget
    /// is split proportionally to primary EWMA load: Slices with more load get more points. The
    /// higher load a Slice has, the higher chance the Slice will be split by the Assigner and the
    /// CDF points will be more useful for the Assigner to make split and load balancing decisions.
    /// A zero budget disables per-Slice load-distribution recording and reporting.
    cdf_point_budget: usize,

    /// The maximum length of SliceKeys that the SliceletLoadAccumulator will include in the load
    /// report. SliceKeys longer than this are dropped from the top keys and CDF points in the
    /// load report.
    ///
    /// Must be positive.
    max_key_length_bytes: usize,

    /// The target used to generate debugging information in the logs.
    target_for_debug: Target,
}

// Ensure that `SliceletLoadAccumulator` is `Send` and `Sync`.
static_assertions::assert_impl_all!(SliceletLoadAccumulator: Send, Sync);

impl SliceletLoadAccumulator {
    /// Creates a new [`SliceletLoadAccumulator`]. Returns an error if `max_key_length_bytes` is zero.
    pub fn new(
        clock: Clock,
        target: Target,
        cdf_point_budget: usize,
        max_key_length_bytes: usize,
    ) -> Result<Self, Status> {
        if max_key_length_bytes == 0 {
            return Err(Status::invalid_argument("max_key_length_bytes must be positive"));
        }

        let logger = PrefixLogger::new("SliceletLoadAccumulator", target.to_string());

        let unattributed_accumulator: SliceAccumulator =
            Self::create_unattributed_accumulator(&clock, max_key_length_bytes, &target)?;

        let assignment_accumulator: Mutex<Arc<AssignmentAccumulator>> =
            Mutex::new(Arc::new(AssignmentAccumulator::empty()));

        let target_metric_labels = TargetMetricLabels::from_target(&target);

        let load_increment_calls_counter: Counter = DICER_SLICELET_LOAD_INCREMENT_CALLS_TOTAL
            .get_or_create_owned(&target_metric_labels)
            .clone();

        let attributed_load_counter: Counter = DICER_SLICELET_ATTRIBUTED_LOAD_TOTAL
            .get_or_create_owned(&target_metric_labels)
            .clone();

        let unattributed_load_counter: Counter = DICER_SLICELET_UNATTRIBUTED_LOAD_TOTAL
            .get_or_create_owned(&target_metric_labels)
            .clone();

        Ok(SliceletLoadAccumulator {
            clock,
            assignment_accumulator,
            unattributed_accumulator,
            load_increment_calls_counter,
            attributed_load_counter,
            unattributed_load_counter,
            logger,
            cdf_point_budget,
            max_key_length_bytes,
            target_for_debug: target.clone(),
        })
    }

    /// Increments the primary rate load metric and the corresponding metrics for `key`. `value`
    /// should be positive: negative or zero values are ignored.
    pub fn increment_primary_rate_by(&self, key: &SliceKey, value: i32) {
        self.load_increment_calls_counter.inc();
        if value <= 0 {
            return;
        }

        // Access the accumulator SliceMap for the current assignment. Use Arc::clone to avoid
        // holding the lock for the entire duration of the method.
        let assignment_accumulator: Arc<AssignmentAccumulator> =
            Arc::clone(&self.assignment_accumulator.lock().unwrap());
        let map: &SliceMap<Option<Arc<SliceAccumulator>>> = &assignment_accumulator.map;

        let lookup_result: &Option<Arc<SliceAccumulator>> = map.look_up(key).value();
        let now: DateTime<Utc> = self.clock.now().into();

        let value_u64: u64 = value as u64; // Safe to cast since value > 0.

        match lookup_result {
            Some(slice_accumulator) => {
                // The key is assigned to the current Slicelet. Increment the primary rate load
                // metric for the assigned Slice.
                slice_accumulator.increment_by(now, key, value);
                // Update the total attributed load metric.
                self.attributed_load_counter.inc_by(value_u64);
            }
            None => {
                // The key is not assigned to the current Slicelet. Increment the unattributed load
                // metric for the Slicelet.
                self.unattributed_accumulator.increment_by(now, key, value);
                // Update the total unattributed load metric.
                self.unattributed_load_counter.inc_by(value_u64);
            }
        }
    }

    /// Called when the assignment for this Slicelet, as identified by `squid`, changes. Changes
    /// the per-Slice accumulators tracked internally by this accumulator. Does nothing if
    /// `assignment` has a generation that is not higher than the generation of the currently
    /// tracked assignment.
    pub fn on_assignment_changed(&self, squid: &Squid, assignment: &Assignment) {
        // Note: We don't need a loop here because the `Mutex` ensures only one thread can read
        // and modify `assignment_accumulator` at a time. An alternative implementation in using
        // an atomic reference (like we do in Scala), however, would require a loop to retry the
        // operation in case of compare-and-swap failure.
        let mut previous_accumulator = self.assignment_accumulator.lock().unwrap();

        let next_accumulator_opt: Option<AssignmentAccumulator> = previous_accumulator
            .create_next_accumulator(
                &self.clock,
                squid,
                assignment,
                /* create_quantile_summaries = */ self.cdf_point_budget > 0,
                self.max_key_length_bytes,
                &self.target_for_debug,
            )
            .unwrap_or_else(|e| {
                // Report the error to the metric which will trigger an alert.
                // Failing to incorporate the new assignment will cause the load accumulator
                // to report the incorrect attributed / unattributed load, which may cause
                // suboptimal load balancing decisions, but it's not a critical error that
                // should cause the entire Slicelet to crash.
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                    log_every_n_sec = 30,
                    "Failed to update load accumulator on assignment change: {}",
                    e
                );
                None // Return None when there's an error
            });

        // We only update if `create_next_accumulator` returns `Some`, which indicates the new
        // assignment has a higher generation than the previous one.
        if let Some(next_accumulator) = next_accumulator_opt
            && previous_accumulator.generation < next_accumulator.generation
        {
            *previous_accumulator = Arc::new(next_accumulator);
        }
    }

    /// Returns a snapshot of all load attributed to assigned Slices and all unattributed load for
    /// the current Slicelet.
    pub fn read_load(&self) -> (Vec<SliceLoad>, Option<SliceLoad>) {
        match self.read_load_impl() {
            Ok((attributed_loads, unattributed_load)) => {
                (attributed_loads, Some(unattributed_load))
            }
            Err(e) => {
                // Report the error to the metric which will trigger an alert.
                // Failing to report the load may cause Dicer to make suboptimal load balancing
                // decisions. It needs root cause investigation but it's not a critical error
                // that should cause the entire Slicelet to crash.
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                    log_every_n_sec = 30,
                    "Failed to read load: {}",
                    e
                );
                (Vec::new(), None) // Return empty loads on error
            }
        }
    }

    /// The internal implementation of `read_load`.
    pub fn read_load_impl(&self) -> Result<(Vec<SliceLoad>, SliceLoad), Status> {
        let now: DateTime<Utc> = self.clock.now().into();

        // Access the accumulator SliceMap for the current assignment. Use Arc::clone to avoid
        // holding the lock for the entire duration of the method.
        let assignment_accumulator: Arc<AssignmentAccumulator> =
            Arc::clone(&self.assignment_accumulator.lock().unwrap());
        let map: &SliceMap<Option<Arc<SliceAccumulator>>> = &assignment_accumulator.map;

        // Calculate the total attributed load and collect per-slice load used for CDF budget
        // apportioning. At the same time, collect the assigned Slices and their SliceAccumulators
        // to avoid applying the filter one more time when generating the load report.
        //
        // Note that other concurrent `increment_primary_rate_by` calls may change the total load
        // before reporting; this is acceptable because budgets are approximate anyway and EWMA
        // smoothing should keep the differences small.
        let mut total_attributed_load: f64 = 0.0;
        // The map's length includes unassigned ranges, so it is an upper bound on the number of
        // measurements.
        let mut measurements: Vec<(Slice, EwmaValue, &Arc<SliceAccumulator>)> =
            Vec::with_capacity(map.len());
        for entry in map {
            // Skip unassigned ranges.
            let Some(accumulator): Option<&Arc<SliceAccumulator>> = entry.value().as_ref() else {
                continue;
            };
            let value: EwmaValue = accumulator
                .state
                .lock()
                .expect("The lock should not be poisoned")
                .primary_rate_counter
                .value(now);
            total_attributed_load += value.weighted_value;
            measurements.push((entry.to_slice(), value, accumulator));
        }

        // Sort the measurements by load, so that when we are assigning budgets to the Slices with
        // relatively low load, we will prioritize the higher-loaded slices. See how we calculate
        // `cdf_budget` for slices below.
        measurements.sort_by(
            |(_, left_load, _): &(_, EwmaValue, _), (_, right_load, _): &(_, EwmaValue, _)| {
                right_load
                    .weighted_value
                    .total_cmp(&left_load.weighted_value)
            },
        );

        // Now calculate the attributed SliceLoads from the measurements.
        let mut remaining_budget: usize = self.cdf_point_budget;
        let mut attributed_loads: Vec<SliceLoad> = measurements
            .into_iter()
            .map(|(slice, primary_rate_value, slice_accumulator)| {
                // Split the total available load distribution budget across the assigned Slices,
                // proportionally to the primary EWMA load for each Slice. Each share is rounded
                // down first so as not to exceed the total budget.
                let rounded_down_budget: usize = if total_attributed_load > 0.0 {
                    let load_fraction: f64 =
                        primary_rate_value.weighted_value / total_attributed_load;
                    (load_fraction * self.cdf_point_budget as f64) as usize
                } else {
                    0
                };
                // As a small optimization to make full use of the budget, if the rounded-down
                // budget for the Slice is 0 and there is total budget remaining, we assign 1 budget
                // to the slice instead of 0. Since the measurements are sorted, higher-loaded
                // Slices are more likely to get this round-up.
                let slice_cdf_budget: usize = if rounded_down_budget == 0 && remaining_budget > 0 {
                    1
                } else {
                    rounded_down_budget
                };
                remaining_budget -= slice_cdf_budget;
                slice_accumulator.to_slice_load(slice, now, slice_cdf_budget)
            })
            .collect::<Result<_, _>>()?;

        // Restore Slice order for the report, just for the purpose of easier debugging.
        attributed_loads.sort_by(|a: &SliceLoad, b: &SliceLoad| {
            a.slice().low_inclusive().cmp(b.slice().low_inclusive())
        });

        // Take a snapshot of the unattributed load. Use the full Slice for unattributed load so
        // that any possible top keys are covered by it. Unattributed load tracks no load
        // distribution, so the CDF-point budget is not used.
        let mut unattributed_load: SliceLoad = self.unattributed_accumulator.to_slice_load(
            Slice::full().clone(),
            now,
            /* cdf_point_budget= */ 0,
        )?;

        // Calculate threshold and filter out keys that do not meet the threshold.
        let total_load: f64 = unattributed_load.primary_rate_load() + total_attributed_load;
        let threshold: f64 = total_load * TOP_KEYS_MINIMUM_LOAD_FRACTION;

        // Filter to only keep the top keys that are above the threshold.
        for attributed_load in attributed_loads.iter_mut() {
            attributed_load.filter_keys_above_threshold(threshold);
        }
        unattributed_load.filter_keys_above_threshold(threshold);

        Ok((attributed_loads, unattributed_load))
    }

    /// Creates a new [`SliceAccumulator`] for unattributed load, where [`EwmaCounter`] and
    /// [`LossyEwmaCounter`] use [`EWMA_HALF_LIFE`].
    fn create_unattributed_accumulator(
        clock: &Clock,
        max_key_length_bytes: usize,
        target_for_debug: &Target,
    ) -> Result<SliceAccumulator, Status> {
        let start_time: DateTime<Utc> = clock.now().into();
        let primary_rate_counter =
            EwmaCounter::new(start_time, EwmaCounterConfig::new(EWMA_HALF_LIFE)?, None);
        let top_keys_counter: LossyEwmaCounterImpl<SliceKey> = LossyEwmaCounterImpl::new(
            start_time,
            LossyEwmaConfig::new(TOP_KEYS_SUPPORT, TOP_KEYS_ERROR, EWMA_HALF_LIFE)?,
        );

        let slice_accumulator: SliceAccumulator = SliceAccumulator::new(
            primary_rate_counter,
            top_keys_counter,
            None, // load_quantile_summaries_opt: we report no CDF for disjoint unassigned ranges.
            1,    // numReplicas is not used by unattributed load accumulator. Just set it to 1.
            max_key_length_bytes,
            target_for_debug,
        )?;

        Ok(slice_accumulator)
    }
}

/// Accumulates load for a specific assignment generation.
struct AssignmentAccumulator {
    /// A map from Slice to a reference-counted `SliceAccumulator`. Using `Arc` allows us to
    /// cheaply carry forward accumulators to the next generation without moving or copying them.
    map: SliceMap<Option<Arc<SliceAccumulator>>>,

    /// The generation of the assignment for which load is being accumulated.
    generation: Generation,
}

impl AssignmentAccumulator {
    /// Creates a new, empty [`AssignmentAccumulator`].
    fn empty() -> Self {
        let slice_map: SliceMap<Option<Arc<SliceAccumulator>>> =
            SliceMap::partial_builder().build().unwrap();

        Self {
            map: slice_map,
            generation: Generation::EMPTY,
        }
    }

    /// Returns a new accumulator for the given `assignment` if `assignment.generation` is
    /// greater than `self.generation`. Otherwise, returns `None`.
    ///
    /// `create_quantile_summaries` controls whether the new SliceAccumulators contain the
    /// fine-grained load quantile summaries tracker. `max_key_length_bytes` and `logger` are passed
    /// down to the created SliceAccumulator. See fields of [`SliceAccumulator`] for their meanings.
    ///
    /// Here are the detailed rules of how SliceAccumulators are created or maintained:
    ///
    /// - For Slices which remain assigned and have the same number of replicas, carries forward
    ///   their previous [`SliceAccumulator`] instances.
    ///
    /// - For Slices which remain assigned but have a different number of replicas, reseeds their
    ///   [`SliceAccumulator`]s with their predicted load (for a single Slice replica), calculated
    ///   as the total predicted load for the Slice divided by the number of replicas.
    ///
    /// - For Slices which are newly assigned, creates new [`SliceAccumulator`]s with their
    ///   predicted load (for a single Slice replica), calculated as the total predicted load for
    ///   the Slice divided by the number of replicas. Note that if there are overlapping Slices
    ///   that do not have the same boundaries, we do not attempt to apportion previous load, we
    ///   just discard them.
    ///
    /// - For Slices which have become unassigned, discards their [`SliceAccumulator`]s.
    ///
    /// Here's an example of how this works, where
    ///   L means the predicted Load for this Slice replica, seeded into the [[SliceAccumulator]];
    ///   T means the Total estimated load on the Slice (from all replicas) in the assignment;
    ///   R means the number of Replicas for the Slice.
    ///
    /// ```
    /// this.map: [""..20 -> L=10,R=3)   ...       [40..60 -> L=50,R=3)... [70..90 -> L=100,R=3) ...
    /// assignment:    ...   [10..30 -> T=60,R=3)..[40..60 -> T=80,R=2)... [70..90 -> T=600,R=3) ...
    /// result:        ...   [10..30 -> L=20,R=3)..[40..60 -> L=40,R=2)... [70..90 -> L=100,R=3) ...
    /// explanation:         (Reseeded: L=T/R)     (Reseeded: L=T/R)       (Carried forward)
    /// ```
    ///
    /// Notice that a new [`SliceAccumulator`] is created for [10, 30) despite the existing
    /// overlapping accumulators. Only the existing [`SliceAccumulator`] for [70, 90) is carried
    /// forward, as the Slice boundaries and number of replicas match. Also, although [40, 60)
    /// remains assigned with same boundaries, its replicas have changed, and so a new
    /// [`SliceAccumulator`] is created with a Load seed equal to L=T/R.
    ///
    /// The implementation needs to ensure that every Slice assigned to `squid` in `assignment` has
    /// exactly one [`SliceAccumulator`] associated with it in the result.
    fn create_next_accumulator(
        &self,
        clock: &Clock,
        squid: &Squid,
        assignment: &Assignment,
        // TODO(<internal bug>): Remove this parameter when enabling quantile summaries everywhere.
        create_quantile_summaries: bool,
        max_key_length_bytes: usize,
        target_for_debug: &Target,
    ) -> Result<Option<Self>, Status> {
        // If the new assignment does not have a higher generation, return None.
        if assignment.generation() <= self.generation {
            return Ok(None);
        }

        let assigned_slice_assignments: Vec<SliceAssignment> =
            assignment.get_assigned_slice_assignments(squid);

        // Create a map containing the Slices assigned to the Slicelet, along with the predicted
        // load for the slice replica and number of replicas for those assigned Slices, and `None`s
        // for unassigned ranges.
        let mut partial_map_builder: PartialSliceMapBuilder<SliceAssignment> =
            SliceMap::partial_builder();

        for slice_assignment in assigned_slice_assignments {
            partial_map_builder.add_slice(
                slice_assignment.low_inclusive_key().to_owned(),
                slice_assignment.high_exclusive_key().to_owned(),
                slice_assignment,
            )?;
        }
        let assigned_slice_map: SliceMap<Option<SliceAssignment>> = partial_map_builder.build()?;

        // Gather per-Slice accumulators for assigned Slices.
        let mut accumulators: Vec<(Slice, Arc<SliceAccumulator>)> = Vec::new();

        // Zip together the previous map (from this SliceAccumulator) and the assigned Slices map
        // (which will be used to create the next SliceAccumulator). In the example above, this
        // would yield the following intersections:
        //  Slice    -> (accumulator or gap,      assigned slice assignment or gap)
        //  ["", 10) -> (["", 20 -> L=10,R=3),    ["", 10 -> unassigned))
        //  [10, 20) -> (["", 20 -> L=10,R=3),    [10, 30 -> T=60,R=3))
        //  [20, 30) -> ([20, 40 -> unassigned),  [10, 30 -> T=60,R=3))
        //  [30, 40) -> ([20, 40 -> unassigned),  [30, 40 -> unassigned))
        //  [40, 60) -> ([40, 60 -> L=50,R=3),    [40, 60 -> T=80,R=2))
        //  [60, 70) -> ([60, 70 -> unassigned),  [60, 70 -> unassigned))
        //  [70, 90) -> ([70, 90 -> L=100,R=3),   [70, 90 -> T=600,R=3))
        //  [90, ∞)  -> ([90, ∞  -> unassigned),  [90, ∞ -> unassigned))
        let intersected: SliceMap<
            IntersectionEntry<'_, Option<Arc<SliceAccumulator>>, Option<SliceAssignment<'_>>>,
        > = SliceMap::intersect(&self.map, &assigned_slice_map);

        for entry in intersected.iter() {
            let previous_accumulator_opt: Option<&Arc<SliceAccumulator>> =
                entry.value().left.value().as_ref();
            let next_slice_assignment_opt: Option<&SliceAssignment> =
                entry.value().right.value().as_ref();

            if let Some(next_slice_assignment) = next_slice_assignment_opt {
                // Only process assigned Slices (e.g., [10, 30) in the example above), not gaps (
                // e.g., [60, 70) in the example above).
                let next_num_replicas: i32 = next_slice_assignment.resources_set().len() as i32;
                let previous_low = entry.value().left.low_inclusive_key();
                let previous_high = entry.value().left.high_exclusive_key();

                if let Some(previous_accumulator) = previous_accumulator_opt
                    && previous_low == next_slice_assignment.low_inclusive_key()
                    && previous_high == next_slice_assignment.high_exclusive_key()
                    && previous_accumulator.num_replicas == next_num_replicas
                {
                    // Carry forward the existing accumulator for the Slice if the Slice
                    // boundaries and the number of replicas have not changed, as with [70, 90)
                    // in the example above.
                    let slice: Slice = Slice::new(previous_low.clone(), previous_high.to_owned())?;
                    accumulators.push((slice, Arc::clone(previous_accumulator)));
                    continue;
                }

                if next_slice_assignment.high_exclusive_key() == entry.high_exclusive_key() {
                    // Create a new accumulator for the assigned Slice, but only the last time we
                    // encounter the newly assigned Slice. Notice that in the example above, the
                    // [10, 30) Slice is encountered two times (in the [10, 20) and [20, 30)
                    // intersections), but we want to create only a single accumulator for it,
                    // which we do for the [20, 30) intersection.
                    //
                    // For simplicity we do not attempt to carry forward any top keys. Note that
                    // since [`LossyEwmaCounter`] reports fractions rather than absolute load, we
                    // could end up reporting an overly high load for the top keys initially. This
                    // should be OK as the assigner waits for a load report to be of sufficient
                    // duration before it starts using it.
                    let start_time: DateTime<Utc> = clock.now().into();

                    // Calculate the (optional) predicted load for the Slice replica by dividing the
                    // predicted load for the total slice with the number of replicas, and use the
                    // predicted load for the Slice replica as a seed for the new EwmaCounter so
                    // that we preserve any historical load information.
                    let predicted_slice_replica_load_opt: Option<f64> = next_slice_assignment
                        .primary_rate_load()
                        .map(|load: f64| load / next_num_replicas as f64);
                    let primary_rate_counter: EwmaCounter = EwmaCounter::new(
                        start_time,
                        EwmaCounterConfig::new(EWMA_HALF_LIFE)?,
                        predicted_slice_replica_load_opt,
                    );
                    let top_keys_counter: LossyEwmaCounterImpl<SliceKey> =
                        LossyEwmaCounterImpl::new(
                            start_time,
                            LossyEwmaConfig::new(TOP_KEYS_SUPPORT, TOP_KEYS_ERROR, EWMA_HALF_LIFE)?,
                        );
                    // Optional EwmaQuantileSummaries for load distribution tracking within the
                    // assigned Slice. cdf_point_budget being 0 means the load distribution tracking
                    // is disabled and we don't create EwmaQuantileSummaries.
                    let quantile_summaries_opt: Option<EwmaQuantileSummaries<SliceKey>> =
                        if create_quantile_summaries {
                            Some(EwmaQuantileSummaries::new(
                                start_time,
                                EWMA_HALF_LIFE,
                                LOAD_DISTRIBUTION_RELATIVE_ERROR,
                                LOAD_DISTRIBUTION_SAMPLE_COUNT_UPPER_BOUND,
                            )?)
                        } else {
                            None
                        };

                    let slice_accumulator: Arc<SliceAccumulator> = Arc::new(SliceAccumulator::new(
                        primary_rate_counter,
                        top_keys_counter,
                        quantile_summaries_opt,
                        next_num_replicas,
                        max_key_length_bytes,
                        target_for_debug,
                    )?);

                    let next_slice: Slice = next_slice_assignment.to_slice();
                    accumulators.push((next_slice, slice_accumulator));
                }
            }
        }

        let mut next_partial_map_builder: PartialSliceMapBuilder<Arc<SliceAccumulator>> =
            SliceMap::partial_builder();
        for (slice, accumulator) in accumulators {
            let (low, high) = slice.into_bounds();
            next_partial_map_builder.add_slice(low, high, accumulator)?;
        }

        let next_map: SliceMap<Option<Arc<SliceAccumulator>>> = next_partial_map_builder.build()?;

        Ok(Some(AssignmentAccumulator {
            map: next_map,
            generation: assignment.generation(),
        }))
    }
}

/// Encapsulates all mutable state of the [`SliceAccumulator`].
struct SliceAccumulatorState {
    /// The [`EwmaCounter`] tracking the load reported by the slice key handle.
    primary_rate_counter: EwmaCounter,

    /// The [`LossyEwmaCounter`] tracking the hot slice keys.
    top_keys_counter: LossyEwmaCounterImpl<SliceKey>,

    /// The time-decayed summary of load across keys in this Slice, from which the reported load
    /// distribution (CDF) is queried. Present only when distribution reporting is enabled for
    /// this Slice.
    /// TODO(<internal bug>): Remove the Option wrapper once quantile summaries is enabled for every
    ///                target.
    load_quantile_summaries_opt: Option<EwmaQuantileSummaries<SliceKey>>,
}

/// Accumulates load and tracks the current number of replicas for a slice.
struct SliceAccumulator {
    /// The mutable state protected by a mutex.
    state: Mutex<SliceAccumulatorState>,

    /// The number of replicas for this Slice.
    num_replicas: i32,

    /// The maximum key length in bytes that the SliceAccumulator will use to report fine-grained
    /// load information for load balancing, including top keys and CDF points. SliceKeys longer
    /// than this value are omitted from this information.
    max_key_length_bytes: usize,

    /// Logger for alert metrics and structured log output.
    logger: PrefixLogger,
}

impl SliceAccumulator {
    /// Constructs a new [`SliceAccumulator`] with the given counters and optional load summary.
    ///
    /// # Errors
    ///
    /// Returns an internal error if `num_replicas` is not greater than 0.
    fn new(
        primary_rate_counter: EwmaCounter,
        top_keys_counter: LossyEwmaCounterImpl<SliceKey>,
        load_quantile_summaries_opt: Option<EwmaQuantileSummaries<SliceKey>>,
        num_replicas: i32,
        max_key_length_bytes: usize,
        target_for_debug: &Target,
    ) -> Result<Self, Status> {
        if num_replicas <= 0 {
            return Err(Status::internal("Number of replicas must be positive"));
        }

        let logger = PrefixLogger::new("SliceAccumulator", target_for_debug.to_string());

        Ok(SliceAccumulator {
            state: Mutex::new(SliceAccumulatorState {
                primary_rate_counter,
                top_keys_counter,
                load_quantile_summaries_opt,
            }),
            num_replicas,
            max_key_length_bytes,
            logger,
        })
    }

    /// Converts the current accumulated load data into a [`SliceLoad`] object.
    fn to_slice_load(
        &self,
        slice: Slice,
        now: DateTime<Utc>,
        cdf_point_budget: usize,
    ) -> Result<SliceLoad, Status> {
        let mut state = self.state.lock().unwrap();
        let primary_rate_value: EwmaValue = state.primary_rate_counter.value(now);

        let top_keys: Vec<KeyLoad> = if primary_rate_value.weighted_value == 0.0 {
            // If there is no load, don't report any top keys.
            Vec::new()
        } else {
            let top_keys_map: HashMap<&SliceKey, f64> = state.top_keys_counter.get_hot_keys();

            // Filter out keys that do not meet the minimum load fraction threshold.
            // For keys that cannot be converted to a valid `KeyLoad`, we skip them and log an
            // error. We prefer this to erroring out since we can still report the primary load
            // and some hot keys.
            top_keys_map
                .iter()
                .filter_map(|(key, contribution)| {
                    let underestimated_primary_rate_load: f64 =
                        contribution * primary_rate_value.weighted_value;
                    match KeyLoad::new((*key).clone(), underestimated_primary_rate_load) {
                        Ok(key_load) => Some(key_load),
                        Err(e) => {
                            // Fire an alert for the metric; skip this key since we can still
                            // report the primary load and other hot keys.
                            prefix_degraded_alert!(
                                self.logger,
                                caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                                log_every_n_sec = 30,
                                "Failed to create KeyLoad for hot key: {}",
                                e
                            );
                            None // Skip this key and continue with others
                        }
                    }
                })
                .collect()
        };

        let load_distribution_opt: Option<LoadDistribution> = state
            .load_quantile_summaries_opt
            .as_ref()
            .and_then(|summary| self.build_load_distribution(summary, cdf_point_budget));

        SliceLoad::new(
            primary_rate_value.weighted_value,
            primary_rate_value.window_low_inclusive,
            primary_rate_value.window_high_exclusive,
            slice,
            top_keys,
            self.num_replicas,
            load_distribution_opt,
        )
    }

    /// Increments total load, top-key counters, and the optional load distribution summary for the
    /// given `key` by `value`. Keys longer than `self.max_key_length_bytes` contribute only to the
    /// total load, not to the fine-grained load information, and fire an alert.
    fn increment_by(&self, now: DateTime<Utc>, key: &SliceKey, value: i32) {
        if value <= 0 {
            return; // Ignore non-positive values.
        }

        let mut state = self.state.lock().unwrap();

        // Note that the load from the key is included in the per-slice total load even if the key
        // is longer than the limit. This won't cause the long to flow to the Assigner. Excluding
        // the long key from the EwmaQuantileSummaries can result in a less accurate load histogram,
        // but that should still be better than reporting no load histogram at all typically.
        state.primary_rate_counter.increment_by(now, value);

        let key_length_bytes: usize = key.to_raw_bytes().len();
        if key_length_bytes > self.max_key_length_bytes {
            prefix_degraded_alert!(
                self.logger,
                caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_KEY_TOO_LONG,
                log_every_n_sec = 30,
                "Omitting a {}-byte key from top keys and load distribution: exceeds \
                max_key_length_bytes {}",
                key_length_bytes,
                self.max_key_length_bytes
            );
            return;
        }

        if let Some(summary) = state.load_quantile_summaries_opt.as_mut()
            && let Err(e) = summary.insert(now, key.clone(), value)
        {
            // This is a theoretically unreachable branch. In order to avoid introducing panic code
            // in the client library, when summary.insert returns an error (impossible in practice
            // unless there is an underlying bug), we just fire an alert.
            prefix_degraded_alert!(
                self.logger,
                caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                log_every_n_sec = 30,
                "Failed to insert load-distribution observation: {}",
                e
            );
        }
        state.top_keys_counter.increment_by(now, key.clone(), value);
    }

    /// Samples the load quantile summaries with at most `cdf_point_budget` quantiles and assembles
    /// a [`LoadDistribution`]. Returns `None` when the budget is zero or no load has been recorded.
    fn build_load_distribution(
        &self,
        load_quantile_summaries: &EwmaQuantileSummaries<SliceKey>,
        cdf_point_budget: usize,
    ) -> Option<LoadDistribution> {
        if cdf_point_budget == 0 {
            return None;
        }

        let quantiles: Vec<f64> = Self::select_cdf_quantiles(cdf_point_budget);
        let mut sampled_cdf_points: Vec<(&SliceKey, f64)> =
            match load_quantile_summaries.query(&quantiles) {
                Ok(sampled) => sampled,
                Err(e) => {
                    prefix_degraded_alert!(
                        self.logger,
                        caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                        log_every_n_sec = 30,
                        "Failed to query load-distribution summary: {}",
                        e
                    );
                    return None;
                }
            };
        if sampled_cdf_points.is_empty() {
            return None;
        }
        // A key holding a large load fraction may absorb several consecutive quantile queries.
        // We deduplicate by key since duplicate keys carry the same cumulative fraction.
        sampled_cdf_points.dedup_by_key(|(key, _): &mut (&SliceKey, f64)| *key);

        let mut distinct_points: Vec<CdfPoint> = Vec::with_capacity(sampled_cdf_points.len());
        for (key, cumulative_load_fraction) in sampled_cdf_points {
            let point: CdfPoint = match CdfPoint::new(key.clone(), cumulative_load_fraction) {
                Ok(point) => point,
                Err(e) => {
                    prefix_degraded_alert!(
                        self.logger,
                        caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                        log_every_n_sec = 30,
                        "Failed to create load-distribution CDF point: {}",
                        e
                    );
                    return None;
                }
            };
            distinct_points.push(point);
        }

        // Returned cumulative fractions are lower bounds with uncertainty at most twice the
        // configured rank error. This assumes no forced compression, which emits an alert when
        // the summary can no longer preserve its accuracy guarantee.
        match LoadDistribution::new(distinct_points, 2.0 * LOAD_DISTRIBUTION_RELATIVE_ERROR) {
            Ok(load_distribution) => Some(load_distribution),
            Err(e) => {
                prefix_degraded_alert!(
                    self.logger,
                    caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
                    log_every_n_sec = 30,
                    "Failed to create load distribution: {}",
                    e
                );
                None
            }
        }
    }

    /// Chooses no more than `budget` many quantiles to sample for the load-distribution CDF. The
    /// returned quantiles are in ascending order.
    ///
    /// We select quantiles in dyadic levels: `1/2`; then `1/4, 3/4`; then `1/8, 3/8, 5/8, 7/8`; and
    /// so on. By doing this, we use the budget to provide the most important information about
    /// the load distribution first, and then use the budget to provide less important and
    /// more fine-grained details of the distribution.
    ///
    /// We choose layers of quantiles until when including the next dyadic layer would exceed the
    /// budget. For example, for budget == 10, we will choose 7 quantiles in total since the next
    /// dyadic layer (8 more quantiles) would exceed the budget.
    fn select_cdf_quantiles(budget: usize) -> Vec<f64> {
        // Rounded-down budget is always the closest (2^m - 1) value no greater than `budget`.
        // For example, for budget == 10, we have
        // budget:                0b01010
        // budget + 1:            0b01011
        // max >> leading_zeros:  0b01111
        // roundedDownBudget:     0b00111 (7)
        // We do `budget + 1` because when budget is exactly `2^m - 1`, we want to fully use it.
        let rounded_down_budget: usize = (usize::MAX >> (budget + 1).leading_zeros()) >> 1;
        let denominator: f64 = rounded_down_budget as f64 + 1.0;
        (1..=rounded_down_budget)
            .map(|numerator: usize| numerator as f64 / denominator)
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_valid_ewma_config() {
        // Test plan: verify that creating `EwmaCounter` and `LossyEwmaConfig` with the config
        // parameters does not error out.
        let start_time: DateTime<Utc> = Utc::now();

        EwmaCounter::new(start_time, EwmaCounterConfig::new(EWMA_HALF_LIFE).unwrap(), None);
        LossyEwmaCounterImpl::<SliceKey>::new(
            start_time,
            LossyEwmaConfig::new(TOP_KEYS_SUPPORT, TOP_KEYS_ERROR, EWMA_HALF_LIFE).unwrap(),
        );
    }

    #[test]
    fn test_assignment_accumulator_empty() {
        // Test plan: verify that creating an empty `AssignmentAccumulator` does not panic,
        // and that it has a generation and a slice map where no slice is assigned.
        let assignment_accumulator: AssignmentAccumulator = AssignmentAccumulator::empty();
        let slice_map: SliceMap<_> = assignment_accumulator.map;

        assert_eq!(assignment_accumulator.generation, Generation::EMPTY);

        // Verify that no slices are assigned (all entries are None)
        let assigned_slices_count: usize = slice_map.non_empty_entries().count();
        assert_eq!(
            assigned_slices_count, 0,
            "Expected no assigned slices in empty AssignmentAccumulator"
        );
    }

    #[test]
    fn test_slice_accumulator_new() {
        // Test plan: verify that creating a new `SliceAccumulator` with 0 replicas returns
        // an error, while creating it with a positive number of replicas does not.
        let primary_rate_counter: EwmaCounter =
            EwmaCounter::new(Utc::now(), EwmaCounterConfig::default(), None);
        let top_keys_counter: LossyEwmaCounterImpl<SliceKey> =
            LossyEwmaCounterImpl::new(Utc::now(), LossyEwmaConfig::default());

        let target: Target = Target::new("test-target").unwrap();

        // Test with 0 replica, verify that it returns an error.
        let result_zero_replicas: Result<SliceAccumulator, Status> = SliceAccumulator::new(
            primary_rate_counter,
            top_keys_counter,
            None,
            0,
            usize::MAX,
            &target,
        );
        match result_zero_replicas {
            Err(status) => assert!(status.code() == tonic::Code::Internal),
            Ok(_) => panic!("Expected error, but got success"),
        }

        let primary_rate_counter2: EwmaCounter =
            EwmaCounter::new(Utc::now(), EwmaCounterConfig::default(), None);
        let top_keys_counter2: LossyEwmaCounterImpl<SliceKey> =
            LossyEwmaCounterImpl::new(Utc::now(), LossyEwmaConfig::default());

        // Test with positive number of replicas, verify that it does not return an error.
        let result_positive_replicas: Result<SliceAccumulator, Status> = SliceAccumulator::new(
            primary_rate_counter2,
            top_keys_counter2,
            None,
            1,
            usize::MAX,
            &target,
        );
        assert!(result_positive_replicas.is_ok());
    }
}
