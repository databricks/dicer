//! HTTP Headers Constants
//!
//! Constants to define common headers used in Databricks RPCs.

/// Optional header carrying the secondary slice key for Dicer's two-level sharding.
///
/// Value: base64-encoded trusted-fingerprint bytes of the secondary key (uniformly distributed
/// bytes the caller produced via fingerprint hashing).
pub const HEADER_DICER_SECONDARY_SLICE_KEY: &str =
    "x-databricks-internal-dicer-secondary-slice-key";
