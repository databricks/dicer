use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use anyhow::anyhow;
use rand::rngs::StdRng;
use rand::{Rng, SeedableRng};
use rand::seq::SliceRandom;
use tokio::sync::Barrier;
use tokio::task::JoinHandle;
use tonic::Status;
use caching_rust_util::caching_error_code;
use caching_rust_util::caching_errors;
use caching_rust_util::prefix_info;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util_testing::fake_clock::FakeClock;
use dicer_rust_client::SliceletMetricsAccumulator;
use dicer_rust_common::{
    load_distribution_from_proto_for_test,
    slice_from_proto,
    slice_metrics_from_proto_for_test,
    Assignment,
    AssignmentBuilder,
    CdfPoint,
    Generation,
    Incarnation,
    KeyLoad,
    LoadDistribution,
    SliceAssignment,
    SliceMetrics,
    UnixTimeVersion,
};
use dicer_rust_external_types::{HighSliceKey, Slice, SliceKey, Target};
use dicer_rust_friend::Squid;
use dicer_rust_testing::data_helpers::{create_complete_slices, test_squid_with_uri};
use dicer_rust_testing::test_data::{
    SLICELET_LOAD_ACCUMULATOR_TEST_DATA, SLICELET_LOAD_ACCUMULATOR_DISTRIBUTION_TEST_DATA,
};
use dicer_rust_testing::test_slice_utils::identity_bytes;
use raf_metrics_testing::verify_encoded_counter;
use dicer_common_test_proto_test_data_proto::dicer::test::slicelet_load_accumulator_test_data_p::*;
use dicer_common_test_proto_test_data_proto::dicer::test::simple_diff_assignment_p::SimpleSliceAssignmentP;
use dicer_common_test_proto_test_data_proto::dicer::test::slicelet_load_accumulator_test_data_p::action_p::Action;
/// A global counter for generating a unique test target. Tests run sequentially, so the mutex
/// isn't strictly required, but we use it for its interior mutability.
static NEXT_ID: Mutex<i32> = Mutex::new(1);

/// Returns a new, unique `String` like "test-target-1", "test-target-2", …
pub fn next_test_target() -> String {
    // Lock the mutex to get a mutable reference to the counter.
    let mut id_guard = NEXT_ID.lock().unwrap();
    *id_guard += 1; // Increment the counter
    format!("test-target-{}", *id_guard)
}

/// A helper function that creates an `Assignment` given a generation and a non-empty, disjoint
/// and ordered vector of `SliceAssignmentP`s.
fn create_assignment_from_proto(
    generation: Generation,
    entries: &[SimpleSliceAssignmentP],
) -> Result<Assignment, Status> {
    let mut builder: AssignmentBuilder =
        Assignment::builder(/*is_frozen=*/ false, generation)?;

    if entries.is_empty() {
        return Err(Status::invalid_argument("Entries must not be empty"));
    }

    for slice_assignment_proto in entries {
        let slice = slice_from_proto(
            slice_assignment_proto
                .slice
                .as_ref()
                .ok_or_else(|| Status::invalid_argument("Missing slice in slice assignment"))?,
        )?;

        // Preallocate the vector
        let mut resources: Vec<Arc<Squid>> =
            Vec::with_capacity(slice_assignment_proto.resources.len());
        for resource in &slice_assignment_proto.resources {
            resources.push(Arc::new(test_squid_with_uri(resource)));
        }

        let slice_gen =
            Generation::from_proto(slice_assignment_proto.generation.as_ref().ok_or_else(
                || Status::invalid_argument("Missing generation in slice assignment"),
            )?)?;

        builder = builder.add_slice_assignment(
            slice.low_inclusive().clone(),
            slice.high_exclusive().to_owned(),
            &resources,
            slice_gen,
            slice_assignment_proto.primary_rate_load_opt,
            /*subslice_annotations_by_resource=*/ HashMap::new(),
        )?;
    }

    builder.build()
}

