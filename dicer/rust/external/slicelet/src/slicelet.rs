use std::fmt;
use std::fmt::{Debug, Formatter};
use std::sync::Arc;

use futures::Stream;
use tonic::Status;
use common_conf_rust_whereami::WhereAmI;
pub use dicer_rust_client::ReadinessProvider;
use dicer_rust_client::{SliceKeyHandleImpl, SliceletBuilderImpl, SliceletImpl};
use dicer_rust_client_feature_rollouts::DicerClientFeatureRolloutFlag;
use dicer_rust_common::{Assignment, SliceletAssignmentCellValue};
use dicer_rust_external_types::{Slice, SliceKey, Target};
use dicer_rust_friend::Squid;
use raf_tls::TlsOptions;
use uuid::Uuid;

/// The Dicer client library used on the server side in Dicer-sharded services.
///
/// Every server in a Dicer-sharded service must have exactly one `Slicelet`. It sends heartbeats to
/// Dicer so that Dicer knows to assign keys to it.
///
/// You almost certainly want to keep the `Slicelet` running for the lifetime of your server. Beware
/// that if you drop it, then it will stop sending heartbeats to Dicer, and thus Dicer will remove
/// your server from the assignment.
///
/// As of November 2025, the Rust `Slicelet` is supported in:
///  - The control plane, i.e. General and General Classic clusters.
///  - The data plane where WhereAmI is supported.
///
/// If you need to use it in other situations, please reach out to the maintainers.
pub struct Slicelet {
    imp: SliceletImpl,
}

impl Slicelet {
    /// Returns a builder for creating a new `Slicelet` instance.
    ///
    /// # Arguments
    ///
    /// * `target` - Identifies the Dicer target that the current server is part of.
    ///
    /// * `tls_options` - The TLS options to use when sending requests to Dicer and when accepting
    ///                   requests from Clerks.
    ///
    ///   For use from trusted nodes in the data plane (e.g. system pool nodes, but not Dblet
    ///   nodes), `tls_options` must contain an SNP System Trusted DP Misc cert, as created by
    ///   following the instructions here:
    ///   <internal link>.
    ///
    ///   If `tls_options` is `None`, then plain text communication will be used. Plain text must
    ///   only be used in tests or when running on Dblet nodes. (When running on Dblet nodes,
    ///   communication is over plain HTTP to the Node Envoy Proxy, which then switches to HTTPS
    ///   when forwarding requests to S2S Proxy.)
    pub fn builder(target: Target, tls_options: Option<TlsOptions>) -> SliceletBuilder {
        SliceletBuilder {
            imp: SliceletImpl::builder(target, tls_options),
        }
    }

    /// Starts the Slicelet such that it informs Dicer that this server is available to handle RPCs
    /// (and may be included in future assignments).
    ///
    /// PRECONDITION: Must not have already been called.
    ///
    /// # Arguments
    ///
    /// * `self_port` - The port on the local server to which Clerk requests will be routed. Used in
    ///   conjunction with the pod's IP address.
    ///
    /// # Panics
    ///
    /// This method panics if not called within a Tokio environment, or if called more than once.
    pub async fn start(&self, self_port: u16) -> Result<(), Status> {
        self.imp.start(self_port).await
    }

    /// Creates a handle that can be used to track ownership of a key during an in-progress
    /// operation.
    ///
    /// [`SliceKeyHandle::is_assigned_continuously`] can be checked before externalizing any
    /// results. See the documentation for [`SliceKeyHandle`] for more details.
    ///
    /// The caller should call [`SliceKeyHandle::increment_load_by`] to report the load to Dicer
    /// for **every** request received by this Slicelet, even requests which have been load shed
    /// for a key which is not owned by this Slicelet.
    pub fn create_handle<'a>(&'a self, key: &'a SliceKey) -> SliceKeyHandle<'a> {
        let slice_key_handle_imp: SliceKeyHandleImpl<'a> = self.imp.create_handle(key);
        SliceKeyHandle {
            imp: slice_key_handle_imp,
        }
    }

