use std::sync::{Arc, Mutex};
use std::time::Duration;

use tonic::transport::Uri;
use caching_rust_util::watch_cell::WatchCell;
use dicer_rust_client::{ClerkMetrics, ResourceRouter};
use dicer_rust_common::{
    Assignment,
    ClerkAssignmentCellValue,
    Generation,
    Incarnation,
    UnixTimeVersion,
};
use dicer_rust_external_types::target::new_app_target;
use dicer_rust_external_types::{HighSliceKey, ResourceAddress, SliceKey};
use dicer_rust_friend::Squid;
use dicer_rust_testing::data_helpers::test_squid;
use dicer_rust_testing::test_slice_utils::identity;
use raf_metrics_testing::{get_counter_value, get_histogram_sum};

#[test]
fn test_get_stub_for_key_no_assignment() {
    // Test plan: verify that the resource router returns `None` if no assignment is present. Also
    // verify that get_all_stubs_for_key returns empty and that neither lookup calls the factory.
    let cell: WatchCell<ClerkAssignmentCellValue> =
        WatchCell::new(ClerkAssignmentCellValue::default());

    let factory_calls: Arc<Mutex<usize>> = Arc::new(Mutex::new(0));
    let factory_calls_clone: Arc<Mutex<usize>> = Arc::clone(&factory_calls);

    let router = ResourceRouter::new(
        cell.watcher().clone(),
        Box::new(move |addr: &ResourceAddress| {
            *factory_calls_clone
                .lock()
                .expect("factory_calls lock poisoned") += 1;
            Ok(addr.uri().clone())
        }),
        Duration::from_mins(1),
    );

    // No assignment yet, should return Ok(None), and the factory is never called.
    assert!(router.get_stub_for_key(&SliceKey::MIN).unwrap().is_none());
    assert!(router
        .get_all_stubs_for_key(&SliceKey::MIN)
        .unwrap()
        .is_empty());
    assert_eq!(*factory_calls.lock().expect("factory_calls lock poisoned"), 0);
}

#[test]
fn test_get_stub_for_key_errors_when_factory_fails() {
    // Test plan: Verify that get_stub_for_key, get_all_stubs_for_key, and retry-aware lookups
    // return an error when the factory fails. Retry-aware lookups must record the counter and
    // histogram, matching Scala's recording before stub creation.
    let cell: WatchCell<ClerkAssignmentCellValue> =
        WatchCell::new(ClerkAssignmentCellValue::default());

    // Create a test assignment.
    let squid0: Arc<Squid> = Arc::new(test_squid(0));
    let incarnation = Incarnation::new(2).unwrap();
    let generation = Generation::new(incarnation, UnixTimeVersion::from_unix_millis(100).unwrap());
    let assignment: Assignment = Assignment::builder(/*is_frozen=*/ false, generation)
        .unwrap()
        .add_slice_assignment(
            SliceKey::MIN,
            HighSliceKey::Infinity,
            &[squid0],
            generation,
            /*primary_rate_load_opt=*/ None,
            /*subslice_annotations_by_resource=*/ Default::default(),
        )
        .unwrap()
        .build()
        .unwrap();

    cell.set(ClerkAssignmentCellValue::new(assignment));

    let router: ResourceRouter<Uri> = ResourceRouter::new(
        cell.watcher().clone(),
        Box::new(move |_addr: &ResourceAddress| Err(anyhow::anyhow!("Factory failed"))),
        Duration::from_mins(1),
    );

    let result = router.get_stub_for_key(&SliceKey::MIN);
    assert!(result.is_err());
    assert!(result.unwrap_err().to_string().contains("Factory failed"));

    let result = router.get_all_stubs_for_key(&SliceKey::MIN);
    assert!(result.unwrap_err().to_string().contains("Factory failed"));

    let target = new_app_target("retry-factory-failure-test", "instance-id").unwrap();
    let metrics = ClerkMetrics::new(&target, "clerk");
    let result = router.get_next_stub_for_key(&SliceKey::MIN, None, &metrics);
    assert!(result.unwrap_err().to_string().contains("Factory failed"));

    let labels = [
        ("targetCluster", ""),
        ("targetName", target.name()),
        ("targetInstanceId", "instance-id"),
        ("factoryContext", "clerk"),
    ];
    let counter_labels = [&labels[..], &[("resourceType", "assigned")]].concat();
    assert_eq!(
        get_counter_value("dicer_clerk_getnextstubforkey_call_count_total", &counter_labels),
        Some(1),
    );
    assert_eq!(
        get_histogram_sum("dicer_clerk_getnextstubforkey_picked_resource_count_histogram", &labels,),
        Some(1.0),
    );
}

