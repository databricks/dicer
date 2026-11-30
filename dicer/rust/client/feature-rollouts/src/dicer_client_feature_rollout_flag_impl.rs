//! Mirrors Scala's `DicerClientFeatureRolloutFlagImpl` in
//! `dicer/client/feature-rollouts/src/DicerClientFeatureRolloutFlagImpl.scala`, with one deliberate
//! difference in how the config files are read.
//!
//! Scala packs the configs into its jar as classpath resources, so `loadConfigsByFlagName` lists
//! the file names in the jar (`listFileNames`) and then reads each file from the classpath
//! (`readFileContents`). Rust has no classpath, so the configs are embedded at compile time as
//! `EMBEDDED_CONFIGS_TAR` and decoded once by `decode_configs_tar` into `EMBEDDED_PATH_TO_CONTENT`.
//! That map already holds every file's content, so `load_configs_by_flag_name` parses each file
//! straight from its entry in the map it is given, `parse_config_file` takes the content rather
//! than reading it, and there is no `list_file_names` or `read_file_contents`. Test fixtures are
//! not embedded; tests pass their own tar to `create_for_path_and_region_for_test`.

use std::collections::HashMap;
use std::io::Read;
use std::sync::LazyLock;

use prometheus_client::encoding::EncodeLabelSet;
use tar::{Archive, Entry, EntryType};
use tonic::Status;
use caching_rust_util::caching_error_code::{
    DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE,
    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
    DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
};
use caching_rust_util::deterministic_sampling::is_sampled;
use caching_rust_util::prefix_degraded_alert;
use caching_rust_util::prefix_logger::PrefixLogger;
use common_conf_rust_whereami::{
    EnvironmentKind,
    KubernetesLocation,
    WhereAmI,
    WhereAmIError,
    WhereAmIExt,
};
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutConfigP;
use dicer_rust_common::{TargetMetricLabels, TargetName};
use dicer_rust_external_types::Target;
use raf_metrics::gauge;

use crate::config_proto_parser::parse_config_proto;
use crate::dicer_client_feature_rollout_config::DicerClientFeatureRolloutConfig;
use crate::dicer_client_feature_rollout_flag::DicerClientFeatureRolloutFlag;
use crate::dicer_client_feature_rollout_rule::DicerClientFeatureRolloutRule;
use crate::dicer_client_feature_rollout_rule_override::DicerClientFeatureRolloutRuleOverride;
use crate::dicer_client_feature_rollout_scope::DicerClientFeatureRolloutScope;

/// The production implementation of [`DicerClientFeatureRolloutFlag`] that resolves the rollout
/// flags from the .textproto files. Instances should be created by
/// [`DicerClientFeatureRolloutFlagImpl::create`].
pub struct DicerClientFeatureRolloutFlagImpl {
    /// Per-feature applicable [`DicerClientFeatureRolloutRule`] for the captured region. Features
    /// with no applicable rule (i.e. no default and no matching override), or not present in the
    /// deployment environment's configuration directory, will be absent from the map and trigger
    /// the missing-flag alert when being queried.
    rule_by_flag_name: HashMap<String, DicerClientFeatureRolloutRule>,
}

impl DicerClientFeatureRolloutFlag for DicerClientFeatureRolloutFlagImpl {
    fn is_enabled(&self, flag_name: &str, target: &Target) -> bool {
        let enabled: bool = match self.rule_by_flag_name.get(flag_name) {
            Some(rule) => self.apply_rule_for_target(rule, target, flag_name),
            None => {
                let logger = PrefixLogger::new(
                    LOGGER_TYPE_NAME,
                    format!("{ALERT_PREFIX},flagName={flag_name},targetName={}", target.name()),
                );
                prefix_degraded_alert!(
                    logger,
                    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_NOT_FOUND,
                    log_every_n_sec = 60,
                    "Flag has no applicable rule in this deployment, treating it as disabled",
                );
                false
            }
        };
        record_is_enabled(flag_name, target, enabled);
        enabled
    }
}

