//! The connection configuration a [`crate::WatchStubManager`] needs to create its watch stubs.
//!
//! Mirrors `WatchStubManagerConfig.scala`.

use std::hash::{Hash, Hasher};
use std::net::IpAddr;
use std::time::Duration;

use dicer_rust_common::ClientType;
use raf_tls::TlsOptions;

use crate::WatchAddress;

/// The client may be directed to use specific addresses for its watch, which are stored in a
/// cache. This conf controls how long we keep unaccessed stubs in the cache. Matches
/// `DEFAULT_WATCH_STUB_CACHE_TIME` in `SliceLookupConfig.scala`.
pub const DEFAULT_WATCH_STUB_CACHE_TIME: Duration = Duration::from_mins(5);

/// The connection configuration a [`crate::WatchStubManager`] needs to create its watch stubs.
///
/// These fields describe the watch connection itself, as opposed to the lookup/request identity
/// fields on [`crate::SliceLookupConfig`]. Two lookups whose `WatchStubManagerConfig`s are equal
/// (e.g. in MultiClerk) describe the same watch connection, which is what lets a shared manager be
/// reused across them.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WatchStubManagerConfig {
    /// Client name used to name the gRPC channels and label the watch-channel metric.
    // Derived by `WatchStubManagerConfig::new` rather than accepted as a parameter, so that it is
    // always computed from that function's parameters.
    client_name: String,

    /// The default watch address the manager's default stub connects to. If the client is in the
    /// data plane, this is the address of the S2S Proxy that forwards watch requests to the general
    /// cluster.
    watch_address: WatchAddress,

    /// TLS options for the watch channels. All stubs the manager creates use these.
    tls_options: Option<TlsOptions>,

    /// Whether the client is running in the data plane and watching assignments from the Dicer
    /// Assigner running in the region's general cluster.
    watch_from_data_plane: bool,

    /// Local (source) address to bind the watch connection to, so it egresses through the interface
    /// owning that address, and which `client_name` includes so a source-bound connection's channels
    /// and metrics stay distinct. `None` lets the kernel pick a source address from the route.
    source_ip: Option<IpAddr>,

    /// How long to cache the gRPC stub for the watch RPC. Part of this config because it changes
    /// how long the manager's redirect connections live, so managers built with different values
    /// are not interchangeable and must not be shared.
    //
    // This field lives here rather than on `SliceLookupConfig` (where Scala keeps it) because the
    // redirect-stub cache it configures is owned by `WatchStubManager` in Rust and by `SliceLookup`
    // in Scala. Each language keeps the field on the config of whichever class owns the cache.
    watch_stub_cache_time: Duration,
}

impl WatchStubManagerConfig {
    /// Creates a [`WatchStubManagerConfig`]. Derives `client_name` from `client_type` and
    /// `target_name` so it stays consistent with the lookup's identity.
    ///
    /// # Arguments
    ///
    /// * `client_type` - The type of the client (Clerk or Slicelet), used to derive `client_name`.
    /// * `target_name` - The name of the Dicer target being watched, used only to derive
    ///   `client_name`; each watch request carries its own target, so this never selects what is
    ///   watched. This is the target's name rather than the target itself because the name is all a
    ///   watch connection is scoped by: a MultiClerk's Clerks watch one connection for many targets
    ///   that differ only in instance ID.
    /// * `watch_address` - The default watch address the manager's default stub connects to. If the
    ///   client is in the data plane, this is the address of the S2S Proxy that forwards watch
    ///   requests to the general cluster.
    /// * `tls_options` - TLS options for the watch channels. All stubs the manager creates use these.
    /// * `watch_from_data_plane` - Whether the client is running in the data plane and watching
    ///   assignments from the Dicer Assigner running in the region's general cluster.
    /// * `watch_stub_cache_time` - How long to cache the gRPC stub for the watch RPC. Most callers
    ///   pass [`crate::DEFAULT_WATCH_STUB_CACHE_TIME`].
    /// * `source_ip` - Local (source) address to bind the watch connection to, so it egresses through
    ///   the interface owning that address, and which `client_name` includes so a source-bound
    ///   connection's channels and metrics stay distinct. `None` lets the kernel pick a source
    ///   address from the route.
    pub fn new(
        client_type: ClientType,
        target_name: &str,
        watch_address: WatchAddress,
        tls_options: Option<TlsOptions>,
        watch_from_data_plane: bool,
        watch_stub_cache_time: Duration,
        source_ip: Option<IpAddr>,
    ) -> Self {
        Self {
            client_name: match source_ip {
                Some(source_ip) => {
                    format!("dicer-{client_type}-{target_name}-src-{}", format_source_ip(source_ip))
                }
                None => format!("dicer-{client_type}-{target_name}"),
            },
            watch_address,
            tls_options,
            watch_from_data_plane,
            watch_stub_cache_time,
            source_ip,
        }
    }

    /// Returns the local (source) address every stub this manager creates binds to.
    pub fn source_ip(&self) -> Option<IpAddr> {
        self.source_ip
    }

    /// Returns the client name used to name the gRPC channels and label the watch-channel metric.
    pub fn client_name(&self) -> &str {
        &self.client_name
    }

    /// Returns the default watch address the manager's default stub connects to.
    pub fn watch_address(&self) -> &WatchAddress {
        &self.watch_address
    }

    /// Returns the TLS options for the watch channels.
    pub fn tls_options(&self) -> &Option<TlsOptions> {
        &self.tls_options
    }

    /// Returns whether the client is watching assignments from the data plane.
    pub fn watch_from_data_plane(&self) -> bool {
        self.watch_from_data_plane
    }

    /// Returns how long to cache the gRPC stub for the watch RPC.
    pub fn watch_stub_cache_time(&self) -> Duration {
        self.watch_stub_cache_time
    }
}

/// Skips `tls_options` because `TlsOptions` does not implement `Hash`. The `TlsOptions` of
/// otherwise-identical configs are unlikely to differ, so we accept the slight hit on performance
/// induced by hash collisions that result from omitting `tls_options` from the hash.
/// The derived `Eq` still compares `TlsOptions`, which is sufficient to differentiate configs.
impl Hash for WatchStubManagerConfig {
    fn hash<H: Hasher>(&self, state: &mut H) {
        // Destructure exhaustively so adding a field is a compile error here, forcing a
        // decision about whether the new field participates in the hash.
        let WatchStubManagerConfig {
            client_name,
            watch_address,
            tls_options: _,
            watch_from_data_plane,
            watch_stub_cache_time,
            source_ip,
        } = self;

        client_name.hash(state);
        watch_address.hash(state);
        watch_from_data_plane.hash(state);
        watch_stub_cache_time.hash(state);
        source_ip.hash(state);
    }
}

/// Formats `source_ip` like Java's `InetAddress.getHostAddress`, so `client_name` matches Scala's.
/// IPv6 is written uncompressed (`2001:db8:0:0:0:0:0:1`) and IPv4-mapped IPv6 as IPv4. There is no
/// `%scope` suffix, since `IpAddr` has no scope ID.
fn format_source_ip(source_ip: IpAddr) -> String {
    match source_ip {
        IpAddr::V4(ipv4_address) => ipv4_address.to_string(),
        IpAddr::V6(ipv6_address) => match ipv6_address.to_ipv4_mapped() {
            Some(ipv4_address) => ipv4_address.to_string(),
            None => ipv6_address
                .segments()
                .map(|segment: u16| format!("{segment:x}"))
                .join(":"),
        },
    }
}
