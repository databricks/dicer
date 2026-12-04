use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard, Weak};

use tonic::Status;
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::prefix_warn;
use dicer_rust_common::ClerkAssignmentCellValue;
use dicer_rust_external_types::Target;

use crate::client_metrics::record_slice_lookup_cache_target_hit;
use crate::internal_client_config::InternalClientConfig;
use crate::slice_lookup::SliceLookup;
use crate::slice_lookup_config::SliceLookupConfig;
use crate::watch_stub_manager_config::WatchStubManagerConfig;

// Ensure that `SliceLookupCache` is `Send` and `Sync`.
static_assertions::assert_impl_all!(SliceLookupCache: Send, Sync);

/// A cache of [`SliceLookup`] instances keyed by their lookup identity ([`SliceLookupConfig`]) and
/// watch connection ([`WatchStubManagerConfig`]). `subscriber_debug_name` is excluded so clients with
/// different debug names share a lookup.
///
/// The cache is used to avoid creating duplicate [`SliceLookup`] instances, and therefore
/// unnecessary assignment sync RPCs, for the same config.
///
/// `Send` + `Sync`.
///
/// Although `SliceLookup` is generic over the assignment cell value type, `SliceLookupCache`
/// hardcodes the `ClerkAssignmentCellValue` type because it only makes sense for a Clerk to reuse
/// lookups, as the original intent of the cache was a defensive measure to protect backend
/// services against misconfigured clients that create too many Clerk instances.
// The key contains interior mutability from an `ArcSwap` inside `TlsOptions`, which triggers a
// `clippy::mutable_key_type` lint. It is safe to suppress it here because that mutable state is
// excluded from the key's `Hash` and `Eq` implementations. `WatchStubManagerConfig`'s `Hash` skips
// `tls_options`, and its `Eq` never reads the contents that the `ArcSwap` mutates.
#[allow(clippy::mutable_key_type)]
pub struct SliceLookupCache {
    logger: PrefixLogger,

    /// Map of [`SliceLookup`] indexed on [`Target`] and [`LookupKey`], to enable reuse of lookups
    /// across client instances.
    ///
    /// While the key contains [`Target`] (via its [`SliceLookupConfig`]), we break it into a
    /// two-level map to get detailed tracking of lookups for metrics purposes (i.e., to distinguish
    /// between lookups for the same target with different configs).
    ///
    /// Guarded by its enclosing `Mutex`.
    slice_lookup_map: Mutex<SliceLookupMap>,
}

impl SliceLookupCache {
    /// Creates a new [`SliceLookupCache`] instance.
    #[allow(clippy::new_without_default)] // `Default` impl is redundant with `new`.
    pub fn new() -> Self {
        SliceLookupCache {
            logger: PrefixLogger::new("SliceLookupCache", ""),
            slice_lookup_map: Mutex::new(HashMap::new()),
        }
    }

