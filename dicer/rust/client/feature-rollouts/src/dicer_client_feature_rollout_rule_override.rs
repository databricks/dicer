use std::collections::HashSet;

use tonic::Status;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::{
    DicerClientFeatureRolloutRuleOverrideP, DicerClientFeatureRolloutRuleP,
};

use crate::dicer_client_feature_rollout_rule::DicerClientFeatureRolloutRule;
use crate::dicer_client_feature_rollout_scope::DicerClientFeatureRolloutScope;

/// An override of a Dicer client feature rollout rule that applies to specific regions.
#[derive(Clone, Debug, PartialEq)]
pub struct DicerClientFeatureRolloutRuleOverride {
    /// The regions to which this override applies.
    override_scopes: Vec<DicerClientFeatureRolloutScope>,

    /// The rollout rule applied to the `override_scopes`, replacing the default rule for those
    /// regions.
    override_rule: DicerClientFeatureRolloutRule,
}

impl DicerClientFeatureRolloutRuleOverride {
    // No `to_proto` method is provided: the Dicer client reads feature rollout config from a
    // textproto at startup and never writes it back to proto format.

    /// Returns a `DicerClientFeatureRolloutRuleOverride` from `proto`.
    ///
    /// Returns [`Status::invalid_argument`] if any of the following holds:
    /// - `override_rule` is not set in `proto`,
    /// - any entry in `override_scopes` is not a valid `DicerClientFeatureRolloutScope`,
    /// - `override_scopes` is empty or contains duplicate region URIs, or
    /// - `override_rule` is not a valid `DicerClientFeatureRolloutRule`.
    pub fn from_proto(proto: &DicerClientFeatureRolloutRuleOverrideP) -> Result<Self, Status> {
        let override_rule_proto: &DicerClientFeatureRolloutRuleP =
            proto.override_rule.as_ref().ok_or_else(|| {
                Status::invalid_argument(
                    "overrideRule must be set in DicerClientFeatureRolloutRuleOverrideP",
                )
            })?;
        let override_rule = DicerClientFeatureRolloutRule::from_proto(override_rule_proto)?;
        let override_scopes: Vec<DicerClientFeatureRolloutScope> = proto
            .override_scopes
            .iter()
            .map(DicerClientFeatureRolloutScope::from_proto)
            .collect::<Result<Vec<_>, Status>>()?;
        if override_scopes.is_empty() {
            return Err(Status::invalid_argument("overrideScopes must be non-empty"));
        }
        if override_scopes.iter().collect::<HashSet<_>>().len() != override_scopes.len() {
            let region_uris: Vec<&str> = override_scopes
                .iter()
                .map(DicerClientFeatureRolloutScope::region_uri)
                .collect();
            return Err(Status::invalid_argument(format!(
                "overrideScopes must not contain duplicate region URIs, got: {region_uris:?}"
            )));
        }
        Ok(Self {
            override_scopes,
            override_rule,
        })
    }

    /// The regions to which this override applies.
    pub fn override_scopes(&self) -> &[DicerClientFeatureRolloutScope] {
        &self.override_scopes
    }

    /// The rollout rule applied to the `override_scopes`.
    pub fn override_rule(&self) -> &DicerClientFeatureRolloutRule {
        &self.override_rule
    }
}