    /// See [`SliceKeyHandle::create_handle`] for details.
    ///
    /// In contrast to [`SliceKeyHandle::create_handle`], this method creates a handle with no
    /// lifetime restrictions. This method is useful when the user already has an owned SliceKey,
    /// as, compared to calling `create_handle(&slice_key).into_owned()`, this method avoids
    /// the overhead of cloning the SliceKey.
    pub fn create_owned_handle(&self, key: SliceKey) -> SliceKeyHandle<'static> {
        let slice_key_handle_imp: SliceKeyHandleImpl<'static> = self.imp.create_owned_handle(key);
        SliceKeyHandle {
            imp: slice_key_handle_imp,
        }
    }

    /// Returns the slices that are currently assigned to this server.
    ///
    /// Note that if you just want to check whether a key is currently assigned, you should use
    /// [`SliceKeyHandle::is_assigned_continuously`] instead of this.
    pub fn assigned_slices(&self) -> AssignedSlicesRef {
        AssignedSlicesRef {
            assignment: self.imp.assigned_slices(),
        }
    }

    /// Returns a stream that emits signals indicating that the assignment has changed. The caller
    /// may consult [`Slicelet::assigned_slices`] to determine which Slices are assigned to this
    /// server when a signal is emitted.
    ///
    /// If the Slicelet has already started and received an assignment, then the stream will
    /// immediately emit a signal to ensure that you don't miss the initial assignment.
    ///
    /// Note that the stream may spuriously emit a signal when there have been no changes to the
    /// Slicelet's assignment since the previous signal. Additionally, the stream is not guaranteed
    /// to emit a signal for every assignment change. If multiple assignment changes occur in quick
    /// succession, it may only emit one signal after the last one.
    ///
    /// We recommend using the data structures in the `rangemap` crate to interpret assignment
    /// changes. For example, a listener that loads added and unloads removed SliceKeys can
    /// implement code like this:
    ///
    /// ```
    /// use futures::StreamExt;
    /// use rangemap::RangeSet;
    /// use std::ops::Range;
    /// use dicer_rust_external::{HighSliceKey, Slice, SliceKey, Slicelet};
    ///
    /// /// Converts the given slice to a Rust `Range`.
    /// fn slice_to_range(slice: &Slice) -> Range<HighSliceKey> {
    ///     slice.low_inclusive().clone().into_high_key()..slice.high_exclusive().to_owned()
    /// }
    ///
    /// /// Returns the set of ranges that are present in `set1` but not in `set2`.
    /// fn difference(
    ///     set1: &RangeSet<HighSliceKey>,
    ///     set2: &RangeSet<HighSliceKey>,
    /// ) -> RangeSet<HighSliceKey> {
    ///     let mut diff: RangeSet<HighSliceKey> = set1.clone();
    ///     for range in set2.iter() {
    ///         diff.remove(range.clone());
    ///     }
    ///     diff
    /// }
    ///
    /// async fn handle_assignment_changes(slicelet: &Slicelet) {
    ///     let mut assigned_ranges: RangeSet<HighSliceKey> = RangeSet::new();
    ///     let mut assignment_update_signals = slicelet.assignment_update_signals();
    ///     loop {
    ///         // Wait for the next assignment change.
    ///         assignment_update_signals.next().await;
    ///
    ///         // Convert the assigned Slices to a RangeSet.
    ///         let previous_assigned_ranges = assigned_ranges;
    ///         assigned_ranges = slicelet.assigned_slices().iter().map(slice_to_range).collect();
    ///
    ///         // Unload the slices that are in the previous but not the current assignment.
    ///         unload(difference(&previous_assigned_ranges, &assigned_ranges));
    ///
    ///         // Load the slices that are in the current but not the previous assignment.
    ///         load(difference(&assigned_ranges, &previous_assigned_ranges));
    ///     }
    /// }
    ///
    /// fn load(ranges: RangeSet<HighSliceKey>) {
    ///     // Do something to load state for new slices that have been assigned.
    /// }
    ///
    /// fn unload(ranges: RangeSet<HighSliceKey>) {
    ///     // Do something to unload state for slices that are no longer assigned.
    /// }
    /// ```
    pub fn assignment_update_signals(&self) -> impl Stream<Item = ()> + Unpin + use<> {
        self.imp.assignment_update_signals()
    }
}

impl Debug for Slicelet {
    fn fmt(&self, f: &mut Formatter) -> fmt::Result {
        Debug::fmt(&self.imp, f)
    }
}

