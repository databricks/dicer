//! Routes keys to application-defined stubs using Dicer assignments.

use std::collections::HashSet;
use std::sync::Arc;
use std::time::Duration;

use moka::sync::Cache;
use rand::prelude::{IndexedRandom, SliceRandom};
use caching_rust_util::consistent_hash_ring::ConsistentHashRing;
use caching_rust_util::watch_cell::{Ref, Watcher};
use dicer_client_proto_client_proto_library::dicer::RetryTokenP;
use dicer_rust_common::{
    Assignment,
    AssignmentCellValue,
    ClerkAssignment,
    ClerkAssignmentCellValue,
    ClerkAssignmentRingMapper,
    SliceAssignment,
    SliceInfo,
    SliceMap,
};
use dicer_rust_external_types::{ResourceAddress, SliceKey};
use dicer_rust_friend::Squid;

use crate::{ClerkMetrics, ResourceType};

/// Type alias for the boxed stub factory function.
type StubFactory<S> = Box<dyn Fn(&ResourceAddress) -> anyhow::Result<S> + Send + Sync + 'static>;

/// Abstraction to route keys to application-defined stubs.
///
/// The implementation uses the Dicer assignment to map the key to a [`ResourceAddress`], and then
/// calls an application-supplied stub factory to map the address to a stub. As an optimization,
/// it caches the resulting stub for a configurable period of time before asking the application
/// to recreate it.
pub struct ResourceRouter<S> {
    /// A watcher for the assignment cell to get the latest assignment.
    assignment_watcher: Watcher<ClerkAssignmentCellValue>,

    /// Application-supplied function to create a stub given a resource address.
    stub_factory: StubFactory<S>,

    /// Cached map from Squids to stubs, to avoid creating new stubs on each request.
    stub_cache: Cache<Arc<Squid>, S>,

    /// Picks a squid for retry-aware lookups, given a retry token and the latest assignment.
    retry_aware_picker: RetryAwarePicker,
}

