use std::time::Duration;

use tonic::Status;
use caching_rust_util::kubernetes_cluster_uri::KubernetesClusterUri;
use caching_rust_util::region_uri::RegionUri;
use common_conf_rust_whereami::{KubernetesLocation, WhereAmI, WhereAmIExt};
use dicer_rust_common::{ClientType, MIN_WATCH_RPC_TIMEOUT};
use dicer_rust_external_types::target::AppTarget;
use dicer_rust_external_types::Target;
use uuid::Uuid;

/// Default watch RPC timeout (matches Scala WATCH_RPC_TIMEOUT).
pub const DEFAULT_WATCH_RPC_TIMEOUT: Duration = Duration::from_secs(5);

/// Default minimum retry delay for exponential backoff.
pub const DEFAULT_MIN_RETRY_DELAY: Duration = Duration::from_secs(1);

/// Default maximum retry delay for exponential backoff.
pub const DEFAULT_MAX_RETRY_DELAY: Duration = Duration::from_secs(10);

/// Buffer to add to RPC layer deadlines relative to the explicit deadline in the client request.
/// This should have the same value as the DEADLINE_BUFFER in SliceLookupConfig.scala.
pub const DEADLINE_BUFFER: Duration = Duration::from_secs(10);

/// REQUIRES: `watch_rpc_timeout` is at least 500 milliseconds (validated in
/// `SliceLookupConfigBuilder::with_watch_rpc_timeout`).
///
/// Configuration for [`SliceLookup`] used by Clerk or Slicelet clients.
///
/// Note: Together with a [`crate::WatchStubManagerConfig`], the config is used as a key for
/// indexing into a map. Therefore, it should contain only the information that is needed to
/// uniquely identify the [`SliceLookup`] instance. The fields describing the watch connection
/// itself live on [`crate::WatchStubManagerConfig`], so that lookups differing only in a
/// connection field are distinguished by that config rather than by this one.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct SliceLookupConfig {
    /// Indicates whether we're running as part of a Slicelet or a Clerk. Intentionally make it
    /// private to prevent direct construction. (Adding an unsized field will trigger clippy lint
    /// warning, and adding non-exhaustive will not prevent direct construction within the crate)
    client_type: ClientType,

    /// The Dicer target to watch.
    pub target: Target,

    /// Unique identifier for this client, if available; typically the Kubernetes pod UID.
    /// `None` when the deployment has not yet been configured with a POD_UID environment variable.
    ///
    /// TODO(<internal bug>): Make required once all deployments set POD_UID.
    pub client_id_opt: Option<Uuid>,

    /// See [`ClientRequestP::alternative_target`] in common.proto.
    pub alternative_target_opt: Option<AppTarget>,

    /// The deadline sent in the client request for each RPC.
    pub watch_rpc_timeout: Duration,

    /// Minimum time to retry a failed RPC call for exponential backoff
    pub min_retry_delay: Duration,

    /// Maximum time to retry a failed RPC call for exponential backoff
    pub max_retry_delay: Duration,

    /// Whether rate limiting is enabled for watch RPC calls.
    pub enable_rate_limiting: bool,

    /// The Kubernetes cluster URI of the pod running this client, or `None` when WhereAmI is
    /// unavailable.
    ///
    /// Intentionally private, and captured in [`SliceLookupConfigBuilder::build`], so that callers
    /// cannot substitute a cluster the client is not actually running in.
    client_cluster_uri_opt: Option<KubernetesClusterUri>,

    /// The region URI of the pod running this client, or `None` when WhereAmI is unavailable.
    /// Private for the same reason as [`client_cluster_uri_opt`].
    client_region_uri_opt: Option<RegionUri>,
}

impl SliceLookupConfig {
    /// Returns the client type.
    pub fn client_type(&self) -> ClientType {
        self.client_type
    }

    /// Returns the Kubernetes cluster URI of the pod running this client, or `None` when WhereAmI
    /// is unavailable.
    pub fn client_cluster_uri_opt(&self) -> Option<&KubernetesClusterUri> {
        self.client_cluster_uri_opt.as_ref()
    }

    /// Returns the region URI of the pod running this client, or `None` when WhereAmI is
    /// unavailable or names a region absent from the binary's embedded model.
    pub fn client_region_uri_opt(&self) -> Option<&RegionUri> {
        self.client_region_uri_opt.as_ref()
    }
}