/// A view of the slices that were assigned to this server as of some point in time.
pub struct AssignedSlicesRef {
    // An owned `Arc`, not a `watch_cell::Ref`. A `Ref` must be short-lived.
    // A customer can keep an `AssignedSlicesRef` for a long time.
    assignment: Arc<SliceletAssignmentCellValue>,
}

impl Debug for AssignedSlicesRef {
    fn fmt(&self, f: &mut Formatter) -> fmt::Result {
        write!(f, "{:?}", self.assignment.slice_set)
    }
}

impl AssignedSlicesRef {
    /// Returns an iterator over the assigned slices.
    pub fn iter(&self) -> std::slice::Iter<'_, Slice> {
        self.assignment.slice_set.iter()
    }
}

impl<'a> IntoIterator for &'a AssignedSlicesRef {
    type Item = &'a Slice;
    type IntoIter = std::slice::Iter<'a, Slice>;

    fn into_iter(self) -> Self::IntoIter {
        self.iter()
    }
}

/// A handle represents an in-progress operation where the Slicelet wants to track ownership of a
/// key. It can call `is_assigned_continuously` before externalizing any results. The handle must be
/// dropped once the operation is complete (e.g. at the end of the RPC handler). `increment_load_by`
/// should be called to report the load to Dicer for **every** request received by this Slicelet,
/// no matter whether the key is owned by this Slicelet or not.
///
/// Example usage:
///
/// ```
/// use tonic::Status;
/// use dicer_rust_external::{SliceKey, SliceKeyHandle, Slicelet};
///
/// # fn process_request(slicelet: &Slicelet, key: &SliceKey) -> Result<(), Status> {
/// let handle: SliceKeyHandle = slicelet.create_handle(key);
/// handle.increment_load_by(1000); // Increase the load by a value proportional to workload (e.g. 1000).
///
/// let state = read_from_database()?;
/// let new_state = process_existing_state(&state)?;
/// write_to_database(&new_state)?;
/// #     Ok(())
/// # }
/// #
/// # struct State;
/// # fn read_from_database() -> Result<State, Status> { unimplemented!() }
/// # fn process_existing_state(state: &State) -> Result<State, Status> { unimplemented!() }
/// # fn write_to_database(state: &State) -> Result<(), Status> { unimplemented!() }
/// ```
pub struct SliceKeyHandle<'a> {
    imp: SliceKeyHandleImpl<'a>,
}

impl SliceKeyHandle<'_> {
    /// Returns whether we believe the key has been continuously assigned to this server since the
    /// handle was created. When true, it is *very likely* that the key was exclusively assigned to
    /// the current server during handle creation, and has not been reassigned at any point
    /// afterwards, but it is not guaranteed.
    ///
    /// This check is performed locally against the latest assignment known to this Slicelet, and
    /// different Slicelets will not learn about assignment changes at the same instant.
    pub fn is_assigned_continuously(&self) -> bool {
        self.imp.is_assigned_continuously()
    }

    /// Accumulates load for the key. This is used by Dicer to make load balancing decisions in its
    /// assignments.
    ///
    /// # Arguments
    ///
    /// * `value` - The amount to increment the load by. Should be positive. 0 or negative values
    ///             will be ignored and logged as a warning.
    pub fn increment_load_by(&self, value: i32) {
        self.imp.increment_load_by(value);
    }

    /// Converts this handle to have static lifetime.
    ///
    /// This is useful when you want to store the handle in a long-lived data structure that cannot
    /// easily be parameterized by the lifetime of the Slicelet and the key, but introduces a little
    /// bit of overhead because it internally has to clone the slice key.
    pub fn into_owned(self) -> SliceKeyHandle<'static> {
        SliceKeyHandle {
            imp: self.imp.into_owned(),
        }
    }
}

/// A builder for [`Slicelet`] instances.
pub struct SliceletBuilder {
    imp: SliceletBuilderImpl,
}

impl SliceletBuilder {
    /// Sets the hostname that will be used by clients to connect to this slicelet host.
    ///
    /// Defaults to the environment variable `POD_IP`. If the `POD_IP` is not defined, then the
    /// hostname must be explicitly set using this method.
    pub fn set_slicelet_hostname(mut self, hostname: String) -> Self {
        self.imp = self.imp.set_slicelet_hostname(hostname);
        self
    }

