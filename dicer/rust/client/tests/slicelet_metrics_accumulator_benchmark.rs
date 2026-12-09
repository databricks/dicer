/// Benchmark for [`SliceletMetricsAccumulator`].
///
/// It benchmarks `increment_primary_rate_by` on a single thread and on multiple threads, as well as
/// `read_slice_metrics`. Each benchmark runs with load distribution reporting disabled (CDF point budget of
/// zero) and enabled, to measure the overhead of recording and summarizing per-Slice load
/// distributions.
///
/// Run with:
/// ```
/// $ bazel run //dicer/rust/client:slicelet_metrics_accumulator_benchmark -c opt -- --bench
/// ```
///
/// Results on 2026-10-26 (32 vCPU Intel(R) Xeon(R) 6975P-C):
///
/// ```
/// load-distribution-disabled/increment-primary-rate-by-1-thread
///                         time:   [160.75 ns 162.81 ns 166.31 ns]
///                         thrpt:  [6.0128 Melem/s 6.1421 Melem/s 6.2209 Melem/s]
/// load-distribution-disabled/increment-primary-rate-by-16-threads
///                         time:   [506.98 ns 507.70 ns 508.38 ns]
///                         thrpt:  [1.9670 Melem/s 1.9697 Melem/s 1.9725 Melem/s]
/// load-distribution-disabled/read-load
///                         time:   [36.405 µs 36.663 µs 37.141 µs]
///                         thrpt:  [26.924 Kelem/s 27.275 Kelem/s 27.469 Kelem/s]
/// load-distribution-enabled/increment-primary-rate-by-1-thread
///                         time:   [248.60 ns 248.90 ns 249.18 ns]
///                         thrpt:  [4.0132 Melem/s 4.0177 Melem/s 4.0226 Melem/s]
/// load-distribution-enabled/increment-primary-rate-by-16-threads
///                         time:   [526.21 ns 526.94 ns 527.69 ns]
///                         thrpt:  [1.8950 Melem/s 1.8978 Melem/s 1.9004 Melem/s]
/// load-distribution-enabled/read-load
///                         time:   [170.34 µs 170.57 µs 170.80 µs]
///                         thrpt:  [5.8549 Kelem/s 5.8627 Kelem/s 5.8706 Kelem/s]
/// ```
///
/// With load distribution enabled, a single-threaded increment costs ~86 ns (~53%) more, due to
/// the per-Slice quantile summary insertion. With 16 threads, contention on the accumulator's
/// shared state dominates and both configurations take ~510-530 ns per increment (aggregate
/// throughput), so the distribution overhead is mostly hidden (~4%). `read_slice_metrics` is ~4.7x slower
/// with load distribution enabled because it summarizes each Slice's recorded keys into CDF points,
/// but it runs only once per load report.
use std::collections::HashMap;
use std::sync::Arc;
use std::thread;
use std::time::Instant;

use criterion::measurement::WallTime;
use criterion::{black_box, BenchmarkGroup, Criterion, Throughput};
use caching_rust_util::system_clock;
use dicer_rust_client::SliceletMetricsAccumulator;
use dicer_rust_common::{
    Assignment,
    AssignmentBuilder,
    Generation,
    Incarnation,
    UnixTimeVersion,
};
use dicer_rust_external_types::{HighSliceKey, SliceKey, Target};
use dicer_rust_friend::Squid;
use dicer_rust_testing::data_helpers::{create_complete_slices, test_squid_with_uri};
use dicer_rust_testing::test_slice_utils::identity_u64;

/// CDF point budget used when load distribution reporting is enabled. Matches the Slicelet's
/// production budget (`LOAD_DISTRIBUTION_CDF_POINT_BUDGET_PER_SLICELET` in `slicelet_impl.rs`).
const ENABLED_CDF_POINT_BUDGET: usize = 100;

/// Maximum key length recorded in load reports. Matches the Slicelet's production value
/// (`SLICELET_LOAD_DISTRIBUTION_MAX_KEY_LENGTH_BYTES` in `slicelet_impl.rs`).
const MAX_KEY_LENGTH_BYTES: usize = 64;

/// Number of Slices in the assignment, all assigned to the benchmarked Slicelet. Set to the
/// maximum average Slices per resource that the Dicer Algorithm allows.
const NUM_SLICES: usize = 64;

/// Number of pre-created random keys to cycle through, so that key creation is excluded from the
/// measured time.
const NUM_KEYS: usize = 4096;

/// Number of threads for the multi-thread benchmarks.
const MULTI_THREAD_NUM_THREADS: usize = 16;

