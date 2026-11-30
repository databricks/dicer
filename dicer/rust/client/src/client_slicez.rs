use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, LazyLock, Weak};
use std::time::SystemTime;

use tokio::runtime::{Builder, Runtime};
use caching_rust_util::prefix_logger::PrefixLogger;
use caching_rust_util::sequential_executor::SequentialExecutor;
use caching_rust_util::{caching_error_code, prefix_degraded_alert, system_clock};
use dicer_client_proto_client_dpage_proto_library::dicer::{
    ClientInfoViewP,
    ClientSliceViewP,
    ClientTargetViewP,
    UnattributedLoadEntryViewP,
};
use dicer_common_proto_dpage_proto_library::dicer::{ClerkViewP, SliceletViewP};
use dicer_rust_common::{
    get_assignment_view_proto,
    system_time_to_string,
    target_to_parseable_description,
    Assignment,
    ClerkSubscriberSlicezData,
    SliceletSubscriberSlicezData,
};
use dicer_rust_external_types::{Slice, SliceKey, Target};
use dicer_rust_friend::Squid;

/// The global [`ClientSlicez`] singleton that is initialized with dPage wiring set up if when
/// accessed for the first time.
pub static CLIENT_SLICEZ: LazyLock<ClientSlicez> = LazyLock::new(|| {
    let client_slicez = ClientSlicez::new();

    // Set up the dPage wiring, and fire a degraded alert if it fails.
    if let Err(error) = crate::client_dpage::setup(|| async { CLIENT_SLICEZ.get_json().await }) {
        let logger = PrefixLogger::new("ClientSlicez", "");
        prefix_degraded_alert!(
            logger,
            caching_error_code::RUST_DICER_CLIENT_DPAGE_REGISTRATION_ERROR,
            "Failed to register Dicer client dPages: {error}",
        );
    }

    client_slicez
});

/// The inner state of the [`ClientSlicez`] managing the set of registered client exporters.
struct ClientSlicezInner {
    /// Registered clients that are exporting their Slicez data, keyed by their debug name.
    client_exporters: HashMap<String, Weak<dyn ClientTargetSlicezDataExporter>>,
}

impl ClientSlicezInner {
    /// Adds a new exporter to the set of registered exporters.
    fn add_exporter(&mut self, exporter: Arc<dyn ClientTargetSlicezDataExporter>) {
        let debug_name: String = exporter.get_debug_name().to_string();
        let weak_exporter: Weak<dyn ClientTargetSlicezDataExporter> = Arc::downgrade(&exporter);
        self.client_exporters.insert(debug_name, weak_exporter);
    }

    /// Removes dead weak references for exporters that were dropped.
    fn remove_dead_exporters(&mut self) {
        self.client_exporters
            .retain(|_, weak_exporter| weak_exporter.upgrade().is_some());
    }
}

/// Process-wide aggregator for Dicer client debugging data stored in [`CLIENT_SLICEZ`].
///
/// `ClientSlicez` is a singleton by design: exactly one instance should exist per process lifetime,
/// created via [`get_or_init_client_slicez`].
///
/// Rust Dicer does not support zPages; the "slicez" name is kept for Scala `ClientSlicez` parity.
pub struct ClientSlicez {
    sequential_executor: SequentialExecutor<ClientSlicezInner>,
    /// Holds a dedicated runtime since the ClientSlicez is a process-lifetime singleton.
    _runtime: Runtime,
}

impl ClientSlicez {
    /// Intentionally private so that it can only be created by [`get_or_init_client_slicez`].
    fn new() -> Self {
        let inner = ClientSlicezInner {
            client_exporters: HashMap::new(),
        };

        // Create a dedicated runtime so that the global singleton is not tied to a runtime of
        // a specific caller.
        let runtime: Runtime = Builder::new_multi_thread()
            .worker_threads(1)
            .thread_name("dicer-client-slicez")
            .enable_all()
            .build()
            .expect("Failed to create dedicated runtime for ClientSlicez");

        let sequential_executor = {
            let _runtime_guard = runtime.enter();
            SequentialExecutor::new(inner, system_clock())
        };

        sequential_executor.start(runtime.handle());

        Self {
            sequential_executor,
            _runtime: runtime,
        }
    }

    /// Registers a new client that is exporting their Slicez data.
    pub fn register(&self, exporter: Arc<dyn ClientTargetSlicezDataExporter>) {
        self.sequential_executor.execute(move |_executor, inner| {
            inner.remove_dead_exporters();
            inner.add_exporter(exporter);
        });
    }

    /// Returns the JSON representation of all registered clients.
    pub async fn get_json(&self) -> String {
        let exporters: Vec<Arc<dyn ClientTargetSlicezDataExporter>> = self
            .sequential_executor
            .call(|_executor, inner| {
                inner.remove_dead_exporters();
                inner
                    .client_exporters
                    .values()
                    .filter_map(Weak::upgrade)
                    .collect()
            })
            .await;

        let mut client_target_views: Vec<ClientTargetViewP> = Vec::with_capacity(exporters.len());
        for exporter in exporters {
            client_target_views.push(exporter.get_slicez_data().await.to_view_proto());
        }

        match serde_json::to_string(&ClientSliceViewP {
            clients: client_target_views,
            error: None,
        }) {
            Ok(json) => json,
            Err(err) => serde_json::json!({
                "error": format!("failed to serialize dpage data: {err}")
            })
            .to_string(),
        }
    }