/// Builder for [`SliceLookupConfig`].
pub struct SliceLookupConfigBuilder {
    /// See [`SliceLookupConfig::client_type()`]. Set at construction.
    client_type: ClientType,
    /// See [`SliceLookupConfig::target`]. Set at construction.
    target: Target,
    /// See [`SliceLookupConfig::client_id_opt`]. Defaults to `None`.
    client_id_opt: Option<Uuid>,
    /// See [`SliceLookupConfig::alternative_target_opt`]. Defaults to `None`.
    alternative_target_opt: Option<AppTarget>,
    /// See [`SliceLookupConfig::watch_rpc_timeout`]. Defaults to [`DEFAULT_WATCH_RPC_TIMEOUT`].
    watch_rpc_timeout: Duration,
    /// See [`SliceLookupConfig::min_retry_delay`]. Defaults to [`DEFAULT_MIN_RETRY_DELAY`].
    min_retry_delay: Duration,
    /// See [`SliceLookupConfig::max_retry_delay`]. Defaults to [`DEFAULT_MAX_RETRY_DELAY`].
    max_retry_delay: Duration,
    /// See [`SliceLookupConfig::enable_rate_limiting`]. Defaults to `false`.
    enable_rate_limiting: bool,
}

impl SliceLookupConfigBuilder {
    /// Creates a builder for `client_type` and `target`, with every other field at its default.
    pub fn new(client_type: ClientType, target: Target) -> Self {
        Self {
            client_type,
            target,
            client_id_opt: None,
            alternative_target_opt: None,
            watch_rpc_timeout: DEFAULT_WATCH_RPC_TIMEOUT,
            min_retry_delay: DEFAULT_MIN_RETRY_DELAY,
            max_retry_delay: DEFAULT_MAX_RETRY_DELAY,
            enable_rate_limiting: false,
        }
    }

    /// Builds the config, capturing the current pod's Kubernetes cluster and region URIs from
    /// [`WhereAmI`] and validating them. Each resolves to `None` when WhereAmI is unavailable.
    pub fn build(self) -> SliceLookupConfig {
        let kubernetes_location: Option<&KubernetesLocation> = WhereAmI::get_ref()
            .ok()
            .and_then(|whereami| whereami.kubernetes_location.as_ref());
        let client_cluster_uri_opt: Option<KubernetesClusterUri> = kubernetes_location
            .and_then(|location| location.kubernetes_cluster_uri.clone())
            .and_then(|uri| KubernetesClusterUri::from_uri(uri).ok());
        let client_region_uri_opt: Option<RegionUri> = kubernetes_location
            .and_then(|location| location.region_uri.clone())
            .and_then(|uri| RegionUri::from_uri(uri).ok());
        SliceLookupConfig {
            client_type: self.client_type,
            target: self.target,
            client_id_opt: self.client_id_opt,
            alternative_target_opt: self.alternative_target_opt,
            watch_rpc_timeout: self.watch_rpc_timeout,
            min_retry_delay: self.min_retry_delay,
            max_retry_delay: self.max_retry_delay,
            enable_rate_limiting: self.enable_rate_limiting,
            client_cluster_uri_opt,
            client_region_uri_opt,
        }
    }

    /// Sets the client UUID, if available.
    pub fn with_client_id(mut self, client_id_opt: Option<Uuid>) -> Self {
        self.client_id_opt = client_id_opt;
        self
    }

    /// Sets the alternative target, if available.
    pub fn with_alternative_target(mut self, alternative_target_opt: Option<AppTarget>) -> Self {
        self.alternative_target_opt = alternative_target_opt;
        self
    }

    /// Sets the watch RPC timeout, must be at least 500 milliseconds.
    pub fn with_watch_rpc_timeout(mut self, watch_rpc_timeout: Duration) -> Result<Self, Status> {
        if watch_rpc_timeout < MIN_WATCH_RPC_TIMEOUT {
            return Err(Status::invalid_argument(format!(
                "Watch RPC timeout must be at least {MIN_WATCH_RPC_TIMEOUT:?}",
            )));
        }
        self.watch_rpc_timeout = watch_rpc_timeout;
        Ok(self)
    }

    /// Sets the minimum retry delay for exponential backoff.
    pub fn with_min_retry_delay(mut self, min_retry_delay: Duration) -> Self {
        self.min_retry_delay = min_retry_delay;
        self
    }

    /// Sets the maximum retry delay for exponential backoff.
    pub fn with_max_retry_delay(mut self, max_retry_delay: Duration) -> Self {
        self.max_retry_delay = max_retry_delay;
        self
    }

    /// Sets whether rate limiting is enabled for watch RPC calls.
    pub fn with_enable_rate_limiting(mut self, enable_rate_limiting: bool) -> Self {
        self.enable_rate_limiting = enable_rate_limiting;
        self
    }
}