    /// Sets the unique identifier for the slicelet.
    ///
    /// Defaults to the `POD_UID` environment variable. If the `POD_UID` is not defined, then the
    /// UUID must be explicitly set using this method.
    pub fn set_slicelet_uuid(mut self, uuid: Uuid) -> Self {
        self.imp = self.imp.set_slicelet_uuid(uuid);
        self
    }

    /// Sets the Kubernetes namespace for the slicelet host.
    ///
    /// Defaults to the `NAMESPACE` environment variable. If the `NAMESPACE` is not defined, then
    /// the namespace must be explicitly set using this method.
    pub fn set_slicelet_kubernetes_namespace(mut self, namespace: String) -> Self {
        self.imp = self.imp.set_slicelet_kubernetes_namespace(namespace);
        self
    }

    /// Sets the TLS options for the inbound watch server independently of the outbound
    /// connection to the Assigner.
    ///
    /// By default, both use the TLS options passed to [`Slicelet::builder`]. This override
    /// changes only the watch server's TLS identity and trust configuration; the Assigner
    /// connection continues to use the original options.
    pub fn set_server_tls_options(mut self, tls_options: TlsOptions) -> Self {
        self.imp = self.imp.set_server_tls_options(tls_options);
        self
    }

    /// Creates a [`Slicelet`] using the options configured on this builder.
    ///
    /// Only one `Slicelet` instance may be created per process.
    pub fn build(self) -> Result<Slicelet, Status> {
        self.imp.build().map(|imp| Slicelet { imp })
    }
}

/// Test-only extensions for configuring [`SliceletBuilder`]
///
/// Import these methods in tests to override Slicelet configuration for testing environments.
/// These methods bypass the normal static flag configuration to allow:
/// - Pointing Slicelets at test Assigners (by host and port, or by DBNS address)
/// - Configuring control plane vs data plane watch mode
/// - Auto-assigning RPC ports for multi-instance tests
///
/// # Example
///
/// ```rust,ignore
/// use dicer_rust_external_slicelet::SliceletBuilderForTest;
///
/// let slicelet = Slicelet::builder(target, None)
///     .with_test_assigner("localhost".to_string(), 12345)
///     .with_test_watch_config(false, 0)
///     .build()?;
/// ```
pub trait SliceletBuilderForTest {
    /// Configure the Dicer Assigner connection for test environments.
    ///
    /// Overrides the assigner host and port that would normally come from static flags:
    /// - `databricks.dicer.assigner.host`
    /// - `databricks.dicer.assigner.rpc.port`
    ///
    /// # Arguments
    ///
    /// * `host` - Assigner hostname (typically "localhost" for tests)
    /// * `port` - Assigner RPC port
    fn with_test_assigner(self, host: String, port: u16) -> Self;

    /// Configure the Dicer Assigner connection for test environments with a DBNS address instead
    /// of a host and port.
    ///
    /// Overrides the assigner host that would normally come from the
    /// `databricks.dicer.assigner.host` static flag. Discovery supplies the Assigner's port.
    /// Whichever of this method and [`SliceletBuilderForTest::with_test_assigner`] is called last
    /// takes effect.
    ///
    /// # Arguments
    ///
    /// * `dbns_address` - Assigner DBNS resource string
    fn with_test_assigner_dbns_address(self, dbns_address: String) -> Self;

    /// Configure watch server settings for test environments.
    ///
    /// Overrides watch configuration that would normally come from static flags:
    /// - `databricks.dicer.client.watchFromDataPlane`
    /// - `databricks.dicer.slicelet.rpc.port`
    ///
    /// # Arguments
    ///
    /// * `from_data_plane` - Whether to watch from data plane (false for most tests)
    /// * `rpc_port` - Slicelet RPC port (0 for OS auto-assignment)
    fn with_test_watch_config(self, from_data_plane: bool, rpc_port: u16) -> Self;

    /// Configure a custom readiness provider for test environments.
    ///
    /// This allows configuring a custom [`ReadinessProvider`] for testing purposes.
    /// Production code should not use this method and should rely on the default readiness
    /// provider.
    ///
    /// # Arguments
    ///
    /// * `provider` - A custom readiness provider that must not block
    fn with_readiness_provider(self, provider: ReadinessProvider) -> Self;