    /// Returns the number of live registered exporters for testing purposes.
    pub async fn exporter_count_for_test(&self) -> usize {
        self.sequential_executor
            .call(|_executor, inner| {
                inner.remove_dead_exporters();
                inner.client_exporters.len()
            })
            .await
    }
}

/// Trait that allows the caller to get the [`ClientTargetSlicezData`] for displaying.
#[async_trait::async_trait]
pub trait ClientTargetSlicezDataExporter: Send + Sync + 'static {
    /// Returns the debug name of the exporter, each exporter must have a unique debug name.
    fn get_debug_name(&self) -> &str;

    /// Returns the [`ClientTargetSlicezData`] for the exporter.
    async fn get_slicez_data(&self) -> ClientTargetSlicezData;
}

/// An immutable data structure that contains information that can be displayed on the debugging
/// webpage.
pub struct ClientTargetSlicezData {
    /// The target associated with this client.
    pub target: Target,

    /// The subscriber data for the slicelets associated with this client.
    pub slicelets_data: Vec<SliceletSubscriberSlicezData>,

    /// The subscriber data for the clerks associated with this client.
    pub clerks_data: Vec<ClerkSubscriberSlicezData>,

    /// The latest assignment known by this client.
    pub assignment_opt: Option<Assignment>,

    /// Local load attributed to assigned resources by this client.
    pub reported_load_per_resource_opt: Option<HashMap<Squid, f64>>,

    /// Local load attributed to slices by this client.
    pub reported_load_per_slice_opt: Option<HashMap<Slice, f64>>,

    /// Local hot key load observed by this client, keyed by slice key.
    pub top_keys_opt: Option<BTreeMap<SliceKey, f64>>,

    /// The Slicelet SQUID for Slicelet clients. Clerks leave this empty.
    pub squid_opt: Option<Squid>,

    /// Local load not attributed to known assigned resources by this client.
    pub unattributed_load_by_slice_opt: Option<HashMap<Slice, f64>>,

    /// Human-readable debug name for this client subscriber.
    pub subscriber_debug_name: String,

    /// The watch target of the client (a configured RAF target or a redirect URI).
    pub watch_address: String,

    /// The time since which the current watch address has been used.
    pub watch_address_used_since: SystemTime,

    /// The time of the last successful heartbeat received from the assignment distributor for
    /// this client.
    pub last_successful_heartbeat: SystemTime,
}

impl ClientTargetSlicezData {
    /// Converts this Slicez data into the structured view proto consumed by the client DPage.
    pub fn to_view_proto(&self) -> ClientTargetViewP {
        // Sort by low key for deterministic DPage display ordering.
        let unattributed_load_entries: Vec<UnattributedLoadEntryViewP> = self
            .unattributed_load_by_slice_opt
            .as_ref()
            .map(|unattributed_load_by_slice| {
                let mut entries: Vec<(&Slice, &f64)> = unattributed_load_by_slice.iter().collect();
                entries.sort_by(|(left, _), (right, _)| {
                    left.low_inclusive().cmp(right.low_inclusive())
                });
                entries
                    .into_iter()
                    .map(|(slice, load)| UnattributedLoadEntryViewP {
                        low_key: Some(format!("{:?}", slice.low_inclusive())),
                        high_key: Some(format!("{:?}", slice.high_exclusive())),
                        load: Some(*load),
                    })
                    .collect()
            })
            .unwrap_or_default();

        ClientTargetViewP {
            target: Some(target_to_parseable_description(&self.target)),
            slicelets: self
                .slicelets_data
                .iter()
                .map(|slicelet_data| SliceletViewP {
                    debug_name: Some(slicelet_data.debug_name.clone()),
                    watch_address: Some(slicelet_data.address.clone()),
                })
                .collect(),
            clerks: self
                .clerks_data
                .iter()
                .map(|clerk_data| ClerkViewP {
                    debug_name: Some(clerk_data.debug_name.clone()),
                })
                .collect(),
            assignment: self.assignment_opt.as_ref().map(|assignment| {
                get_assignment_view_proto(
                    Some(assignment),
                    self.reported_load_per_resource_opt.as_ref(),
                    self.reported_load_per_slice_opt.as_ref(),
                    self.top_keys_opt.as_ref(),
                )
            }),
            client_info: Some(ClientInfoViewP {
                subscriber_debug_name: Some(self.subscriber_debug_name.clone()),
                watch_address: Some(self.watch_address.clone()),
                watch_address_used_since: Some(system_time_to_string(
                    self.watch_address_used_since,
                )),
                last_successful_heartbeat: Some(system_time_to_string(
                    self.last_successful_heartbeat,
                )),
                squid_address: self
                    .squid_opt
                    .as_ref()
                    .map(|squid| squid.resource_address().as_str().to_string()),
                squid_uuid: self
                    .squid_opt
                    .as_ref()
                    .map(|squid| squid.resource_uuid().to_string()),
            }),
            unattributed_load: unattributed_load_entries,
        }
    }
}
