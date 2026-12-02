use std::net::IpAddr;
use std::time::Duration;

use raf_tls::TlsOptions;

use crate::slice_lookup_config::SliceLookupConfig;
use crate::watch_stub_manager_config::WatchStubManagerConfig;
use crate::WatchAddress;

/// Internal config for a Clerk or Slicelet.
///
/// [`InternalClientConfig`] is designed to be extensible for future use. Any property that pertains
/// to the client itself should be included in the [`InternalClientConfig`].
///
/// See [`WatchStubManagerConfig`] for the watch-connection parameters.
#[derive(Clone)]
pub struct InternalClientConfig {
    /// The debug name shown in the log and string representation of the Clerk/Slicelet.
    pub subscriber_debug_name: String,

    /// The configuration of the [`crate::SliceLookup`] this client uses. Together with
    /// [`WatchStubManagerConfig`], it forms the lookup's [`crate::SliceLookupCache`] key.
    slice_lookup_config: SliceLookupConfig,

    /// The watch-connection configuration used to build the client's [`crate::WatchStubManager`].
    // Derived by `InternalClientConfig::new` rather than accepted as a parameter, so that it is
    // always computed from that function's parameters.
    watch_stub_manager_config: WatchStubManagerConfig,
}

impl InternalClientConfig {
    /// Creates an [`InternalClientConfig`], deriving the [`WatchStubManagerConfig`] from the
    /// `slice_lookup_config`'s client type and target together with the given watch-connection
    /// parameters.
    ///
    /// # Arguments
    ///
    /// * `slice_lookup_config` - The configuration of the [`crate::SliceLookup`] this client uses.
    ///   Together with the derived [`WatchStubManagerConfig`], it forms the lookup's
    ///   [`crate::SliceLookupCache`] key.
    /// * `subscriber_debug_name` - The debug name shown in the log and string representation of the
    ///   Clerk/Slicelet.
    /// * `watch_address`, `tls_options`, `watch_from_data_plane`, `watch_stub_cache_time`,
    ///   `source_ip` - The watch-connection parameters, forwarded to
    ///   [`WatchStubManagerConfig::new`], which documents them.
    pub fn new(
        slice_lookup_config: SliceLookupConfig,
        subscriber_debug_name: String,
        watch_address: WatchAddress,
        tls_options: Option<TlsOptions>,
        watch_from_data_plane: bool,
        watch_stub_cache_time: Duration,
        source_ip: Option<IpAddr>,
    ) -> Self {
        let watch_stub_manager_config = WatchStubManagerConfig::new(
            slice_lookup_config.client_type(),
            slice_lookup_config.target.name(),
            watch_address,
            tls_options,
            watch_from_data_plane,
            watch_stub_cache_time,
            source_ip,
        );
        Self {
            subscriber_debug_name,
            slice_lookup_config,
            watch_stub_manager_config,
        }
    }

    /// Returns the configuration of the [`crate::SliceLookup`] this client uses. Together with
    /// [`Self::watch_stub_manager_config`], it forms the lookup's [`crate::SliceLookupCache`] key.
    pub fn slice_lookup_config(&self) -> &SliceLookupConfig {
        &self.slice_lookup_config
    }

    /// Returns the watch-connection configuration used to build the client's
    /// [`crate::WatchStubManager`].
    pub fn watch_stub_manager_config(&self) -> &WatchStubManagerConfig {
        &self.watch_stub_manager_config
    }
}
