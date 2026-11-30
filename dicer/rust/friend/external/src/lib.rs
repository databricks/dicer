//! Public accessor for creating AppTarget instances.
//!
//! This module provides a public API for creating `Target` instances for Dicer-sharded services
//! that are uniquely identified by App Identifiers (<internal link>).

use dicer_rust_external_clerk::{set_slicelet_port_override_internal, ClerkBuilder};
use dicer_rust_external_types::Target;

/// Creates a `Target` for a Dicer-sharded service that is uniquely identified by a 
/// App Identifier (<internal link>) with the given `app` and `app_instance`.
///
/// # Arguments
///
/// * `app` - The name of the Dicer-sharded service, i.e. its app name. Must meet the
///   requirements for RFC 1123 label names:
///   - contain at most 63 characters
///   - contain only lowercase alphanumeric characters or '-'
///   - start with an alphanumeric character
///   - end with an alphanumeric character
///
/// * `app_instance` - The app instance ID of the running instance of the Dicer-sharded service. A
///   running instance is a deployment of the service whose pods should be sharded together by Dicer
///   as a single group. Must satisfy the same RFC 1123 label name requirements as `app`.
///
/// # Errors
///
/// Returns an error if `app` or `app_instance` is not a valid RFC 1123 label. The validated `App`
/// and `AppInstance` types are strict subsets of RFC 1123 labels, so their string values are always
/// accepted.
///
/// # Examples
///
/// ```no_run
/// use dicer_rust_friend_external::new_app_target;
///
/// let target = new_app_target("my-service", "instance-1").expect("valid RFC 1123 labels");
/// ```
pub fn new_app_target(
    app: impl Into<String>,
    app_instance: impl Into<String>,
) -> anyhow::Result<Target> {
    dicer_rust_external_types::target::new_app_target(app, app_instance)
}

/// Extension trait for `ClerkBuilder` including advanced configuration settings for advanced Dicer
/// integration scenarios.
pub trait ClerkBuilderExtension {
    /// Sets the watch server port of the Slicelet that the Clerk will connect to. While generally
    /// Clerks connect to a statically assigned port and the "databricks.dicer.slicelet.rpc.port"
    /// DB_CONF can be used to determine the port, in situations where a process hosts multiple
    /// Clerks and where the Slicelets are (e.g.) accessed via a proxy, this method allows
    /// programmatic, dynamic assignment of the port.
    ///
    /// # Examples
    ///
    /// ```no_run
    /// # use tonic::transport::Channel;
    /// use dicer_rust_external_clerk::{Clerk, ClerkBuilder};
    /// # use dicer_rust_external_types::{ResourceAddress, Target};
    /// use dicer_rust_friend_external::ClerkBuilderExtension;
    /// #
    /// # let target = Target::new("my-service").expect("valid target");
    /// # let tls_options = None;
    /// # let slicelet_hostname = "localhost".to_string();
    /// # let stub_factory = |addr: &ResourceAddress| {
    /// #     let channel = Channel::builder(addr.uri().clone()).connect_lazy();
    /// #     Ok(channel)
    /// # };
    /// #
    /// let builder: ClerkBuilder =
    ///     ClerkBuilder::new(target, tls_options, slicelet_hostname)
    ///     .set_slicelet_port_override(443);
    /// let clerk: Clerk<Channel> = builder.build(stub_factory).expect("failed to build clerk");
    /// ```
    fn set_slicelet_port_override(self, port: u16) -> Self;
}

impl ClerkBuilderExtension for ClerkBuilder {
    fn set_slicelet_port_override(mut self, port: u16) -> Self {
        set_slicelet_port_override_internal(&mut self, port);
        self
    }
}