/// Helper function to assert two `SliceMetrics` instances are equal, ignoring the top keys ordering.
fn assert_slice_metrics_equal(left: &SliceMetrics, right: &SliceMetrics) {
    assert_eq!(left.primary_rate_load(), right.primary_rate_load());

    assert_eq!(left.window_low_inclusive(), right.window_low_inclusive());

    assert_eq!(left.window_high_exclusive(), right.window_high_exclusive());
    assert_eq!(left.slice(), right.slice());
    assert_eq!(left.num_replicas(), right.num_replicas());

    // Compare top keys, ignoring the order.
    let mut self_keys: Vec<KeyLoad> = left.top_keys().to_vec();
    let mut other_keys: Vec<KeyLoad> = right.top_keys().to_vec();
    self_keys.sort_by(|a: &KeyLoad, b: &KeyLoad| a.key().cmp(b.key()));
    other_keys.sort_by(|a: &KeyLoad, b: &KeyLoad| a.key().cmp(b.key()));

    assert_eq!(
        self_keys, other_keys,
        "top keys not equal: left: {:?}, right: {:?}",
        self_keys, other_keys
    );
}

/// Asserts the total attributed load metric for the given target
fn assert_total_attributed_load_metric_equals(target: &Target, expected_value: u64) {
    verify_encoded_counter(
        "dicer_slicelet_attributed_load_total",
        "Per-resource total attributed load information",
        &[("targetCluster", ""), ("targetName", target.name()), ("targetInstanceId", "")],
        expected_value,
    );
}

/// Asserts the unattributed load metric for the given target
fn assert_unattributed_metrics_metric_equals(target: &Target, expected_value: u64) {
    verify_encoded_counter(
        "dicer_slicelet_unattributed_load_total",
        "Per-resource unattributed load information",
        &[("targetCluster", ""), ("targetName", target.name()), ("targetInstanceId", "")],
        expected_value,
    );
}

/// Helper function to verify that there are no unexpected caching errors for load reporting.
fn verify_no_unexpected_caching_errors() {
    let degraded_error_count = caching_errors::get_caching_error_counter_value_for_test(
        caching_errors::Severity::Degraded,
        caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
        "SliceletMetricsAccumulator",
    );
    assert_eq!(degraded_error_count, 0);
    let critical_error_count = caching_errors::get_caching_error_counter_value_for_test(
        caching_errors::Severity::Critical,
        caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_UNEXPECTED_ERROR,
        "SliceletMetricsAccumulator",
    );
    assert_eq!(critical_error_count, 0);
}

#[test]
fn test_zero_max_key_length_is_rejected() {
    // Test plan: Verify that a zero max_key_length_bytes is rejected by SliceletMetricsAccumulator
    // factory. Only applies to Rust because Scala SliceletMetricsAccumulator doesn't accept such a
    // parameter yet.
    let target: Target = Target::new(next_test_target()).unwrap();
    let fake_clock = FakeClock::create(SystemTime::UNIX_EPOCH);
    let error: Status = SliceletMetricsAccumulator::new(
        fake_clock.into_clock(),
        target,
        /*cdf_point_budget=*/ 0,
        /*max_key_length_bytes=*/ 0,
    )
    .err()
    .expect("zero key-length limit must be rejected");
    assert_eq!(error.code(), tonic::Code::InvalidArgument);
    assert_eq!(error.message(), "max_key_length_bytes must be positive");
}