impl DicerClientFeatureRolloutFlagImpl {
    /// Evaluates the rollout rule to determine whether the feature is enabled for `target`.
    fn apply_rule_for_target(
        &self,
        rule: &DicerClientFeatureRolloutRule,
        target: &Target,
        flag_name: &str,
    ) -> bool {
        let target_name: TargetName = TargetName::for_target(target);
        if rule.force_enable_target_names().contains(&target_name) {
            true
        } else if rule.force_disable_target_names().contains(&target_name) {
            false
        } else {
            is_sampled(
                // The enable fraction should be applied to the fully-qualified target instance.
                &target.to_string(),
                flag_name,
                rule.target_instance_enable_fraction(),
            )
            .expect("DicerClientFeatureRolloutRule validates the fraction is in [0.0, 1.0]")
        }
    }
}

/// Universe-relative root containing per-environment subdirectories (dev/, staging/, prod/) of
/// .textproto rollout files.
const CONFIG_BASE_DIR: &str = "dicer/client/feature-rollouts";

/// The suffix for the configuration files, which must be .textproto files.
const CONFIG_FILE_SUFFIX: &str = ".textproto";

/// Tar archive of the production config files under `CONFIG_BASE_DIR`.
const EMBEDDED_CONFIGS_TAR: &[u8] = include_bytes!(env!("FEATURE_ROLLOUT_CONFIGS_TAR"));

/// The Universe-relative path and content of every file in `EMBEDDED_CONFIGS_TAR`.
static EMBEDDED_PATH_TO_CONTENT: LazyLock<HashMap<String, String>> =
    LazyLock::new(|| decode_configs_tar(EMBEDDED_CONFIGS_TAR));

/// Prefix label on `caching_errors` metric so alert dashboards distinguish this component from
/// other callers.
const ALERT_PREFIX: &str = "dicer-client-feature-rollout";

/// Type name of the [`PrefixLogger`]s used to fire this component's alerts.
const LOGGER_TYPE_NAME: &str = "DicerClientFeatureRolloutFlagImpl";

/// Prometheus labels for `DICER_CLIENT_FEATURE_ROLLOUT_FLAG_ENABLED`.
///
/// The label names are camel case to keep parity with the Scala counterpart.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct IsEnabledMetricLabels {
    targetCluster: String,
    targetName: String,
    targetInstanceId: String,
    flagName: String,
}

// Gauge reporting the last resolved enabled state of each (target, flagName) pair queried via
// `is_enabled`. Set to 1 when enabled and 0 when disabled (including the flag-not-found path).
gauge!(
    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_ENABLED,
    "The last resolved enabled state of a Dicer client feature rollout flag for a given target. \
     1.0 means enabled, 0.0 means disabled. Updated on every isEnabled query",
    IsEnabledMetricLabels
);

/// Records the resolved enabled state for `flag_name` and `target` on
/// `DICER_CLIENT_FEATURE_ROLLOUT_FLAG_ENABLED`. Set to 1 when `enabled` is true and 0 otherwise.
fn record_is_enabled(flag_name: &str, target: &Target, enabled: bool) {
    let target_labels = TargetMetricLabels::from_target(target);
    let labels = IsEnabledMetricLabels {
        targetCluster: target_labels.targetCluster,
        targetName: target_labels.targetName,
        targetInstanceId: target_labels.targetInstanceId,
        flagName: flag_name.to_string(),
    };
    DICER_CLIENT_FEATURE_ROLLOUT_FLAG_ENABLED
        .get_or_create_owned(&labels)
        .set(i64::from(enabled));
}

/// Fallback [`DicerClientFeatureRolloutFlag`] whose `is_enabled` always returns false. Returned by
/// [`DicerClientFeatureRolloutFlagImpl::create`] when the deployment environment or region URI is
/// unavailable at process startup, so feature-rollout consumers degrade to the disabled (safe)
/// path until the next deploy with a correctly resolved WhereAmI. Consumers may also fall back
/// to it when [`DicerClientFeatureRolloutFlagImpl::create`] returns an error.
pub struct AllDisabledFlag;

