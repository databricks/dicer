use std::fmt::{self, Debug, Formatter};
use std::net::IpAddr;

use tonic::Status;
use dicer_rust_client::{
    set_clerk_feature_rollout_flag_for_test,
    ClerkImpl,
    ClerkImplBuilder,
    RetryTokenImpl,
};
use dicer_rust_client_feature_rollouts::DicerClientFeatureRolloutFlag;
use dicer_rust_common::Generation;
use dicer_rust_external_types::target::AppTarget;
use dicer_rust_external_types::{ResourceAddress, SliceKey, Target};
use raf_tls::TlsOptions;

/// A client for routing requests to the right resource (e.g., pod) within the same cluster.
/// If you need cross-cluster routing, please reach out to the maintainers.
///
/// Using Clerks for pod-to-pod forwarding (e.g., an RPC is first sent to a random pod, which then
/// sends it to an assigned peer pod in the same service) is an anti-pattern. Please reach out to
/// the maintainers if you believe you have such a use case.
///
/// # Examples
///
/// Creating a Clerk that returns Tonic client stubs:
///
/// ```no_run
/// use std::time::Duration;
///
/// use dicer_rust_external_clerk::ClerkBuilder;
/// use dicer_rust_external_types::{ResourceAddress, SliceKey};
/// use tonic::transport::Channel;
/// use my_service::my_service_client::MyServiceClient;
///
/// let stub_factory = |addr: &ResourceAddress| {
///     let channel = Channel::builder(addr.uri().clone()).connect_lazy();
///     Ok(MyServiceClient::new(channel))
/// };
///
/// let clerk = ClerkBuilder::new(target, tls_options, slicelet_hostname)
///     .build(stub_factory)?;
///
/// // Consider using a timeout on the Clerk being ready, or have a background task that retries if
/// // the Clerk is not a hard dependency. The example below shows an example of waiting with a
/// // timeout.
/// match tokio::time::timeout(Duration::from_secs(30), clerk.ready()).await {
///     Ok(_) => { /* Clerk is ready */ },
///     Err(e) => tracing::error!("Clerk is not ready after 30 seconds: {:?}", e),
/// }
///
/// // Call get_stub_for_key to get a stub and call the RPC on it.
/// match clerk.get_stub_for_key(&SliceKey::MIN) {
///     Ok(Some(mut stub)) => {
///         let _response: Result<tonic::Response<MyServiceResponseP>, Status> =
///             stub.my_service_rpc(MyServiceRequestP {
///                 param1: "value1".into(),
///                 param2: 42,
///             }).await;
///         // Handle the response here ...
///     }
///     Ok(None) => {
///         // No Dicer assignment is known yet (clerk not ready, no slicelets available).
///     }
///     Err(_error) => {
///         // The stub factory returned an error.
///     }
/// }
/// ```
/// Creating a Clerk that returns raw Tonic channels:
///
/// ```no_run
/// use tonic::transport::Channel;
///
/// let stub_factory = |addr: &ResourceAddress| {
///     Ok(Channel::builder(addr.uri().clone()).connect_lazy())
/// };
///
/// let clerk: Clerk<Channel> = ClerkBuilder::new(target, tls_options, slicelet_hostname)
///     .build(stub_factory)?;
///
/// // Similar logic to await clerk.ready(), which we omit here for brevity.
///
/// // Use the get_stub_for_key method to get a stub and call the RPC on it.
/// match clerk.get_stub_for_key(&SliceKey::MIN) {
///     Ok(Some(channel)) => {
///         // Construct a client stub from the channel and call the RPC on it.
///         let mut stub = MyServiceClient::new(channel);
///         let _response: Result<tonic::Response<MyServiceResponseP>, Status> = stub
///             .my_service_rpc(MyServiceRequestP {
///                 param1: "value1".into(),
///                 param2: 42,
///             }).await;
///         // Handle the response here ...
///     }
///     Ok(None) => {
///         // No Dicer assignment is known yet (clerk not ready, no slicelets available).
///     }
///     Err(_error) => {
///         // The stub factory returned an error.
///     }
/// }
///
/// ```
pub struct Clerk<S> {
    imp: ClerkImpl<S>,
}