#[test]
fn test_unattributed_top_keys_exceeding_max_length_are_dropped() {
    // Test plan: Verify that keys exceeding the configured maximum length are not reported as
    // unattributed top keys. Note that the attributed case is covered by the load-distribution
    // textproto harness. Verify this by using a SliceletMetricsAccumulator whose max_key_length_bytes
    // is 4 and which has no assignment, so all load is unattributed, then incrementing load for a
    // 4-byte key and a longer key. Verify that only the 4-byte key is reported as an unattributed
    // top key, and that the longer key is dropped and fires an alert.
    let target: Target = Target::new(next_test_target()).unwrap();
    let fake_clock = FakeClock::create(SystemTime::UNIX_EPOCH);
    let accumulator: SliceletMetricsAccumulator = SliceletMetricsAccumulator::new(
        fake_clock.clone().into_clock(),
        target.clone(),
        /*cdf_point_budget=*/ 0,
        /*max_key_length_bytes=*/ 4,
    )
    .unwrap();

    accumulator.increment_primary_rate_by(&identity_bytes(b"wxyz"), 1);
    accumulator.increment_primary_rate_by(&identity_bytes(b"wxyzab"), 1);

    // Advance the time to pass the buffer so that the incremented load will be reported by the
    // accumulator.
    fake_clock.advance(Duration::from_secs(1));

    let (attributed, unattributed): (Vec<SliceMetrics>, SliceMetrics) =
        accumulator.read_slice_metrics().unwrap();
    assert!(attributed.is_empty());
    // Only the key within the limit is reported.
    assert_eq!(unattributed.top_keys().len(), 1);
    assert_eq!(unattributed.top_keys()[0].key(), &identity_bytes(b"wxyz"));

    // Only the longer key fires an alert.
    let key_too_long_alert_count: u64 = caching_errors::get_caching_error_counter_value_for_test(
        caching_errors::Severity::Degraded,
        caching_error_code::RUST_SLICELET_LOAD_ACCUMULATOR_KEY_TOO_LONG,
        target.name(),
    );
    assert_eq!(key_too_long_alert_count, 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)] // 8 worker threads for concurrency