impl DicerClientFeatureRolloutFlag for AllDisabledFlag {
    fn is_enabled(&self, _flag_name: &str, _target: &Target) -> bool {
        false
    }
}

impl DicerClientFeatureRolloutFlagImpl {
    /// Creates a production [`DicerClientFeatureRolloutFlag`] by loading every `.textproto` file
    /// from the per-environment subdirectory under `CONFIG_BASE_DIR` selected by the current
    /// environment where the code is running, and resolving each feature's rule for the current
    /// region from the WhereAmI environment variables. If the environment or region URI is
    /// unavailable, fires the corresponding alert(s) and returns a
    /// [`DicerClientFeatureRolloutFlag`] that always returns false.
    ///
    /// Returns [`Status::invalid_argument`] if the config directory for the current environment
    /// does not exist or is not a directory, or if any `.textproto` file in it is malformed.
    pub fn create() -> Result<Box<dyn DicerClientFeatureRolloutFlag>, Status> {
        let env_result: Result<Option<String>, WhereAmIError> = get_environment();
        let region_uri_result: Result<Option<String>, WhereAmIError> = get_region_uri();
        match (&env_result, &region_uri_result) {
            (Ok(Some(env_subdir)), Ok(Some(region_uri))) => {
                let flag: DicerClientFeatureRolloutFlagImpl = Self::create_for_path_and_region(
                    &EMBEDDED_PATH_TO_CONTENT,
                    &format!("{CONFIG_BASE_DIR}/{env_subdir}"),
                    region_uri,
                )?;
                Ok(Box::new(flag))
            }
            _ => {
                let logger = PrefixLogger::new(LOGGER_TYPE_NAME, ALERT_PREFIX);
                if let Some(reason) = unavailable_reason(&env_result) {
                    prefix_degraded_alert!(
                        logger,
                        DICER_CLIENT_FEATURE_ROLLOUT_ENV_UNAVAILABLE,
                        "Environment unavailable ({reason}), disabling all feature rollout flags",
                    );
                }
                if let Some(reason) = unavailable_reason(&region_uri_result) {
                    prefix_degraded_alert!(
                        logger,
                        DICER_CLIENT_FEATURE_ROLLOUT_REGION_URI_UNAVAILABLE,
                        "Region URI unavailable ({reason}), disabling all feature rollout flags",
                    );
                }
                Ok(Box::new(AllDisabledFlag))
            }
        }
    }

    /// Test-only: creates a [`DicerClientFeatureRolloutFlagImpl`] from the `.textproto` files in
    /// `config_dir_path` within `configs_tar`, resolving each feature's rule for `region_uri`.
    ///
    /// Returns [`Status::invalid_argument`] if `config_dir_path` does not exist in `configs_tar`,
    /// or if any `.textproto` file in `config_dir_path` is malformed or invalid.
    ///
    /// PRECONDITION: `configs_tar` is a valid tar archive of UTF-8 files whose paths are relative
    /// to the repository root.
    pub fn create_for_path_and_region_for_test(
        configs_tar: &[u8],
        config_dir_path: &str,
        region_uri: &str,
    ) -> Result<DicerClientFeatureRolloutFlagImpl, Status> {
        Self::create_for_path_and_region(
            &decode_configs_tar(configs_tar),
            config_dir_path,
            region_uri,
        )
    }

