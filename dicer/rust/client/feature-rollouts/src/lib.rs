//! Domain types for Dicer client feature rollout configuration.
//!
//! Mirrors the Scala types under `dicer/client/feature-rollouts/src/`. See the proto definition
//! at `dicer/client/feature-rollouts/proto/dicer_client_feature_rollout_config.proto` for the
//! authoritative schema.

mod config_proto_parser;
mod dicer_client_feature_rollout_config;
mod dicer_client_feature_rollout_flag;
mod dicer_client_feature_rollout_flag_impl;
mod dicer_client_feature_rollout_rule;
mod dicer_client_feature_rollout_rule_override;
mod dicer_client_feature_rollout_scope;

pub use dicer_client_feature_rollout_config::DicerClientFeatureRolloutConfig;
pub use dicer_client_feature_rollout_flag::{
    DicerClientFeatureRolloutFlag,
    CLERK_CACHING_FLAG_NAME,
    CLERK_WATCH_RATE_LIMITING_FLAG_NAME,
    SLICELET_LOAD_DISTRIBUTION_REPORT_FLAG_NAME,
};
pub use dicer_client_feature_rollout_flag_impl::{
    AllDisabledFlag,
    DicerClientFeatureRolloutFlagImpl,
};
pub use dicer_client_feature_rollout_rule::DicerClientFeatureRolloutRule;
pub use dicer_client_feature_rollout_rule_override::DicerClientFeatureRolloutRuleOverride;
pub use dicer_client_feature_rollout_scope::DicerClientFeatureRolloutScope;