async fn test_slicelet_metrics_accumulator_thread_safety() {
    // Test plan: Verify that `SliceletMetricsAccumulator` is thread-safe by issuing many concurrent
    // calls to **all** public methods, and checking that
    //  - the final assignment has the highest generation number.
    //  - execution completes with no deadlocks or errors.

    // Setup: Use randomness in the test, but log the seed, so that test failures can be repro'd.
    let seed: u64 = rand::rng().random();
    let logger = PrefixLogger::new("SliceletMetricsAccumulatorTest", "thread_safety");
    prefix_info!(logger, "Creating RNG with seed {}", seed);
    let mut rng: StdRng = StdRng::seed_from_u64(seed);

    let target: Target = Target::new(next_test_target()).unwrap();
    let fake_clock = FakeClock::create(SystemTime::UNIX_EPOCH);
    let clock = fake_clock.clone().into_clock();
    let accumulator: Arc<SliceletMetricsAccumulator> = Arc::new(
        SliceletMetricsAccumulator::new(
            clock, target, /* cdf_point_budget = */ 100, /* max_key_length_bytes = */ 2,
        )
        .unwrap(),
    );

    let squids: Vec<Arc<Squid>> = vec![
        Arc::new(test_squid_with_uri("s-00")),
        Arc::new(test_squid_with_uri("s-01")),
        Arc::new(test_squid_with_uri("s-02")),
    ];

    // The test assumes that the squid of the current Slicelet (i.e. SliceletMetricsAccumulator) is
    // squid1.
    let current_squid: Arc<Squid> = Arc::clone(&squids[1]);

    // SliceletMetricsAccumulator does not take a Squid as an argument, but its `on_assignment_changed`
    // method does. In production, the Squid is immutable and has the same lifetime as the Slicelet,
    // so we just need to ensure that every time we call `on_assignment_changed`, we pass the
    // currentSquid.

    // Setup: create a random array with 1000 unique generation numbers.
    // Ensure generations are unique to avoid non-deterministic behavior when multiple assignments
    // have the same highest generation.
    let num_assignments: usize = 1000;
    let mut numbers: Vec<i64> = (1..=num_assignments as i64).collect();
    numbers.shuffle(&mut rng);

    let mut generations: Vec<Generation> = Vec::with_capacity(num_assignments);
    for number in numbers {
        generations.push(Generation::new(
            Incarnation::new(42).unwrap(),
            UnixTimeVersion::from_unix_millis(number).unwrap(),
        ));
    }

    // Setup: create a random assignment for each generation.
    let random_assignments: Arc<Vec<Assignment>> = Arc::new(
        generations
            .iter()
            .map(|generation: &Generation| {
                // Create 10 random slices for each generation.
                let slices: Vec<Slice> = create_complete_slices(10);

                let mut builder: AssignmentBuilder =
                    Assignment::builder(/*is_frozen=*/ false, *generation).unwrap();

                for slice in &slices {
                    // Randomly assign 1-3 squids from our squids array to each slice
                    let num_replicas: i32 = rng.random_range(1..=3);
                    let resources: Vec<Arc<Squid>> = (0..num_replicas)
                        .map(|_| squids[rng.random_range(0..squids.len())].clone())
                        .collect();

                    let (low, high): (SliceKey, HighSliceKey) = slice.clone().into_bounds();
                    builder = builder
                        .add_slice_assignment(
                            low,
                            high,
                            &resources,
                            *generation,
                            /*primary_rate_load_opt=*/ None,
                            /*subslice_annotations_by_resource=*/ HashMap::new(),
                        )
                        .unwrap();
                }
                builder.build().unwrap()
            })
            .collect(),
    );

    let num_tasks: usize = num_assignments * 100;
    // Create a barrier to synchronize the start of all threads, this is useful for performance
    // testing and increasing the likelihood of contention.
    let barrier: Arc<Barrier> = Arc::new(Barrier::new(num_tasks + 1)); // +1 for main thread

    // We use `tokio::spawn` to create a large number of concurrent tasks. This is more efficient
    // than `std::thread::spawn` because it uses a thread pool and avoids the high cost of creating
    // an OS thread for each task, which could lead to resource exhaustion in GitHub CI.
    //
    // Setup: concurrently executes all methods:
    //  - reports load on the current Squid,
    //  - updates the assignment,
    //  - reads load,
    //  - updates metrics.
    let mut tasks: Vec<JoinHandle<()>> = Vec::with_capacity(num_tasks);
    for i in 0..=num_tasks - 1 {
        let accumulator: Arc<SliceletMetricsAccumulator> = Arc::clone(&accumulator);
        let random_assignments_clone: Arc<Vec<Assignment>> = Arc::clone(&random_assignments);
        let squid: Arc<Squid> = Arc::clone(&current_squid);
        let barrier_clone: Arc<Barrier> = Arc::clone(&barrier);
        tasks.push(tokio::spawn(async move {
            let choice: usize = i % 100;
            barrier_clone.wait().await; // Wait for all threads to start before proceeding.
            match choice {
                0 => {
                    let assignment: &Assignment = &random_assignments_clone[i / 100];
                    accumulator.on_assignment_changed(&squid, assignment);
                }
                66 => {
                    accumulator.read_slice_metrics().unwrap();
                }
                _ => {
                    // increment_primary_rate_by should be much more frequent.
                    let slice_key: SliceKey = identity_bytes(&(i as i32 % 100).to_be_bytes());
                    accumulator.increment_primary_rate_by(&slice_key, 1);
                }
            }
        }));
    }

    // let start = std::time::Instant::now(); // Uncomment this line to measure performance.
    barrier.wait().await; // Wait for all threads to start before proceeding.

    // Should complete without deadlocks or errors.
    for task in tasks {
        task.await.unwrap();
    }
    // let duration = start.elapsed(); // Uncomment this and the next lines to measure performance.
    // println!("Executed {} tasks in {:?}", num_tasks, duration);

    let (attributed_metrics, _): (Vec<SliceMetrics>, SliceMetrics) =
        accumulator.read_slice_metrics().unwrap();

    // Gets the assignment with the highest generation number.
    let highest_generation_assignment: &Assignment = random_assignments
        .iter()
        .max_by_key(|assignment| assignment.generation())
        .unwrap();

    // Verify that the final assigned slices match the assignment with the highest generation.
    let expected_assigned_slices: Vec<Slice> = highest_generation_assignment
        .get_assigned_slice_assignments(&current_squid)
        .iter()
        .map(|sa: &SliceAssignment| {
            let low_inclusive: SliceKey = sa.low_inclusive_key().to_owned();
            let high_exclusive: HighSliceKey = sa.high_exclusive_key().to_owned();
            Slice::new(low_inclusive, high_exclusive).unwrap()
        })
        .collect();

    let actual_assigned_slices: Vec<Slice> = attributed_metrics
        .iter()
        .map(|sl: &SliceMetrics| sl.slice().clone())
        .collect();

    assert_eq!(
        actual_assigned_slices, expected_assigned_slices,
        "Expected assigned slices do not match actual assigned slices. \
         Expected: {:?}, Actual: {:?}",
        expected_assigned_slices, actual_assigned_slices
    );
    verify_no_unexpected_caching_errors();
}

