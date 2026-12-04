use std::collections::HashSet;

use tonic::Status;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutRuleP;
use dicer_rust_common::TargetName;

/// The rollout rule defining which target instances a Dicer client feature is enabled for, and at
/// what fraction.
///
/// No `to_proto` method is provided: the Dicer client reads feature rollout config from a
/// textproto at startup and never writes it back to proto format.
#[derive(Clone, Debug, PartialEq)]
pub struct DicerClientFeatureRolloutRule {
    /// Force-enable list of target names. Targets whose NAMES are in this list will have the
    /// feature unconditionally enabled, regardless of `target_instance_enable_fraction`.
    force_enable_target_names: HashSet<TargetName>,

    /// Force-disable list of target names. Targets whose NAMES are in this list will have the
    /// feature unconditionally disabled, regardless of `target_instance_enable_fraction`.
    force_disable_target_names: HashSet<TargetName>,

    /// The fraction to enable target instances. For target INSTANCES that are not in either of
    /// the force lists, a portion of `target_instance_enable_fraction` of them will have the
    /// feature enabled.
    target_instance_enable_fraction: f64,
}

impl DicerClientFeatureRolloutRule {
    /// Returns a `DicerClientFeatureRolloutRule` from `proto`.
    ///
    /// Returns [`Status::invalid_argument`] if any of the following holds:
    /// - `target_instance_enable_fraction` is not set in `proto`,
    /// - `target_instance_enable_fraction` is not in [0.0, 1.0],
    /// - `force_enable_target_names` and `force_disable_target_names` overlap, or
    /// - any target name in either force list is not a valid target name.
    pub fn from_proto(proto: &DicerClientFeatureRolloutRuleP) -> Result<Self, Status> {
        let target_instance_enable_fraction: f64 =
            proto.target_instance_enable_fraction.ok_or_else(|| {
                Status::invalid_argument(
                    "targetInstanceEnableFraction must be set in DicerClientFeatureRolloutRuleP",
                )
            })?;
        let force_enable_target_names: HashSet<TargetName> = proto
            .force_enable_target_names
            .iter()
            .map(|name: &String| TargetName::new(name.as_str()))
            .collect::<Result<_, Status>>()?;
        let force_disable_target_names: HashSet<TargetName> = proto
            .force_disable_target_names
            .iter()
            .map(|name: &String| TargetName::new(name.as_str()))
            .collect::<Result<_, Status>>()?;
        if !(0.0..=1.0).contains(&target_instance_enable_fraction) {
            return Err(Status::invalid_argument(format!(
                "targetInstanceEnableFraction must be in [0.0, 1.0], got: \
                 {target_instance_enable_fraction}"
            )));
        }
        let overlap: Vec<&TargetName> = force_enable_target_names
            .intersection(&force_disable_target_names)
            .collect();
        if !overlap.is_empty() {
            return Err(Status::invalid_argument(format!(
                "forceEnableTargetNames and forceDisableTargetNames must not overlap, overlap: \
                 {overlap:?}"
            )));
        }
        Ok(Self {
            force_enable_target_names,
            force_disable_target_names,
            target_instance_enable_fraction,
        })
    }

    /// Target names for which the feature is unconditionally enabled.
    pub fn force_enable_target_names(&self) -> &HashSet<TargetName> {
        &self.force_enable_target_names
    }

    /// Target names for which the feature is unconditionally disabled.
    pub fn force_disable_target_names(&self) -> &HashSet<TargetName> {
        &self.force_disable_target_names
    }

    /// Fraction of target instances (not in either force list) for which the feature is enabled.
    pub fn target_instance_enable_fraction(&self) -> f64 {
        self.target_instance_enable_fraction
    }
}
