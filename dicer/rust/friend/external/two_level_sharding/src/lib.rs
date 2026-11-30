//! Friend access to APIs for Dicer two-level sharding.
//!
//! Two-level sharding uses two coordinated [`SliceKey`]s: a primary key that selects a set of
//! pods and a secondary key that selects a subset among them, providing affinity for requests to
//! the same `(primaryKey, secondaryKey)` pair under the same assignment.
//!
//! Usage of these APIs is currently restricted, as this feature is still under development. Please
//! reach out to the maintainers with any questions.

mod two_level_sharding_clerk_accessor;
mod two_level_sharding_headers;

pub use two_level_sharding_clerk_accessor::get_stub_for_key_two_level;
pub use two_level_sharding_headers::{
    create_secondary_slice_key_header,
    get_secondary_slice_key_from_header,
};
