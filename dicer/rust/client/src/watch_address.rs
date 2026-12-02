use std::fmt::{self, Display, Formatter};

use crate::watch_address_helper;

/// Address of the watch server the client should connect to.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct WatchAddress {
    /// The address passed to the networking layer.
    address: String,
}

impl WatchAddress {
    /// Builds a [`WatchAddress`] for connecting to a watch server
    /// (Assigner or Slicelet) from a full address string.
    pub fn from_address(address: impl Into<String>) -> Self {
        Self {
            address: address.into(),
        }
    }

    /// Builds a [`WatchAddress`] for connecting to a watch server
    /// (Assigner or Slicelet) from a hostname, port, and TLS flag.
    /// A service discovery address `hostname` is used unchanged, without the scheme or port.
    pub fn from_host_port(hostname: impl Into<String>, port: u16, use_tls: bool) -> Self {
        let hostname: String = hostname.into();
        if watch_address_helper::is_service_discovery_address(&hostname) {
            Self::from_address(hostname)
        } else {
            let scheme: &str = if use_tls { "https" } else { "http" };
            Self::from_address(format!("{scheme}://{hostname}:{port}"))
        }
    }

    /// Returns the raw address string of this watch address.
    pub fn as_str(&self) -> &str {
        &self.address
    }
}

impl Display for WatchAddress {
    fn fmt(&self, f: &mut Formatter<'_>) -> fmt::Result {
        f.write_str(&self.address)
    }
}