    /// Creates a [`DicerClientFeatureRolloutFlagImpl`] by loading every `.textproto` file in
    /// `config_dir_path`, looked up in `path_to_content`, and resolving each feature's applicable
    /// rule for `region_uri`. Misconfiguration fails fast at process startup rather than being
    /// papered over with degraded-mode flags, so deployments with a bad config directory don't
    /// silently roll out behavior changes.
    ///
    /// Returns [`Status::invalid_argument`] if `config_dir_path` does not exist in
    /// `path_to_content`, or if any `.textproto` file in `config_dir_path` is malformed.
    fn create_for_path_and_region(
        path_to_content: &HashMap<String, String>,
        config_dir_path: &str,
        region_uri: &str,
    ) -> Result<DicerClientFeatureRolloutFlagImpl, Status> {
        let configs_by_flag_name: HashMap<String, DicerClientFeatureRolloutConfig> =
            load_configs_by_flag_name(path_to_content, config_dir_path)?;
        let rule_by_flag_name: HashMap<String, DicerClientFeatureRolloutRule> =
            resolve_rules_by_region(configs_by_flag_name, region_uri);
        Ok(DicerClientFeatureRolloutFlagImpl { rule_by_flag_name })
    }
}

/// Converts a map of feature flag names to [`DicerClientFeatureRolloutConfig`] to a map of flag
/// names to [`DicerClientFeatureRolloutRule`]. For each configured feature, it resolves the rollout
/// rule applicable to `region_uri` (the matching override rule, falling back to the default rule).
/// Features with neither an override rule nor a default rule are omitted.
fn resolve_rules_by_region(
    configs_by_flag_name: HashMap<String, DicerClientFeatureRolloutConfig>,
    region_uri: &str,
) -> HashMap<String, DicerClientFeatureRolloutRule> {
    let mut result: HashMap<String, DicerClientFeatureRolloutRule> = HashMap::new();
    for (flag_name, config) in configs_by_flag_name {
        // Try to find an override rule for the flag name and the region.
        let override_rule_opt: Option<&DicerClientFeatureRolloutRule> = config
            .override_rules()
            .iter()
            .find(|rule_override: &&DicerClientFeatureRolloutRuleOverride| {
                // The RuleOverride should contain one scope that matches the desired region.
                rule_override
                    .override_scopes()
                    .iter()
                    .any(|scope: &DicerClientFeatureRolloutScope| scope.region_uri() == region_uri)
            })
            .map(DicerClientFeatureRolloutRuleOverride::override_rule);
        // Append the override rule or the default rule to the resulting map.
        if let Some(rule) = override_rule_opt.or(config.default_rule_opt()) {
            result.insert(flag_name, rule.clone());
        }
    }
    result
}

/// Returns the Universe-relative path and content of every regular file in `configs_tar`.
///
/// PRECONDITION: `configs_tar` is a valid tar archive of UTF-8 files whose paths are relative to
/// the repository root.
fn decode_configs_tar(configs_tar: &[u8]) -> HashMap<String, String> {
    const PRECONDITION_VIOLATED: &str =
        "configs_tar is built by Bazel pkg_tar, so it is a valid tar archive of UTF-8 files";
    let mut archive: Archive<&[u8]> = Archive::new(configs_tar);
    let mut path_to_content: HashMap<String, String> = HashMap::new();
    for entry in archive.entries().expect(PRECONDITION_VIOLATED) {
        let mut entry: Entry<'_, &[u8]> = entry.expect(PRECONDITION_VIOLATED);
        // Skip the archive's directory entries.
        if entry.header().entry_type() != EntryType::Regular {
            continue;
        }
        let path: String = entry
            .path()
            .expect(PRECONDITION_VIOLATED)
            .to_string_lossy()
            .into_owned();
        let mut file_content: String = String::new();
        entry
            .read_to_string(&mut file_content)
            .expect(PRECONDITION_VIOLATED);
        path_to_content.insert(path, file_content);
    }
    path_to_content
}

