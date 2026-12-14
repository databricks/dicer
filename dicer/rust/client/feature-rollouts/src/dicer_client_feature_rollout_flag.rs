use dicer_rust_external_types::Target;

/// Name of the flag gating Clerk SliceLookup sharing.
pub const CLERK_CACHING_FLAG_NAME: &str = "clerk-caching";

/// Name of the flag gating client-side rate limiting of Clerk watch requests.
pub const CLERK_WATCH_RATE_LIMITING_FLAG_NAME: &str = "clerk-watch-rate-limiting";

/// Name of the flag gating whether the Slicelet reports per-Slice load distributions.
pub const SLICELET_LOAD_DISTRIBUTION_REPORT_FLAG_NAME: &str = "slicelet-load-distribution-report";

/// Determines whether a named Dicer client feature is enabled for a given target. The only
/// production implementation is [`crate::DicerClientFeatureRolloutFlagImpl`]. See
/// `dicer/client/feature-rollouts/proto/dicer_client_feature_rollout_config.proto` for a detailed
/// usage.
///
/// The production instance is created by [`crate::DicerClientFeatureRolloutFlagImpl::create`].
///
/// In production code, `is_enabled` should be queried once at Slicelet or Clerk creation time at
/// the top-level, and the flag value should be passed into the rest of the code via
/// InternalClientConfig or directly passed to the components consuming this config.
pub trait DicerClientFeatureRolloutFlag: Send + Sync {
    /// Returns whether the feature identified by `flag_name` is enabled for `target` in the current
    /// region. Returns false when the feature has no configured rollout for the current region,
    /// when `flag_name` matches no known feature, when the deployment environment or region
    /// cannot be resolved at process startup, or when the configuration files cannot be loaded at
    /// process startup. In these unexpected cases, an CachingDegradedError alert will be fired.
    fn is_enabled(&self, flag_name: &str, target: &Target) -> bool;
}
