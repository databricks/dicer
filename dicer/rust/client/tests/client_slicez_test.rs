use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime};

use tokio::runtime::Builder;
use dicer_rust_client::client_slicez::{
    ClientTargetSlicezData,
    ClientTargetSlicezDataExporter,
    CLIENT_SLICEZ,
};
use dicer_rust_common::{ClerkSubscriberSlicezData, SliceletSubscriberSlicezData};
use dicer_rust_external_types::Target;

/// The next number to use for generating a unique debug name.
static NEXT_DEBUG_NAME_NUM: Mutex<i32> = Mutex::new(0);

/// Generates a unique debug name.
fn get_unique_debug_name() -> String {
    let mut next_num_guard: MutexGuard<i32> = NEXT_DEBUG_NAME_NUM
        .lock()
        .expect("NEXT_DEBUG_NAME_NUM lock poisoned");
    let num: i32 = *next_num_guard;
    *next_num_guard += 1;
    format!("test-exporter-{}", num)
}

/// A test exporter that returns a [`ClientTargetSlicezData`] instance.
struct TestExporter {
    debug_name: String,
}

#[async_trait::async_trait]
impl ClientTargetSlicezDataExporter for TestExporter {
    fn get_debug_name(&self) -> &str {
        &self.debug_name
    }

    async fn get_slicez_data(&self) -> ClientTargetSlicezData {
        // Create and return a synthetic test target.
        let target = Target::new("test-target").expect("Expected synthetic test target");
        ClientTargetSlicezData {
            target,
            slicelets_data: vec![SliceletSubscriberSlicezData {
                debug_name: format!("{}-slicelet", self.debug_name),
                address: "https://test-slicelet:24510".to_string(),
            }],
            clerks_data: vec![ClerkSubscriberSlicezData {
                debug_name: format!("{}-clerk", self.debug_name),
            }],
            assignment_opt: None,
            squid_opt: None,
            subscriber_debug_name: self.debug_name.clone(),
            reported_load_per_resource_opt: None,
            reported_load_per_slice_opt: None,
            top_keys_opt: None,
            unattributed_load_by_slice_opt: None,
            watch_address: "https://test-watch-address:24510".to_string(),
            watch_address_used_since: SystemTime::UNIX_EPOCH + Duration::from_secs(1_234),
            last_successful_heartbeat: SystemTime::UNIX_EPOCH + Duration::from_secs(5_678),
        }
    }
}

#[tokio::test]
async fn register_deduplicates_and_prunes_dropped_exporters() {
    // Test plan: Verify that `ClientSlicez` deduplicates exporter registration by debug name and
    // prunes dropped exporters. Verify this by registering the same exporter twice for each of
    // the two exporters and checking the exporter count grows by two. Also verify `get_json`
    // returns a ClientSliceViewP-style JSON response with live registered exporter data. Then drop
    // the exporter one by one and check the exporter count decreases accordingly
    let exporter1: Arc<dyn ClientTargetSlicezDataExporter> = Arc::new(TestExporter {
        debug_name: get_unique_debug_name(),
    });
    CLIENT_SLICEZ.register(exporter1.clone());
    CLIENT_SLICEZ.register(exporter1.clone());
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, 1);

    let json: String = CLIENT_SLICEZ.get_json().await;
    let parsed: serde_json::Value =
        serde_json::from_str(&json).expect("Expected valid ClientSlicez JSON");
    assert!(parsed.get("error").is_none(), "ClientSlicez JSON should not contain an error: {json}");
    let clients = parsed
        .get("clients")
        .and_then(|value| value.as_array())
        .expect("Expected clients array in ClientSlicez JSON");
    assert!(
        clients.iter().any(|client| {
            client
                .get("client_info")
                .and_then(|client_info| client_info.get("subscriber_debug_name"))
                .and_then(|subscriber_debug_name| subscriber_debug_name.as_str())
                == Some(exporter1.get_debug_name())
        }),
        "Expected ClientSlicez JSON to contain client for {}: {json}",
        exporter1.get_debug_name()
    );
    let expected_slicelet_debug_name: String = format!("{}-slicelet", exporter1.get_debug_name());
    assert!(
        clients.iter().any(|client| {
            client
                .get("slicelets")
                .and_then(|slicelets| slicelets.as_array())
                .and_then(|slicelets| slicelets.first())
                .and_then(|slicelet| slicelet.get("debug_name"))
                .and_then(|debug_name| debug_name.as_str())
                == Some(expected_slicelet_debug_name.as_str())
        }),
        "Expected ClientSlicez JSON to contain snake_case slicelet fields for {}: {json}",
        exporter1.get_debug_name()
    );

    let exporter2: Arc<dyn ClientTargetSlicezDataExporter> = Arc::new(TestExporter {
        debug_name: get_unique_debug_name(),
    });
    CLIENT_SLICEZ.register(exporter2.clone());
    CLIENT_SLICEZ.register(exporter2.clone());
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, 2);

    drop(exporter1);
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, 1);
    drop(exporter2);
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, 0);
}

#[test]
fn singleton_survives_caller_runtime_recreation() {
    // Test plan: Verify that the global `ClientSlicez` singleton remains usable even when caller
    // runtimes are created and dropped, i.e. it is not tied to a specific caller runtime. Do this
    // by creating a first runtime that initializes the client slicez singleton, then dropping it
    // and creating a second runtime that should still be able to get and use the singleton.
    let runtime_one = Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()
        .expect("Expected first runtime to be created");
    runtime_one.block_on(async {
        let json: String = CLIENT_SLICEZ.get_json().await;
        let _: serde_json::Value =
            serde_json::from_str(&json).expect("Expected valid JSON from first runtime");
    });
    drop(runtime_one);

    let runtime_two = Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()
        .expect("Expected second runtime to be created");
    runtime_two.block_on(async {
        let json: String = CLIENT_SLICEZ.get_json().await;
        let _: serde_json::Value =
            serde_json::from_str(&json).expect("Expected valid JSON from second runtime");
    });
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn register_handles_parallel_registration_and_pruning() {
    // Test plan: Verify that `ClientSlicez` handles concurrent registration correctly and
    // prunes dropped exporters. Do this by registering 100 exporters with one spawned task per
    // exporter on a 4-thread runtime, then dropping 50 and finally all 100, verifying the
    // exporter count reaches 100, 50, and 0 respectively.
    let num_exporters: usize = 100;

    // Create 100 exporters.
    let mut exporters: Vec<Arc<dyn ClientTargetSlicezDataExporter>> = (0..num_exporters)
        .map(|_| {
            Arc::new(TestExporter {
                debug_name: get_unique_debug_name(),
            }) as Arc<dyn ClientTargetSlicezDataExporter>
        })
        .collect();

    // Create a barrier to synchronize the tasks to create high contention for the registrations.
    let barrier = Arc::new(tokio::sync::Barrier::new(num_exporters + 1));

    // Register exporters concurrently by spawning one task per exporter.
    let mut join_set = tokio::task::JoinSet::new();
    for exporter in exporters.iter().cloned() {
        let barrier = barrier.clone();
        join_set.spawn(async move {
            barrier.wait().await; // All taks line up here.
            CLIENT_SLICEZ.register(exporter);
        });
    }

    // Release all workers at once and wait for all registrations to complete.
    barrier.wait().await;
    while let Some(result) = join_set.join_next().await {
        result.expect("Registration task should complete successfully");
    }
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, num_exporters);
    let remaining = exporters.split_off(num_exporters / 2);
    drop(exporters);
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, remaining.len());
    drop(remaining);
    assert_eq!(CLIENT_SLICEZ.exporter_count_for_test().await, 0);
}