/// Loads every `.textproto` file in `config_dir_path` into a map keyed by feature flag names that
/// are the same as the file names.
///
/// Returns [`Status::invalid_argument`] if `config_dir_path` does not exist in `path_to_content`,
/// or if any `.textproto` file in `config_dir_path` is malformed.
fn load_configs_by_flag_name(
    path_to_content: &HashMap<String, String>,
    config_dir_path: &str,
) -> Result<HashMap<String, DicerClientFeatureRolloutConfig>, Status> {
    // The trailing slash keeps `config_dir_path` from matching a sibling with a longer name.
    let config_dir_prefix: String = format!("{config_dir_path}/");
    if !path_to_content
        .keys()
        .any(|path: &String| path.starts_with(&config_dir_prefix))
    {
        return Err(Status::invalid_argument(format!(
            "Feature rollout config directory does not exist: {config_dir_path}"
        )));
    }
    let mut configs_by_flag_name: HashMap<String, DicerClientFeatureRolloutConfig> = HashMap::new();
    for (path, file_content) in path_to_content.iter() {
        // Every file is named by its full path, so keep only the config files directly inside
        // `config_dir_path`.
        let Some(file_name): Option<&str> = path.strip_prefix(&config_dir_prefix) else {
            continue;
        };
        let Some(flag_name): Option<&str> = file_name.strip_suffix(CONFIG_FILE_SUFFIX) else {
            continue;
        };
        if file_name.contains('/') {
            continue;
        }
        configs_by_flag_name.insert(flag_name.to_string(), parse_config_file(path, file_content)?);
    }
    Ok(configs_by_flag_name)
}

/// Parses `file_content`, the textproto file at `path`, into a
/// [`DicerClientFeatureRolloutConfig`] instance.
///
/// Returns [`Status::invalid_argument`] if the file is not a valid textproto.
fn parse_config_file(
    path: &str,
    file_content: &str,
) -> Result<DicerClientFeatureRolloutConfig, Status> {
    let proto: DicerClientFeatureRolloutConfigP =
        parse_config_proto(file_content).map_err(|err: anyhow::Error| {
            Status::invalid_argument(format!("Bad textproto format in {path}: {err}"))
        })?;
    DicerClientFeatureRolloutConfig::from_proto(&proto).map_err(|status: Status| {
        Status::new(
            status.code(),
            format!("Invalid feature rollout config in {path}: {}", status.message()),
        )
    })
}
/// Gets the deployment environment of the Kubernetes cluster where the current process is running.
/// The returned string is the canonical resource-ID component name: one of `"dev"`, `"staging"`,
/// or `"prod"`. Returns `None` when the environment is unspecified.
///
/// Returns a [`WhereAmIError`] if WhereAmI cannot be loaded or has no valid environment.
fn get_environment() -> Result<Option<String>, WhereAmIError> {
    match WhereAmI::get_deployment_environment()? {
        EnvironmentKind::Unspecified => Ok(None),
        kind => Ok(Some(kind.as_str_name().to_lowercase())),
    }
}

/// Gets the region URI of the Kubernetes cluster where the current process is running. Returns
/// `None` when WhereAmI has no region URI.
///
/// Returns a [`WhereAmIError`] if WhereAmI cannot be loaded.
fn get_region_uri() -> Result<Option<String>, WhereAmIError> {
    let whereami: &WhereAmI = WhereAmI::get_ref()?;
    let region_uri_opt: Option<&str> = whereami
        .kubernetes_location
        .as_ref()
        .and_then(|location: &KubernetesLocation| location.region_uri.as_deref())
        .filter(|region_uri: &&str| !region_uri.is_empty());
    Ok(region_uri_opt.map(str::to_string))
}

/// Returns why the WhereAmI value in `result` is unavailable, or `None` if it is available.
/// `result` has three outcomes:
/// - `Ok(Some(value))`: the value is available.
/// - `Ok(None)`: WhereAmI was loaded, but the value is unspecified or missing.
/// - `Err(err)`: WhereAmI could not be loaded, e.g. `LOCATION` is unset or malformed.
fn unavailable_reason(result: &Result<Option<String>, WhereAmIError>) -> Option<String> {
    match result {
        Ok(Some(_)) => None,
        Ok(None) => Some("not specified in WhereAmI".to_string()),
        Err(err) => Some(err.to_string()),
    }
}