#[test]
fn test_get_stub_for_key_with_assignment() {
    // Test plan: verify that the resource router returns the correct stub for a key based on the
    // assignment. Verify that get_stub_for_key and get_all_stubs_for_key share the stub cache.
    let cell: WatchCell<ClerkAssignmentCellValue> =
        WatchCell::new(ClerkAssignmentCellValue::default());

    // Create a test assignment.
    let squid0: Arc<Squid> = Arc::new(test_squid(0));
    let squid1: Arc<Squid> = Arc::new(test_squid(1));
    let incarnation = Incarnation::new(2).unwrap();
    let generation = Generation::new(incarnation, UnixTimeVersion::from_unix_millis(100).unwrap());

    let assignment: Assignment = Assignment::builder(/*is_frozen=*/ false, generation)
        .unwrap()
        .add_slice_assignment(
            SliceKey::MIN,
            identity("middle").into_high_key(),
            std::slice::from_ref(&squid0),
            generation,
            /*primary_rate_load_opt=*/ None,
            /*subslice_annotations_by_resource=*/ Default::default(),
        )
        .unwrap()
        .add_slice_assignment(
            identity("middle"),
            HighSliceKey::Infinity,
            std::slice::from_ref(&squid1),
            generation,
            /*primary_rate_load_opt=*/ None,
            /*subslice_annotations_by_resource=*/ Default::default(),
        )
        .unwrap()
        .build()
        .unwrap();

    cell.set(ClerkAssignmentCellValue::new(assignment));

    let factory_calls: Arc<Mutex<usize>> = Arc::new(Mutex::new(0));
    let factory_calls_clone: Arc<Mutex<usize>> = Arc::clone(&factory_calls);
    let router = ResourceRouter::new(
        cell.watcher().clone(),
        Box::new(move |addr: &ResourceAddress| {
            *factory_calls_clone
                .lock()
                .expect("factory_calls lock poisoned") += 1;
            Ok(addr.uri().clone())
        }),
        Duration::from_mins(1),
    );

    // Look up a key in the first range - should get squid0's URI.
    let stub = router.get_stub_for_key(&SliceKey::MIN).unwrap();
    assert!(stub.is_some());
    assert_eq!(&stub.unwrap(), squid0.resource_address().uri());
    // Verify that the factory was called exactly once.
    assert_eq!(*factory_calls.lock().expect("factory_calls lock poisoned"), 1);

    // Look up the same key again, verify that the factory was not called again.
    let stub = router.get_stub_for_key(&SliceKey::MIN).unwrap();
    assert!(stub.is_some());
    assert_eq!(*factory_calls.lock().expect("factory_calls lock poisoned"), 1); // No new factory call.

    // Look up a key in the second range, should get squid1's URI, and the factory was
    // called exactly once.
    let stub = router.get_stub_for_key(&identity("zzz")).unwrap();
    assert!(stub.is_some());
    assert_eq!(&stub.unwrap(), squid1.resource_address().uri());
    assert_eq!(*factory_calls.lock().expect("factory_calls lock poisoned"), 2);

    assert_eq!(
        router.get_all_stubs_for_key(&SliceKey::MIN).unwrap(),
        vec![squid0.resource_address().uri().clone()],
    );
    assert_eq!(
        router.get_all_stubs_for_key(&identity("middle")).unwrap(),
        vec![squid1.resource_address().uri().clone()],
    );
    assert_eq!(*factory_calls.lock().expect("factory_calls lock poisoned"), 2);
}

#[test]
fn test_get_stub_for_key_with_multiple_resources() {
    // Test plan: verify that the resource router returns a stub for a random resource when
    // multiple resources are assigned to the same key. Note that this test just verifies that
    // after 10000 calls, it does not always return the stub for the same resource. For uniform
    // distribution, see the "Randomly and uniformly get resources from multiple Slice replicas"
    // test in ClerkSuiteBase.scala.
    // Verify that get_all_stubs_for_key returns every replica without duplicates or unrelated
    // resources.
    let cell: WatchCell<ClerkAssignmentCellValue> =
        WatchCell::new(ClerkAssignmentCellValue::default());

    // Setup: create a test assignment with multiple resources assigned to the same slice.
    let squid0: Arc<Squid> = Arc::new(test_squid(0));
    let squid1: Arc<Squid> = Arc::new(test_squid(1));
    let squid2: Arc<Squid> = Arc::new(test_squid(2));
    let resources: Vec<Arc<Squid>> = vec![Arc::clone(&squid0), Arc::clone(&squid1)];
    let incarnation = Incarnation::new(2).unwrap();
    let generation = Generation::new(incarnation, UnixTimeVersion::from_unix_millis(100).unwrap());

    let assignment: Assignment = Assignment::builder(/*is_frozen=*/ false, generation)
        .unwrap()
        .add_slice_assignment(
            SliceKey::MIN,
            identity("middle").into_high_key(),
            &resources,
            generation,
            /*primary_rate_load_opt=*/ None,
            /*subslice_annotations_by_resource=*/ Default::default(),
        )
        .unwrap()
        .add_slice_assignment(
            identity("middle"),
            HighSliceKey::Infinity,
            &[squid2],
            generation,
            /*primary_rate_load_opt=*/ None,
            /*subslice_annotations_by_resource=*/ Default::default(),
        )
        .unwrap()
        .build()
        .unwrap();

    cell.set(ClerkAssignmentCellValue::new(assignment));

    let router = ResourceRouter::new(
        cell.watcher().clone(),
        Box::new(|addr: &ResourceAddress| Ok(addr.uri().clone())),
        Duration::from_mins(1),
    );

    let stubs: Vec<Uri> = router.get_all_stubs_for_key(&SliceKey::MIN).unwrap();
    assert_eq!(stubs.len(), resources.len());
    for squid in &resources {
        assert!(stubs.contains(squid.resource_address().uri()));
    }

    // Verify: call get_stub_for_key 10000 times and count how many times each resource is chosen.
    let mut counts: [usize; 2] = [0, 0];
    for _ in 0..10000 {
        let stub: Uri = router.get_stub_for_key(&SliceKey::MIN).unwrap().unwrap();
        if &stub == squid0.resource_address().uri() {
            counts[0] += 1;
        } else if &stub == squid1.resource_address().uri() {
            counts[1] += 1;
        } else {
            panic!("Unexpected stub: {stub}"); // Should never return squid2's URI or other stubs.
        }
    }

    // Verify that all resources were chosen at least once. The chances of failing this test is
    // 1/2^10000, which is extremely low.
    assert!(counts[0] > 0, "Resource 0 was never chosen");
    assert!(counts[1] > 0, "Resource 1 was never chosen");
}