impl<S> ResourceRouter<S>
where
    S: Clone + Send + Sync + 'static,
{
    /// Creates a new `ResourceRouter`.
    ///
    /// # Arguments
    ///
    /// * `assignment_watcher` - A watcher for the assignment cell to get the latest assignment.
    /// * `stub_factory` - Application-supplied function to create a stub given a resource address.
    /// * `stub_cache_time` - How long stubs are cached before being recreated when not accessed.
    pub fn new(
        assignment_watcher: Watcher<ClerkAssignmentCellValue>,
        stub_factory: StubFactory<S>,
        stub_cache_time: Duration,
    ) -> Self {
        let stub_cache: Cache<Arc<Squid>, S> =
            Cache::builder().time_to_idle(stub_cache_time).build();

        let retry_aware_picker: RetryAwarePicker =
            RetryAwarePicker::new(assignment_watcher.clone());

        ResourceRouter {
            assignment_watcher,
            stub_factory,
            stub_cache,
            retry_aware_picker,
        }
    }

    /// Given a key, returns the corresponding stub, using Dicer to map the key to a resource
    /// address and the stub factory to map the address to a stub.
    ///
    /// # Returns
    ///
    /// * `Ok(Some(stub))` - Successfully got a stub for the key. When multiple resources are
    ///   assigned to the key (due to asymmetric key replication), one is chosen uniformly at
    ///   random.
    /// * `Ok(None)` - No assignment is currently known (Clerk not ready), or the key has no
    ///   resources assigned.
    /// * `Err(e)` - The stub factory failed to create a stub.
    pub fn get_stub_for_key(&self, key: &SliceKey) -> anyhow::Result<Option<S>> {
        // Look up the slice assignment for this key, and get the resources assigned to it.
        let assignment: Ref<ClerkAssignmentCellValue> = self.assignment_watcher.get();
        let slice_assignment: SliceAssignment = match assignment.assignment_opt() {
            Some(a) => a.look_up(key),
            None => return Ok(None), // No assignment is known yet.
        };
        let resources: &[Arc<Squid>] = slice_assignment.resources();

        // Randomly select one of the resources assigned to the key. If no resources are assigned,
        // return None.
        let squid: &Arc<Squid> = match resources.choose(&mut rand::rng()) {
            Some(squid) => squid,
            None => return Ok(None),
        };

        self.get_or_create_stub(squid).map(Some)
    }

    /// Returns stubs for all resources assigned to `key` from one assignment snapshot.
    /// Returns an empty vector if no assignment is known. The order is unspecified.
    /// Returns an error if the stub factory fails for any resource.
    pub fn get_all_stubs_for_key(&self, key: &SliceKey) -> anyhow::Result<Vec<S>> {
        let assignment: Ref<ClerkAssignmentCellValue> = self.assignment_watcher.get();
        let slice_assignment: SliceAssignment = match assignment.assignment_opt() {
            Some(assignment) => assignment.look_up(key),
            None => return Ok(Vec::new()),
        };
        let mut stubs: Vec<S> = slice_assignment
            .resources()
            .iter()
            .map(|squid: &Arc<Squid>| self.get_or_create_stub(squid))
            .collect::<anyhow::Result<Vec<S>>>()?;
        // Shuffle so that a caller that always uses the first stub does not send all its load to
        // the same replica.
        stubs.shuffle(&mut rand::rng());
        Ok(stubs)
    }

    /// Two-level sharding variant of [`Self::get_stub_for_key`]. The `primary_key` selects the set
    /// of resources that own it in the assignment, and the `secondary_key` deterministically
    /// selects one resource among that set. The same `(primary_key, secondary_key)` pair resolves
    /// to the same resource under the same assignment.
    ///
    /// # Returns
    ///
    /// * `Ok(Some(stub))` - Successfully got a stub for the key pair.
    /// * `Ok(None)` - No assignment is currently known (Clerk not ready).
    /// * `Err(e)` - The stub factory failed to create a stub, or the selected slice unexpectedly
    ///   has no assigned resources.
    pub fn get_stub_for_key_two_level(
        &self,
        primary_key: &SliceKey,
        secondary_key: &SliceKey,
    ) -> anyhow::Result<Option<S>> {
        // Read the assignment and its routing metadata from the same snapshot.
        let cell_value: Ref<ClerkAssignmentCellValue> = self.assignment_watcher.get();
        let clerk_assignment: &ClerkAssignment = match cell_value.clerk_assignment_opt() {
            Some(clerk_assignment) => clerk_assignment,
            None => return Ok(None), // No assignment is known yet.
        };
        let slice_info_map: &SliceMap<SliceInfo> = clerk_assignment.slice_info_map();
        let slice_info: &SliceInfo = slice_info_map.look_up(primary_key).value();

        let ring_opt: Option<&ConsistentHashRing<ClerkAssignmentRingMapper>> =
            slice_info.two_level_hash_ring_opt();
        let slice_assignment: SliceAssignment;
        let squid: &Arc<Squid> = match ring_opt {
            Some(ring) => ring.lookup(secondary_key),
            None => {
                slice_assignment = clerk_assignment.assignment().look_up(primary_key);
                match slice_assignment.resources().first() {
                    Some(squid) => squid,
                    // Unreachable: a slice assignment always has at least one resource (enforced by
                    // `InternalSliceAssignment` construction). We prefer returning an error over
                    // panicking.
                    None => {
                        return Err(anyhow::anyhow!(
                            "Slice assignment for {primary_key:?} unexpectedly has no resources: \
                             {slice_assignment:?}"
                        ))
                    }
                }
            }
        };

        self.get_or_create_stub(squid).map(Some)
    }

    /// See [`crate::ClerkImpl::get_next_stub_for_key`] for spec details.
    ///
    /// `metrics` is a reference to [`ClerkMetrics`] for metric reporting.
    pub fn get_next_stub_for_key(
        &self,
        key: &SliceKey,
        retry_token_opt: Option<RetryTokenImpl>,
        metrics: &ClerkMetrics,
    ) -> anyhow::Result<Option<(S, RetryTokenImpl)>> {
        match self
            .retry_aware_picker
            .get_squid_for_key(key, retry_token_opt, metrics)?
        {
            Some((squid, new_token)) => {
                // Observes the number of resources picked so far.
                metrics.observe_get_next_stub_for_key_picked_resource_count(
                    new_token.picked_resources().len(),
                );
                let stub: S = self.get_or_create_stub(&squid)?;
                Ok(Some((stub, new_token)))
            }
            None => Ok(None),
        }
    }

    /// Converts a given [`Squid`] to a stub, looking it up in the cache if present or creating and
    /// caching it via the stub factory if not.
    fn get_or_create_stub(&self, squid: &Arc<Squid>) -> anyhow::Result<S> {
        let resource_address: &ResourceAddress = squid.resource_address();
        self.stub_cache
            .try_get_with(squid.clone(), || (self.stub_factory)(resource_address))
            .map_err(|e| anyhow::anyhow!("Failed to create stub for {resource_address:?}: {e}"))
    }
}

