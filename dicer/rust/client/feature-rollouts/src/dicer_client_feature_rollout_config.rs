use std::collections::HashSet;

use tonic::Status;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutConfigP;

use crate::dicer_client_feature_rollout_rule::DicerClientFeatureRolloutRule;
use crate::dicer_client_feature_rollout_rule_override::DicerClientFeatureRolloutRuleOverride;
use crate::dicer_client_feature_rollout_scope::DicerClientFeatureRolloutScope;

/// The configuration controlling the rollout of a Dicer client feature across all regions and
/// all target names.
#[derive(Clone, Debug, PartialEq)]
pub struct DicerClientFeatureRolloutConfig {
    /// The default rollout rule for regions not covered by any entry in `override_rules`. When
    /// absent, the feature is disabled for all uncovered regions.
    default_rule_opt: Option<DicerClientFeatureRolloutRule>,

    /// Region-specific rule overrides. Each region URI may appear at most once across all
    /// `override_scopes` in all entries.
    override_rules: Vec<DicerClientFeatureRolloutRuleOverride>,
}

impl DicerClientFeatureRolloutConfig {
    /// Returns a `DicerClientFeatureRolloutConfig` from `proto`.
    ///
    /// Returns [`Status::invalid_argument`] if any nested proto field fails validation, or if any
    /// region URI appears more than once across all `override_scopes` in all `override_rules`
    /// entries.
    pub fn from_proto(proto: &DicerClientFeatureRolloutConfigP) -> Result<Self, Status> {
        let default_rule_opt: Option<DicerClientFeatureRolloutRule> = proto
            .default_rule
            .as_ref()
            .map(DicerClientFeatureRolloutRule::from_proto)
            .transpose()?;
        let override_rules: Vec<DicerClientFeatureRolloutRuleOverride> = proto
            .override_rules
            .iter()
            .map(DicerClientFeatureRolloutRuleOverride::from_proto)
            .collect::<Result<Vec<_>, Status>>()?;
        // Validates that no region URI appears in more than one override entry's scopes. Duplicates
        // within a single entry are caught by DicerClientFeatureRolloutRuleOverride::from_proto.
        let all_scopes: Vec<&DicerClientFeatureRolloutScope> = override_rules
            .iter()
            .flat_map(DicerClientFeatureRolloutRuleOverride::override_scopes)
            .collect();
        if all_scopes.iter().collect::<HashSet<_>>().len() != all_scopes.len() {
            return Err(Status::invalid_argument(
                "Each region URI may appear at most once across all overrideScopes in all \
                 overrideRules",
            ));
        }
        Ok(Self {
            default_rule_opt,
            override_rules,
        })
    }

    /// The default rollout rule, if any.
    pub fn default_rule_opt(&self) -> Option<&DicerClientFeatureRolloutRule> {
        self.default_rule_opt.as_ref()
    }

    /// The region-specific rule overrides.
    pub fn override_rules(&self) -> &[DicerClientFeatureRolloutRuleOverride] {
        &self.override_rules
    }
}
