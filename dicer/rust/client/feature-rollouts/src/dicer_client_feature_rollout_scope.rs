use std::sync::LazyLock;

use regex::Regex;
use tonic::Status;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutScopeP;

/// The region scope at which a Dicer client feature rollout rule may be overridden.
///
/// No `to_proto` method is provided: the Dicer client reads feature rollout config from a
/// textproto at startup and never writes it back to proto format.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct DicerClientFeatureRolloutScope {
    region_uri: String,
}

impl DicerClientFeatureRolloutScope {
    /// Returns a `DicerClientFeatureRolloutScope` from `proto`.
    ///
    /// Returns [`Status::invalid_argument`] if `region_uri` is not set in `proto`, or if
    /// `region_uri` does not match the expected format for a region as defined in <internal link>.
    pub fn from_proto(proto: &DicerClientFeatureRolloutScopeP) -> Result<Self, Status> {
        let region_uri: &str = proto.region_uri.as_deref().ok_or_else(|| {
            Status::invalid_argument("regionUri must be set in DicerClientFeatureRolloutScopeP")
        })?;
        if !REGION_URI_PATTERN.is_match(region_uri) {
            return Err(Status::invalid_argument(format!(
                "regionUri must match format \
                 'region:{{environment}}/{{cloud_provider}}\
                 /{{regulatory_domain}}/{{cloud_provider_region}}', \
                 got: {region_uri}. See the 'region' concept in <internal link> for more details."
            )));
        }
        Ok(Self {
            region_uri: region_uri.to_owned(),
        })
    }

    /// The URI of the region this scope refers to.
    pub fn region_uri(&self) -> &str {
        &self.region_uri
    }
}

// Matches "region:{environment}/{cloud_provider}/{regulatory_domain}/{cloud_provider_region}".
// Each segment is non-empty and contains no slashes. See <internal link> for the authoritative
// format. The Scala companion uses `Matcher.matches()` which anchors implicitly; this version
// uses `^...$` for the same behavior under `Regex::is_match`.
static REGION_URI_PATTERN: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^region:[a-z0-9-]+/[a-z0-9-]+/[a-z0-9-]+/[a-z0-9-]+$")
        .expect("REGION_URI_PATTERN must be a valid regex")
});