/// Picks a squid for `get_next_stub_for_key`, given a [`RetryTokenImpl`] and the latest
/// [`ClerkAssignmentCellValue`] from the assignment watcher.
struct RetryAwarePicker {
    /// A watcher exposing the latest [`ClerkAssignmentCellValue`] to the picker.
    assignment_watcher: Watcher<ClerkAssignmentCellValue>,
}

impl RetryAwarePicker {
    fn new(assignment_watcher: Watcher<ClerkAssignmentCellValue>) -> RetryAwarePicker {
        RetryAwarePicker { assignment_watcher }
    }

    /// Implements the picking algorithm specified by [`crate::ClerkImpl::get_next_stub_for_key`],
    /// returning the chosen [`Squid`] and the [`RetryTokenImpl`] to thread into the next call, or
    /// `Ok(None)` when the clerk has no assignment. Returns an error if no eligible resource can
    /// be selected.
    ///
    /// `metrics` is a reference to [`ClerkMetrics`] for metric reporting.
    fn get_squid_for_key(
        &self,
        key: &SliceKey,
        retry_token_opt: Option<RetryTokenImpl>,
        metrics: &ClerkMetrics,
    ) -> anyhow::Result<Option<(Arc<Squid>, RetryTokenImpl)>> {
        // Read the latest assignment once so the assigned resources and fallback squid are
        // consistent with each other. Returns Ok(None) if the clerk has no assignment, in which
        // case we do not preserve the token the caller passed in.
        let cell_value: Ref<ClerkAssignmentCellValue> = self.assignment_watcher.get();
        let clerk_assignment: &ClerkAssignment = match cell_value.clerk_assignment_opt() {
            Some(clerk_assignment) => clerk_assignment,
            None => return Ok(None),
        };
        let assignment: &Assignment = clerk_assignment.assignment();
        let slice_info_map: &SliceMap<SliceInfo> = clerk_assignment.slice_info_map();
        let slice_assignment: SliceAssignment = assignment.look_up(key);

        let slice_assigned_resources: &[Arc<Squid>] = slice_assignment.resources();
        let slice_fallback_squid_opt: Option<&Arc<Squid>> =
            slice_info_map.look_up(key).value().fallback_squid_opt();

        // Creates a fresh token if the caller did not pass one in.
        let token: RetryTokenImpl = retry_token_opt.unwrap_or_else(RetryTokenImpl::create);

        let picked_resource_set: HashSet<Arc<Squid>> =
            token.picked_resources().iter().map(Arc::clone).collect();
        // Computes the set difference: assigned resources minus picked resources.
        let unpicked_resources: Vec<&Arc<Squid>> = slice_assignment
            .resources_set()
            .difference(&picked_resource_set)
            .collect();
        if let Some(&new_resource) = unpicked_resources.choose(&mut rand::rng()) {
            // Picks a random unpicked assigned resource and records it.
            let squid: Arc<Squid> = Arc::clone(new_resource);
            metrics.increment_get_next_stub_for_key_call_count(ResourceType::AssignedResource);
            Ok(Some((Arc::clone(&squid), token.with_picked_resource(squid))))
        } else if let Some(slice_fallback_squid) = slice_fallback_squid_opt
            && !picked_resource_set.contains(slice_fallback_squid)
        {
            let squid: Arc<Squid> = Arc::clone(slice_fallback_squid);
            metrics.increment_get_next_stub_for_key_call_count(ResourceType::FallbackResource);
            // `slice_fallback_squid` is borrowed from the assignment snapshot, so the returned
            // squid and the token's picked resources each need their own clone.
            Ok(Some((Arc::clone(&squid), token.with_picked_resource(squid))))
        } else {
            // Returns a random assigned resource after exhausting the assigned resources and the
            // fallback squid. As of writing this (Aug 18th, 2026), picking a random assigned
            // resource is the same behaviour as get_stub_for_key.
            metrics
                .increment_get_next_stub_for_key_call_count(ResourceType::RandomAssignedResource);
            let squid: Arc<Squid> = Arc::clone(
                slice_assigned_resources
                    .choose(&mut rand::rng())
                    .ok_or_else(|| {
                        anyhow::anyhow!(
                            "Slice assignment for {key:?} unexpectedly has no resources: \
                             {slice_assignment:?}"
                        )
                    })?,
            );
            Ok(Some((squid, token)))
        }
    }
}