/// Performs actions for the proto test data on the accumulator, marked as `async` to allow
/// asynchronous operations like clock advancement.
async fn perform_actions(
    accumulator: &SliceletMetricsAccumulator,
    target: &Target,
    actions: &[ActionP],
    clock: &FakeClock,
) -> anyhow::Result<()> {
    // Track the last recorded unattributed / total attributed load for decay checks, updated in
    // `check_unattributed_metrics` and `check_attributed_metrics`.
    let mut last_unattributed_metrics_opt: Option<f64> = None;
    let mut last_total_attributed_load_opt: Option<f64> = None;

    for action in actions {
        match &action.action {
            Some(Action::IncrementPrimaryLoad(proto)) => {
                let key: SliceKey = match &proto.bytes_key {
                    Some(bytes) => identity_bytes(bytes),
                    None => SliceKey::MIN, // Default to the minimum SliceKey
                };
                accumulator.increment_primary_rate_by(&key, proto.value.unwrap_or_default());
            }

            Some(Action::AdvanceClock(proto)) => {
                // The default advance time is 1 second if the proto is empty.
                let seconds: u64 = u64::try_from(proto.seconds.unwrap_or(1))
                    .expect("advance_clock seconds must be non-negative");
                clock.advance(Duration::from_secs(seconds));
            }

            Some(Action::ChangeAssignment(proto)) => {
                let squid: Squid = test_squid_with_uri(proto.current_squid());
                let generation = Generation::from_proto(&proto.generation.unwrap_or_default())?;
                let assignment: Assignment =
                    create_assignment_from_proto(generation, &proto.new_assignment)?;
                accumulator.on_assignment_changed(&squid, &assignment);
            }

            Some(Action::CheckUnattributedLoad(proto)) => {
                let total_unattributed_metrics = check_unattributed_metrics(
                    accumulator,
                    target,
                    proto,
                    last_unattributed_metrics_opt,
                )?;
                last_unattributed_metrics_opt = Some(total_unattributed_metrics);
            }

            Some(Action::CheckAttributedLoads(proto)) => {
                let total_load: f64 = check_attributed_metrics(
                    accumulator,
                    target,
                    proto,
                    last_total_attributed_load_opt,
                )?;
                last_total_attributed_load_opt = Some(total_load);
            }

            None => return Err(anyhow!("unknown or missing action")),
        }
    }
    verify_no_unexpected_caching_errors();
    Ok(())
}

/// Checks the unattributed load based on the proto data, and returns the load.
fn check_unattributed_metrics(
    accumulator: &SliceletMetricsAccumulator,
    target: &Target,
    proto: &CheckUnattributedLoadP,
    last_recorded_load_opt: Option<f64>,
) -> anyhow::Result<f64> {
    let debug_message = proto.debug_msg.as_deref().unwrap_or("No debug message");
    let (_, unattributed_metrics): (_, SliceMetrics) = accumulator.read_slice_metrics()?;

    if let Some(expected_value) = proto.expected_value
        && (unattributed_metrics.primary_rate_load() - expected_value).abs() > f64::EPSILON
    {
        return Err(anyhow!(
            "{}: expected unattributed load {:?}, but got {:?}",
            debug_message,
            expected_value,
            unattributed_metrics.primary_rate_load()
        ));
    }

    if proto.expected_decay() {
        let previous_total: f64 =
            last_recorded_load_opt.expect("previous total load is required for decay check");

        // Verify that the unattributed load has decayed since the last check.
        if unattributed_metrics.primary_rate_load() >= previous_total {
            return Err(anyhow!(
                "{}: expected unattributed load to decay, but got {} >= {}",
                debug_message,
                unattributed_metrics.primary_rate_load(),
                previous_total
            ));
        }
    }

    if let Some(expected_value) = proto.expected_counter_value {
        // Verify the unattributed load metric matches the expected value.
        assert_unattributed_metrics_metric_equals(target, expected_value as u64);
    }

    if unattributed_metrics.load_distribution_opt().is_some() {
        return Err(anyhow!(
            "{}: unattributed load must not include a distribution",
            debug_message
        ));
    }

    Ok(unattributed_metrics.primary_rate_load())
}