    /// Overrides the process-wide WhereAmI for tests.
    ///
    /// Production Slicelets derive location information from the process environment.
    fn with_test_whereami(self, whereami: &'static WhereAmI) -> Self;

    /// Bypass the singleton enforcement, allowing multiple Slicelet instances per process.
    fn allow_multiple_instances(self) -> Self;
}

impl SliceletBuilderForTest for SliceletBuilder {
    fn with_test_assigner(mut self, host: String, port: u16) -> Self {
        self.imp = self.imp.with_test_assigner(host, port);
        self
    }

    fn with_test_assigner_dbns_address(mut self, dbns_address: String) -> Self {
        self.imp = self.imp.with_test_assigner_dbns_address(dbns_address);
        self
    }

    fn with_test_watch_config(mut self, from_data_plane: bool, rpc_port: u16) -> Self {
        self.imp = self.imp.with_test_watch_config(from_data_plane, rpc_port);
        self
    }

    fn with_readiness_provider(mut self, provider: ReadinessProvider) -> Self {
        self.imp = self.imp.with_readiness_provider(provider);
        self
    }

    fn with_test_whereami(mut self, whereami: &'static WhereAmI) -> Self {
        self.imp = self.imp.with_test_whereami(whereami);
        self
    }

    fn allow_multiple_instances(mut self) -> Self {
        self.imp = self.imp.allow_multiple_instances();
        self
    }
}

/// Returns the [`Target`] the given Slicelet is for, including any cluster-URI annotation applied
/// during [`SliceletBuilder::build`].
///
/// This is a free-standing function rather than a method on `Slicelet`, because we don't want it
/// to be callable by all customers — only Linkstore needs it for per-LinkSpace metric labels.
///
/// Note that this function is not re-exported by `//dicer/rust/external:external_lib` and
/// therefore is not accessible by customers. It is re-exported to Linkstore via
/// `//dicer/rust/friend/reexport`.
// Allow dead_code because this function is `pub` for use by other crates (like
// `dicer/rust/friend/reexport`) via the full module path, but is not re-exported at the crate
// root and is not used within this crate. Rust's dead code analysis only looks within the
// current crate, so it sees this as unused.
#[allow(dead_code)]
pub fn get_slicelet_target(slicelet: &Slicelet) -> &Target {
    slicelet.imp.target()
}

/// Returns the latest assignment known to the given Slicelet.
///
/// This is a free-standing function rather than a method on `Slicelet`, because we don't want it to
/// be callable by customers.
///
/// Note that this function is not re-exported by `//dicer/rust/external:external_lib` and therefore
/// is not accessible by customers.
pub fn get_latest_assignment_for_test(slicelet: &Slicelet) -> Option<Assignment> {
    slicelet.imp.latest_assignment_for_test()
}

/// Returns the SQUID for the given Slicelet.
///
/// This is a free-standing function rather than a method on `Slicelet`, because we don't want it to
/// be callable by customers.
///
/// Note that this function is not re-exported by `//dicer/rust/external:external_lib` and therefore
/// is not accessible by customers.
pub fn get_slicelet_squid_for_test(slicelet: &Slicelet) -> Option<Squid> {
    slicelet.imp.squid_for_test()
}

/// Resets the [`DicerClientFeatureRolloutFlag`] in the SliceletBuilder to a test instance.
///
/// This is a free-standing function rather than a method on `SliceletBuilder`, because we don't
/// want it to be callable by customers.
///
/// Note that this function is not re-exported by `//dicer/rust/external:external_lib` and therefore
/// is not accessible by customers.
pub fn set_dicer_client_feature_rollout_flag_for_test(
    mut builder: SliceletBuilder,
    test_flag: impl DicerClientFeatureRolloutFlag + 'static,
) -> SliceletBuilder {
    // Fully qualified, since the client-side function shares this wrapper's name.
    builder.imp = dicer_rust_client::set_dicer_client_feature_rollout_flag_for_test(
        builder.imp,
        test_flag,
    );
    builder
}

/// Returns the port on which the watch server is listening for incoming watch requests.
pub fn get_watch_server_port_for_test(slicelet: &Slicelet) -> Option<u16> {
    slicelet.imp.watch_server_port_for_test()
}