/// Tracks the context for a chain of `get_next_stub_for_key` calls. It stores the resources it has
/// already picked, including the fallback squid.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RetryTokenImpl {
    /// The resources already picked, including the fallback squid.
    picked_resources: Vec<Arc<Squid>>,
}

impl RetryTokenImpl {
    /// Parses a retry token. Returns an error if [`Squid::from_proto`] cannot parse a picked resource.
    pub fn from_proto(proto: &RetryTokenP) -> anyhow::Result<RetryTokenImpl> {
        let picked_resources: Vec<Arc<Squid>> = proto
            .picked_resources
            .iter()
            .map(|squid_proto| Squid::from_proto(squid_proto).map(Arc::new))
            .collect::<Result<_, _>>()?;
        Ok(RetryTokenImpl { picked_resources })
    }

    /// Returns the proto representation of this retry token.
    pub fn to_proto(&self) -> RetryTokenP {
        RetryTokenP {
            picked_resources: self
                .picked_resources
                .iter()
                .map(|squid: &Arc<Squid>| squid.to_proto())
                .collect(),
        }
    }

    /// Creates a [`RetryTokenImpl`] without any picked squids.
    pub fn create() -> RetryTokenImpl {
        RetryTokenImpl {
            picked_resources: Vec::new(),
        }
    }

    /// The resources already picked, including the fallback squid.
    pub fn picked_resources(&self) -> &[Arc<Squid>] {
        &self.picked_resources
    }

    /// Returns this token with `resource` appended to the picked resources.
    fn with_picked_resource(self, resource: Arc<Squid>) -> RetryTokenImpl {
        let mut picked_resources: Vec<Arc<Squid>> = self.picked_resources;
        picked_resources.push(resource);
        RetryTokenImpl { picked_resources }
    }
}

/// Testing utilities for retry tokens.
///
/// The cross-language test harness lives in a separate crate. This public test-only factory lets
/// it reconstruct token state without widening the visibility of the token-update methods.
pub mod for_test {
    use super::{Arc, RetryTokenImpl, Squid};

    /// Creates a retry token with the supplied state for cross-language tests.
    pub fn create_retry_token(picked_resources: Vec<Arc<Squid>>) -> RetryTokenImpl {
        RetryTokenImpl { picked_resources }
    }
}
