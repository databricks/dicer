use std::sync::Arc;
use std::thread;
use std::time::UNIX_EPOCH;

use caching_rust_util::hyper_log_log::HyperLogLog;
use caching_rust_util_testing::fake_clock::FakeClock;
use dicer_rust_client::SliceletKeyCardinalityEstimator;
use dicer_rust_external_types::{SliceKey, SliceKeyBuilder as _};

#[test]
fn concurrency() {
    // Test plan: make sure writing concurrently to the SliceletKeyCardinalityEstimator
    // produces the same results as writing to a HyperLogLog directly.

    const N_THREADS: usize = 32;
    const N_KEYS_PER_THREAD: usize = 10000;

    let keys: Vec<Vec<SliceKey>> = (0..N_THREADS)
        .map(|thread_idx| {
            (0..N_KEYS_PER_THREAD)
                .map(|i| {
                    SliceKey::fingerprint_builder()
                        .put_long(thread_idx as i64)
                        .put_long(i as i64)
                        .build()
                })
                .collect()
        })
        .collect();

    let mut oracle = HyperLogLog::new();
    for thread_keys in &keys {
        for key in thread_keys {
            oracle.add(key.to_raw_bytes());
        }
    }

    let key_cardinality_estimator =
        Arc::new(SliceletKeyCardinalityEstimator::new(FakeClock::create(UNIX_EPOCH).into_clock()));
    let threads: Vec<_> = keys
        .into_iter()
        .map(|thread_keys| {
            let key_cardinality_estimator = Arc::clone(&key_cardinality_estimator);
            thread::spawn(move || {
                for key in &thread_keys {
                    key_cardinality_estimator.add(key);
                }
            })
        })
        .collect();

    for thread in threads {
        thread.join().unwrap();
    }

    assert_eq!(key_cardinality_estimator.recent().estimate(), oracle.estimate());
}