/// Creates an accumulator for `target_name` with `cdf_point_budget`, and assigns it every Slice of
/// an assignment with [`NUM_SLICES`] Slices.
fn create_assigned_accumulator(
    target_name: &str,
    cdf_point_budget: usize,
) -> SliceletMetricsAccumulator {
    let target: Target = Target::new(target_name).expect("Failed to create Target");
    let accumulator = SliceletMetricsAccumulator::new(
        system_clock(),
        target,
        cdf_point_budget,
        MAX_KEY_LENGTH_BYTES,
    )
    .expect("Creation of SliceletMetricsAccumulator won't fail because parameters are all valie");

    // An arbitrary squid for the accumulator.
    let squid: Arc<Squid> = Arc::new(test_squid_with_uri("s-00"));
    let generation = Generation::new(
        Incarnation::new(42).expect("Failed to create Incarnation"),
        UnixTimeVersion::from_unix_millis(1).expect("Failed to create UnixTimeVersion"),
    );
    let mut builder: AssignmentBuilder = Assignment::builder(/*is_frozen=*/ false, generation)
        .expect("Creation of AssignmentBuilder should not fail");
    for slice in create_complete_slices(NUM_SLICES) {
        let (low, high): (SliceKey, HighSliceKey) = slice.into_bounds();
        builder = builder
            .add_slice_assignment(
                low,
                high,
                &[Arc::clone(&squid)],
                generation,
                /*primary_rate_load_opt=*/ None,
                /*subslice_annotations_by_resource=*/ HashMap::new(),
            )
            .expect("Failed to add Slice assignment");
    }
    let assignment: Assignment = builder
        .build()
        .expect("Assignment should not failed to build because all the inputs are valid");
    accumulator.on_assignment_changed(&squid, &assignment);
    accumulator
}

/// Benchmarks `increment_primary_rate_by` on a single thread, cycling through `keys`.
fn benchmark_increment_single_thread(
    group: &mut BenchmarkGroup<WallTime>,
    accumulator: &SliceletMetricsAccumulator,
    keys: &[SliceKey],
) {
    group.bench_function("increment-primary-rate-by-1-thread", |bencher| {
        let mut i: usize = 0;
        bencher.iter(|| {
            accumulator.increment_primary_rate_by(black_box(&keys[i % keys.len()]), 1);
            i += 1;
        })
    });
}

/// Benchmarks `increment_primary_rate_by` on [`MULTI_THREAD_NUM_THREADS`] threads concurrently,
/// each cycling through `keys` from a different offset. The throughput is reported in terms of
/// total operations per second across all threads.
fn benchmark_increment_multi_thread(
    group: &mut BenchmarkGroup<WallTime>,
    accumulator: &SliceletMetricsAccumulator,
    keys: &[SliceKey],
) {
    group.bench_function(
        format!("increment-primary-rate-by-{MULTI_THREAD_NUM_THREADS}-threads"),
        |bencher| {
            bencher.iter_custom(|iters| {
                let iters_per_thread: u64 = (iters / MULTI_THREAD_NUM_THREADS as u64).max(1);
                let start: Instant = Instant::now();
                // Use scoped threads to avoid creating static or Arc-wrapped shared data.
                thread::scope(|scope| {
                    for thread_index in 0..MULTI_THREAD_NUM_THREADS {
                        scope.spawn(move || {
                            // Start each thread at a different offset to spread keys over Slices.
                            let offset: usize =
                                thread_index * keys.len() / MULTI_THREAD_NUM_THREADS;
                            for i in 0..iters_per_thread as usize {
                                let key: &SliceKey = &keys[(offset + i) % keys.len()];
                                accumulator.increment_primary_rate_by(black_box(key), 1);
                            }
                        });
                    }
                });
                start.elapsed()
            })
        },
    );
}

/// Benchmarks `read_slice_metrics` after recording load for every key in `keys`, which is the work a
/// Slicelet does for each load report.
fn benchmark_read_slice_metrics(
    group: &mut BenchmarkGroup<WallTime>,
    accumulator: &SliceletMetricsAccumulator,
    keys: &[SliceKey],
) {
    for key in keys {
        accumulator.increment_primary_rate_by(key, 1);
    }
    group.bench_function("read-load", |bencher| {
        bencher.iter(|| black_box(accumulator.read_slice_metrics()))
    });
}

/// Runs all benchmarks in a group named `name` against a fresh accumulator with
/// `cdf_point_budget`.
fn benchmark_accumulator(
    criterion: &mut Criterion,
    name: &str,
    cdf_point_budget: usize,
    keys: &[SliceKey],
) {
    // Use a distinct target per group so that their metrics do not mix.
    let accumulator: SliceletMetricsAccumulator =
        create_assigned_accumulator(name, cdf_point_budget);

    let mut group: BenchmarkGroup<WallTime> = criterion.benchmark_group(name);
    group.throughput(Throughput::Elements(1));
    benchmark_increment_single_thread(&mut group, &accumulator, keys);
    benchmark_increment_multi_thread(&mut group, &accumulator, keys);
    benchmark_read_slice_metrics(&mut group, &accumulator, keys);
    group.finish();
}

fn main() {
    let keys: Vec<SliceKey> = (0..NUM_KEYS)
        .map(|_| identity_u64(rand::random::<u64>()))
        .collect();

    let mut criterion = Criterion::default().configure_from_args();

    benchmark_accumulator(
        &mut criterion,
        "load-distribution-disabled",
        /*cdf_point_budget=*/ 0,
        &keys,
    );
    benchmark_accumulator(
        &mut criterion,
        "load-distribution-enabled",
        ENABLED_CDF_POINT_BUDGET,
        &keys,
    );

    criterion.final_summary();
}