    /// Returns a [`SliceLookup`] instance for the given config.
    ///
    /// Removes expired lookups and their config entries across all targets before looking up
    /// `config`. Targets with no remaining entries are also removed.
    ///
    /// If a live [`SliceLookup`] instance for the given config already exists, it is returned.
    /// Otherwise, a new [`SliceLookup`] instance is created and returned. The new instance is
    /// created by calling the provided `lookup_factory` function.
    ///
    /// Two configs share a cached lookup iff both their [`SliceLookupConfig`] and their
    /// [`WatchStubManagerConfig`] are equal, so lookups differing only in a watch-connection field
    /// (e.g. watch address or TLS options) are kept distinct.
    ///
    /// `lookup_factory` is responsible for starting the instance it creates, so both cache hits
    /// and freshly created instances are started. The caller MUST NOT call [`SliceLookup::start`]
    /// again, as it returns an error if called multiple times.
    ///
    /// # Arguments
    ///
    /// * `config` - The configuration for the [`SliceLookup`] used by the client.
    /// * `lookup_factory` - A function that creates a [`SliceLookup`] instance for the given
    ///   config.
    ///
    /// # Returns
    ///
    /// A [`SliceLookup`] instance for the given config.
    ///
    /// # Errors
    ///
    /// Returns the error produced by `lookup_factory` on a cache miss.
    #[allow(clippy::mutable_key_type)] // See `SliceLookupCache` struct for why this is safe.
    pub fn get_or_else_create(
        &self,
        config: &InternalClientConfig,
        lookup_factory: impl FnOnce() -> Result<Arc<SliceLookup<ClerkAssignmentCellValue>>, Status>,
    ) -> Result<Arc<SliceLookup<ClerkAssignmentCellValue>>, Status> {
        let mut slice_lookup_map: MutexGuard<SliceLookupMap> =
            self.slice_lookup_map.lock().unwrap();

        // Clean up expired lookups and targets with no remaining entries.
        //
        // TODO(<internal bug>): Users should have such few lookups and create new ones so infrequently
        // that looping through all existing lookups doesn't meaningfully harm performance.
        // However, if we wanted to optimize, we could have the cache be the sole manager of the
        // lookup's lifetime, returning a SliceLookupHandle and dropping the lookup from the cache
        // when all handles are dropped. This does require handing out the SliceLookupHandle to all
        // usages of the lookup, including the ClientSlicez page, so this refactor can only take
        // place after Clerk caching is rolled out everywhere. Another possible, perhaps simpler,
        // optimization is to amortize the cache scans by only doing them once every N
        // [`get_or_else_create`] calls or every N drops.
        slice_lookup_map.retain(|_, target_map| {
            target_map.retain(|_, lookup| lookup.upgrade().is_some());
            !target_map.is_empty()
        });

        // Look up the given target and target config.
        let target: &Target = &config.slice_lookup_config().target;
        let key = LookupKey {
            slice_lookup_config: config.slice_lookup_config().clone(),
            watch_stub_manager_config: config.watch_stub_manager_config().clone(),
        };
        match slice_lookup_map.get_mut(target) {
            Some(target_map) => match target_map.get(&key) {
                Some(lookup) => {
                    if let Some(lookup) = lookup.upgrade() {
                        // If the underlying value is still alive and upgrade() successfully
                        // returns an Arc, it is a cache hit for the given target.
                        record_slice_lookup_cache_target_hit(target, true);
                        Ok(lookup)
                    } else {
                        // Even with the cache cleanup above, it's possible that the upgrade()
                        // returned None, since clients use Arc<SliceLookup>s directly and may drop
                        // the Arc at any time without being subject to the cache's Mutex guard.
                        //
                        // We treat this as neither a reuse nor a config mismatch, so we create a
                        // new lookup without updating the cache target hit metrics.
                        let lookup: Arc<SliceLookup<ClerkAssignmentCellValue>> = lookup_factory()?;
                        target_map.insert(key, Arc::downgrade(&lookup));
                        Ok(lookup)
                    }
                }
                None => {
                    // The target exists, but the config does not. This is a config mismatch.
                    record_slice_lookup_cache_target_hit(target, false);
                    prefix_warn!(
                        self.logger,
                        every_n_sec = 10,
                        "SliceLookup cache miss due to config mismatch for {:?}. New config: {:?}",
                        target,
                        key
                    );
                    let lookup: Arc<SliceLookup<ClerkAssignmentCellValue>> = lookup_factory()?;
                    target_map.insert(key, Arc::downgrade(&lookup));
                    Ok(lookup)
                }
            },
            None => {
                // Neither the target nor the config exists. This is a new target.
                let mut new_target_map: HashMap<
                    LookupKey,
                    Weak<SliceLookup<ClerkAssignmentCellValue>>,
                > = HashMap::new();
                let lookup: Arc<SliceLookup<ClerkAssignmentCellValue>> = lookup_factory()?;
                new_target_map.insert(key, Arc::downgrade(&lookup));
                slice_lookup_map.insert(target.clone(), new_target_map);
                Ok(lookup)
            }
        }
    }
}

/// The cache key identifying a reusable [`SliceLookup`], combining its lookup identity
/// ([`SliceLookupConfig`]) and watch connection ([`WatchStubManagerConfig`]), excluding
/// `subscriber_debug_name`. Two clients share a cached lookup iff both parts are equal.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
struct LookupKey {
    slice_lookup_config: SliceLookupConfig,
    watch_stub_manager_config: WatchStubManagerConfig,
}

/// The full two-level map of weak references to [`SliceLookup`] instances, keyed by [`Target`] then
/// [`LookupKey`].
type SliceLookupMap =
    HashMap<Target, HashMap<LookupKey, Weak<SliceLookup<ClerkAssignmentCellValue>>>>;