impl<S> Clerk<S>
where
    S: Clone + Send + Sync + 'static,
{
    /// For the given `key`, returns the stub for the resource affinitized to that key. If there
    /// are multiple resources affinitized to the key (due to Dicer asymmetric key replication), a
    /// random resource will be chosen.
    ///
    /// # Returns
    ///
    /// * `Ok(Some(stub))` - Successfully got a stub for the key.
    /// * `Ok(None)` - No assignment is currently known (Clerk not ready), or the key has no
    ///   resources assigned.
    /// * `Err(e)` - The stub factory failed to create a stub.
    pub fn get_stub_for_key(&self, key: &SliceKey) -> anyhow::Result<Option<S>> {
        self.imp.get_stub_for_key(key)
    }

    /// Returns a stub for every resource assigned to `key`, including all replicas. The order is
    /// unspecified. Returns an empty vector if the Clerk has no assignment yet.
    ///
    /// The result reflects the current assignment known to the Clerk.
    ///
    /// Returns an error if the stub factory fails for any resource. Returns no partial result.
    pub fn get_all_stubs_for_key(&self, key: &SliceKey) -> anyhow::Result<Vec<S>> {
        self.imp.get_all_stubs_for_key(key)
    }

    /// An async function that completes when this Clerk has received an initial resource mapping
    /// and is ready to route requests.
    ///
    /// If the function fails, it means that there's a permanent error preventing the Clerk from
    /// starting (for example, a configuration error for the [`Target`]).
    pub async fn ready(&self) -> Result<(), Status> {
        self.imp.ready().await
    }
}

/// Builder for constructing a [`Clerk`].
pub struct ClerkBuilder {
    imp_builder: ClerkImplBuilder,
}

impl ClerkBuilder {
    /// Returns a builder for creating a new `Clerk` instance. It is strongly recommended to create
    /// a single `Clerk` instance per target per process.
    ///
    /// For generality, Dicer maps the slice key to a [`ResourceAddress`], then calls an
    /// application-defined stub factory to map the address to an application-specific Stub type.
    ///
    /// The stub is typically an RPC stub, but can be any type, even just the raw resource address
    /// if the application needs total control. The factory function to create the stub is passed
    /// to the [`ClerkBuilder::build`] method.
    ///
    /// Stubs are cached in the Clerk and required to be Clone, Send and Sync. Note that Tonic
    /// client stubs are Send and Sync if the underlying transport is [`tonic::transport::Channel`],
    /// and that cloning them is cheap and encouraged, internally they will share the same channel
    /// for communication, see [tonic client](https://docs.rs/tonic/latest/tonic/client/index.html).
    ///
    /// The Clerk will not immediately be ready to route as network communication is needed to
    /// obtain the initial resource mapping. Applications may observe completion of the
    /// [`Clerk::ready`] async function to learn when the Clerk has received an initial resource
    /// assignment.
    ///
    /// The mapping of SliceKeys to resources is updated asynchronously, so there is no guarantee
    /// that the Slicelet to which a request is routed by the Clerk will still own the key when it
    /// receives that request. As a result, the application should check for ownership/affinity on
    /// the Slicelet side when handling a request. For the same reason, the caller should call
    /// [`Clerk::get_stub_for_key`] to get a new stub for each request, rather than reusing the
    /// same stub.
    ///
    /// # Arguments
    ///
    /// * `target` - Identifies the Dicer target that the Clerk will route requests to.
    /// * `tls_options` - If `tls_options` is `None`, then plain text communication will be used.
    ///                  Plain text must only be used in tests or when a local proxy adds TLS to
    ///                  outgoing connections.
    /// * `slicelet_hostname` - The hostname of the Slicelet service that serves assignments.
    pub fn new(target: Target, tls_options: Option<TlsOptions>, slicelet_hostname: String) -> Self {
        Self {
            imp_builder: ClerkImplBuilder::new(target, tls_options, slicelet_hostname),
        }
    }

    /// Builds the Clerk with the given stub factory. Returns immediately without waiting for the
    /// initial assignment. Call [`Clerk::ready`] asynchronously to wait for the Clerk to be ready
    /// to route requests. RAF channel-construction errors are returned synchronously.
    ///
    /// # Arguments
    ///
    /// * `stub_factory` - Function that creates a stub for a given resource address.
    pub fn build<S>(
        self,
        stub_factory: impl Fn(&ResourceAddress) -> anyhow::Result<S> + Send + Sync + 'static,
    ) -> Result<Clerk<S>, Status>
    where
        S: Clone + Send + Sync + 'static,
    {
        self.imp_builder
            .build(stub_factory)
            .map(|imp| Clerk { imp })
    }
}

impl<S> Debug for Clerk<S> {
    fn fmt(&self, f: &mut Formatter<'_>) -> fmt::Result {
        Debug::fmt(&self.imp, f)
    }
}

/// Sets the watch server port of the Slicelet that the Clerk will connect to. This is used in tests
/// and by `ClerkBuilderExtension`. Normally, the statically assigned port should be used, but in
/// production the port may be overridden by setting the `databricks.dicer.slicelet.rpc.port`
/// DB_CONF.
/// Advanced Dicer integrations that need to use different ports for different Clerks must use the
/// [`ClerkBuilderExtension::set_slicelet_port_override`] method.
pub fn set_slicelet_port_override_internal(clerk_builder: &mut ClerkBuilder, port: u16) {
    clerk_builder.imp_builder.set_slicelet_port_override(port);
}

