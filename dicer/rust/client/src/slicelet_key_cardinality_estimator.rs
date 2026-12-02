use std::array;
use std::sync::Mutex;
use std::time::Duration;

use rand::seq::IndexedRandom as _;
use caching_rust_util::hyper_log_log::HyperLogLog;
use caching_rust_util::sliding_hyper_log_log::SlidingHyperLogLog;
use caching_rust_util::Clock;
use dicer_rust_external_types::SliceKey;

/// SliceletKeyCardinalityEstimator is used for keeping running estimate of the cardinality of the
/// keyspace of a user of Dicer for the purposes of reporting metrics. Dicer is only capable of
/// rebalancing effectively when |keys| >> |slicelets|, so this is important information to
/// understand usage of Dicer.
pub struct SliceletKeyCardinalityEstimator {
    // Because [`add()`] is called from the Slicelet's `increment_load_by`, throughput is quite
    // important. The natural implementation in here would be to just use a [single mutex][1], but
    // it's important for this to be as cheap as possible.
    //
    // Fortunately, HyperLogLogs stripe trivially because they support `merge()`. Writes can go to
    // any of a set of HyperLogLogs, and then results can be recovered by merging all of them.
    //
    // [1]: <internal link>.md#preemptive-isolation-domain
    stripes: [Mutex<SlidingHyperLogLog>; Self::N_STRIPES],

    clock: Clock,
}

impl SliceletKeyCardinalityEstimator {
    // The number of stripes. Each stripe is a mutex, so more stripes reduces contention in
    // [`add()`] at the cost of more space (each SlidingHyperLogLog costs ~1KB) and a slower
    // [`recent()`]. A choice on the order of number of expected cores should do fine - it's likely
    // the process is doing work other than just [`increment_load_by`].
    const N_STRIPES: usize = 32;

    // The retention window for the Slicelet's definition of "recent."
    const RETENTION: Duration = Duration::from_secs(60);

    pub fn new(clock: Clock) -> Self {
        Self {
            stripes: array::from_fn(|_| Mutex::new(SlidingHyperLogLog::new(Self::RETENTION))),
            clock,
        }
    }

    /// Add the given key to the cardinality estimate.
    pub fn add(&self, key: &SliceKey) {
        let now = self.clock.instant();
        // Any choice of stripe is legal here and will produce the same results. rand::rng() uses a
        // cheap thread-local.
        let stripe_lock = self
            .stripes
            .choose(&mut rand::rng())
            .expect("stripes always non-empty");
        let mut stripe = stripe_lock.lock().unwrap();
        stripe.add(now, key.to_raw_bytes());
    }

    /// Returns a HyperLogLog representing the estimate of the cardinality of recently observed
    /// keys. Returned as a HyperLogLog rather than the raw estimate so that it can be merged with
    /// estimates from other Slicelets without double-counting.
    pub fn recent(&self) -> HyperLogLog {
        let now = self.clock.instant();
        let mut merged = HyperLogLog::new();
        for stripe_lock in &self.stripes {
            let stripe = stripe_lock.lock().unwrap();
            merged.merge_from(&stripe.recent(now));
        }
        merged
    }
}