/// Checks the attributed loads based on the proto data, and returns the sum load across all
/// attributed Slices.
fn check_attributed_metrics(
    accumulator: &SliceletMetricsAccumulator,
    target: &Target,
    proto: &CheckAttributedLoadsP,
    last_recorded_load_opt: Option<f64>,
) -> anyhow::Result<f64> {
    let debug_message = proto.debug_msg.as_deref().unwrap_or("No debug message");
    let (attributed_metrics, _): (Vec<SliceMetrics>, _) = accumulator.read_slice_metrics()?;

    let total: f64 = attributed_metrics
        .iter()
        .map(|slice_metrics: &SliceMetrics| slice_metrics.primary_rate_load())
        .sum();

    if let Some(expected_size) = proto.expected_size
        && expected_size as usize != attributed_metrics.len()
    {
        return Err(anyhow!(
            "{}: expected {} attributed loads, but got {}",
            debug_message,
            expected_size,
            attributed_metrics.len()
        ));
    }

    // Compare the expected slice info with the actual attributed loads.
    if !proto.expected_slice_info.is_empty() {
        if proto.expected_slice_info.len() != attributed_metrics.len() {
            return Err(anyhow!(
                "{}: expected {} slices, but got {}",
                debug_message,
                proto.expected_slice_info.len(),
                attributed_metrics.len()
            ));
        }

        for (actual, expected) in attributed_metrics
            .iter()
            .zip(proto.expected_slice_info.iter())
        {
            // Verify the slices match.
            let expected_slice: Slice =
                slice_from_proto(&expected.slice.clone().unwrap_or_default())?;
            if *actual.slice() != expected_slice {
                return Err(anyhow!(
                    "{}: expected slice {:?}, but got {:?}",
                    debug_message,
                    expected_slice,
                    actual.slice()
                ));
            }

            let expected_distribution_opt: Option<LoadDistribution> = expected
                .expected_load_distribution
                .as_ref()
                .map(load_distribution_from_proto_for_test)
                .transpose()?;
            let distributions_match: bool =
                match (actual.load_distribution_opt(), expected_distribution_opt.as_ref()) {
                    (None, None) => true,
                    (Some(actual), Some(expected)) => {
                        let same_length_and_max_error: bool = actual.max_error_fraction()
                            == expected.max_error_fraction()
                            && actual.points().len() == expected.points().len();
                        // Allow floating-point rounding in cumulative fractions from EWMA
                        // amplification and normalization.
                        let same_points: bool = actual.points().iter().zip(expected.points()).all(
                            |(actual, expected): (&CdfPoint, &CdfPoint)| {
                                let fraction_diff: f64 = actual.cumulative_load_fraction()
                                    - expected.cumulative_load_fraction();
                                actual.key() == expected.key() && fraction_diff.abs() <= 1e-9
                            },
                        );
                        same_length_and_max_error && same_points
                    }
                    _ => false,
                };
            if !distributions_match {
                return Err(anyhow!(
                    "{}: Slice {:?}: expected distribution {:?}, but got {:?}",
                    debug_message,
                    actual.slice(),
                    expected_distribution_opt,
                    actual.load_distribution_opt()
                ));
            }

            if let Some(approximate_load) = expected.approximate_primary_load {
                // Verify the primary rate load is approximately equal to the expected value,
                // allowing a 0.1 margin of error.
                if (actual.primary_rate_load() - approximate_load).abs() > 0.1 {
                    return Err(anyhow!(
                        "{}: expected approximate primary load {:?}, but got {:?}",
                        debug_message,
                        approximate_load,
                        actual.primary_rate_load()
                    ));
                }
            }

            if !expected.top_slice_keys.is_empty() {
                // top keys check, ignoring order
                let mut expected_top_keys_sorted: Vec<SliceKey> = expected
                    .top_slice_keys
                    .iter()
                    .map(|bytes| identity_bytes(bytes))
                    .collect();
                expected_top_keys_sorted.sort();

                let mut actual_top_keys_sorted: Vec<SliceKey> = actual
                    .top_keys()
                    .iter()
                    .map(|key_load| key_load.key().to_owned())
                    .collect();
                actual_top_keys_sorted.sort();

                if expected_top_keys_sorted != actual_top_keys_sorted {
                    return Err(anyhow!(
                        "{}: expected top keys {:?}, but got {:?}",
                        debug_message,
                        expected_top_keys_sorted,
                        actual_top_keys_sorted
                    ));
                }
            }
        }
    }

    if proto.expected_decay() {
        let previous_total: f64 =
            last_recorded_load_opt.expect("previous total load is required for decay check");

        // Verify that the unattributed load has decayed since the last check.
        if total >= previous_total {
            return Err(anyhow!(
                "{}: expected total load to decay, but got {} >= {}",
                debug_message,
                total,
                previous_total
            ));
        }
    }

    if let Some(expected_counter_value) = proto.expected_counter_value {
        // Verify the total attributed load metric matches the expected value.
        assert_total_attributed_load_metric_equals(target, expected_counter_value as u64);
    }

    // Exact slice loads check.
    if !proto.expected_loads.is_empty() {
        let expected_slice_loads: Vec<SliceMetrics> = proto
            .expected_loads
            .iter()
            .map(slice_metrics_from_proto_for_test)
            .collect::<Result<Vec<_>, _>>()?;

        if expected_slice_loads.len() != attributed_metrics.len() {
            return Err(anyhow!(
                "{}: expected {} slice loads, but got {}",
                debug_message,
                expected_slice_loads.len(),
                attributed_metrics.len()
            ));
        }

        for (actual, expected) in attributed_metrics.iter().zip(expected_slice_loads.iter()) {
            assert_slice_metrics_equal(actual, expected);
        }
    }

    // Return the total primary rate load for further assertions (like decay check) if needed.
    Ok(total)
}