/// Sets the watch_from_data_plane flag for data plane direct clerks.
///
/// This is used for clerks running in the data plane that watch assignments directly from the
/// Dicer Assigner (bypassing the local Slicelet). When true, this adds the
/// `x-databricks-upstream-host-port` header to watch requests so that S2S Proxy can route them.
///
/// This should only be set by data plane direct clerk creation functions.
pub fn set_watch_from_data_plane_internal(
    clerk_builder: &mut ClerkBuilder,
    watch_from_data_plane: bool,
) {
    clerk_builder
        .imp_builder
        .set_watch_from_data_plane(watch_from_data_plane);
}

/// Configures direct Assigner watches for the internal direct-Clerk accessor.
///
/// Not re-exported by the customer-facing umbrella crate.
pub fn configure_direct_clerk_internal(
    clerk_builder: &mut ClerkBuilder,
    watch_from_data_plane: bool,
    alternative_target_opt: Option<AppTarget>,
) {
    clerk_builder
        .imp_builder
        .configure_direct_clerk(watch_from_data_plane, alternative_target_opt);
}

/// Binds the Clerk's watch connection to `source_ip` as its local (source) address, so the watch
/// egresses through the interface owning that address rather than the one the default route
/// selects. Without this, the kernel picks the source address.
///
/// Not part of the customer API; exposed only for the multi-NIC Clerk accessor friend crate.
///
/// `source_ip` must be a non-wildcard local address on the pod. The bind happens per connection
/// when the watch channel dials, so a non-local address surfaces as a failure to reach the
/// Slicelet: the Clerk still builds and [`Clerk::ready`] never completes.
pub fn set_source_ip_internal(clerk_builder: &mut ClerkBuilder, source_ip: IpAddr) {
    clerk_builder.imp_builder.set_source_ip(source_ip);
}

/// Prevents lookup sharing for MultiClerk children, which manage their own lookup lifetimes.
///
/// Not re-exported by the customer-facing umbrella crate.
pub fn disable_reuse_lookups_internal(clerk_builder: &mut ClerkBuilder) {
    clerk_builder.imp_builder.disable_reuse_lookups();
}

/// Resets the [`DicerClientFeatureRolloutFlag`] in the `ClerkBuilder` to a test instance.
///
/// This is a free-standing function rather than a method on `ClerkBuilder`, because we don't want
/// it to be callable by customers.
///
/// Note that this function is not re-exported by `//dicer/rust/external:external_lib` and therefore
/// is not accessible by customers.
pub fn set_dicer_client_feature_rollout_flag_for_test(
    clerk_builder: &mut ClerkBuilder,
    test_flag: impl DicerClientFeatureRolloutFlag + 'static,
) {
    set_clerk_feature_rollout_flag_for_test(&mut clerk_builder.imp_builder, test_flag);
}

/// Two-level sharding variant of [`Clerk::get_stub_for_key`]. Not part of the customer API;
/// exposed only for the two-level sharding friend crate, which documents the routing
/// contract.
pub fn get_stub_for_key_two_level_internal<S>(
    clerk: &Clerk<S>,
    primary_key: &SliceKey,
    secondary_key: &SliceKey,
) -> anyhow::Result<Option<S>>
where
    S: Clone + Send + Sync + 'static,
{
    clerk
        .imp
        .get_stub_for_key_two_level(primary_key, secondary_key)
}

/// Retry-aware variant of [`Clerk::get_stub_for_key`]. Not part of the customer API; exposed only
/// for the stateful retry friend crate, which documents the contract.
pub fn get_next_stub_for_key_internal<S>(
    clerk: &Clerk<S>,
    key: &SliceKey,
    retry_token_opt: Option<RetryTokenImpl>,
) -> anyhow::Result<Option<(S, RetryTokenImpl)>>
where
    S: Clone + Send + Sync + 'static,
{
    clerk.imp.get_next_stub_for_key(key, retry_token_opt)
}

/// Returns the generation of the latest assignment known to the given Clerk, or `None` if the
/// Clerk has not yet received an assignment.
///
/// This is a free-standing function that's not exposed to customers.
pub fn get_latest_generation_for_test<S>(clerk: &Clerk<S>) -> Option<Generation> {
    clerk.imp.latest_generation_for_test()
}

/// Test-only: checks the invariants of the precomputed two-level sharding state for the latest
/// assignment known to the given Clerk. Passes trivially when no assignment has been received
/// yet.
///
/// Returns an `INTERNAL` status if an invariant is violated.
pub fn check_clerk_invariants_for_test<S>(clerk: &Clerk<S>) -> Result<(), Status> {
    clerk.imp.check_invariants_for_test()
}
