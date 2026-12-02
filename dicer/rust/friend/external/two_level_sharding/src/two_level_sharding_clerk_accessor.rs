//! Friend accessor for two-level sharding Clerk routing.
//!
//! Two-level sharding uses two coordinated [`SliceKey`]s: a primary key that selects a set of
//! pods and a secondary key that selects a subset among them, providing affinity for requests
//! to the same `(primary_key, secondary_key)` pair under the same assignment.
//!
//! Usage of this API is currently restricted. Please reach out to the maintainers with any questions.

use dicer_rust_external_clerk::{get_stub_for_key_two_level_internal, Clerk};
use dicer_rust_external_types::SliceKey;

/// For the given (`primary_key`, `secondary_key`) pair, returns the stub for the resource
/// affinitized to that key pair under the latest assignment.
///
/// No resources will be known until the `clerk` has connected to the Slicelet and has received an
/// initial assignment. You can determine when the `clerk` has received an initial assignment by
/// checking the value of the [`Clerk.ready`] future.
pub fn get_stub_for_key_two_level<S>(
    clerk: &Clerk<S>,
    primary_key: &SliceKey,
    secondary_key: &SliceKey,
) -> anyhow::Result<Option<S>>
where
    S: Clone + Send + Sync + 'static,
{
    get_stub_for_key_two_level_internal(clerk, primary_key, secondary_key)
}