/// Runs a series of valid cases.
async fn run_valid_cases(valid_cases: &[ValidCaseP]) {
    for valid_case in valid_cases {
        let test_name: &str = valid_case.name.as_ref().unwrap();
        let target: Target = Target::new(next_test_target()).unwrap();
        let fake_clock = FakeClock::create(SystemTime::UNIX_EPOCH);

        // Resolve the factory parameters for SliceletMetricsAccumulator.
        let (cdf_point_budget, max_key_length_bytes): (usize, usize) = {
            match valid_case.factory_parameter_opt {
                Some(factory_parameter) => (
                    factory_parameter
                        .cdf_point_budget
                        .expect("cdf_point_budget is required") as usize,
                    factory_parameter
                        .max_key_length_bytes
                        .expect("max_key_length_bytes is required") as usize,
                ),
                // Empty factory parameters config means using default parameters as follows.
                None => (0usize, usize::MAX),
            }
        };

        let accumulator: SliceletMetricsAccumulator = SliceletMetricsAccumulator::new(
            fake_clock.clone().into_clock(),
            target.clone(),
            cdf_point_budget,
            max_key_length_bytes,
        )
        .unwrap();

        let result = perform_actions(&accumulator, &target, &valid_case.actions, &fake_clock).await;
        if let Err(err) = result {
            panic!("Unexpected failure for {} with {:?}", test_name, err);
        }
    }
}

#[tokio::test]
async fn test_basic_valid_cases() {
    // Test plan: Verify that SliceletMetricsAccumulator correctly handles basic valid cases that do
    // not create load distributions -- no errors and all actions execute successfully.
    run_valid_cases(&SLICELET_LOAD_ACCUMULATOR_TEST_DATA.valid_cases).await;
}

// Separated from test_basic_valid_cases because Scala SliceletMetricsAccumulator doesn't support load
// distribution.
#[tokio::test]
async fn test_load_distribution_cases() {
    // Test plan: Verify that SliceletMetricsAccumulator correctly handles load distribution cases.
    // No errors and all actions execute successfully.
    run_valid_cases(&SLICELET_LOAD_ACCUMULATOR_DISTRIBUTION_TEST_DATA.valid_cases).await;
}
