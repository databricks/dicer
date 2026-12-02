use std::sync::Arc;
use std::thread;
use std::time::Duration;

use static_assertions::{assert_impl_all, assert_not_impl_any};
use caching_rust_util::watch_cell::{Ref, Versioned, WatchCell, WatchCellError};

/// A versioned value.
#[derive(Debug, Clone, PartialEq, Eq)]
struct VersionedValue {
    version: u64,
    value: String,
}

impl VersionedValue {
    fn new(version: u64, value: impl Into<String>) -> Self {
        Self {
            version,
            value: value.into(),
        }
    }
}

impl Versioned for VersionedValue {
    type Version = u64;

    fn version(&self) -> Self::Version {
        self.version
    }
}

#[test]
fn initial_value() {
    // Test plan: verify that the initial value is returned by `get`.
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(42, "init value"));
    assert_eq!(cell_ref.version(), 42);
}

#[test]
fn set() {
    // Test plan: verify that values specified with increasing version numbers
    // via `set` are returned by `get`.
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    assert!(cell.set(VersionedValue::new(100, "new value")));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(100, "new value"));
    assert_eq!(cell_ref.version(), 100);

    // Overwrite the initial value.
    assert!(cell.set(VersionedValue::new(200, "newer value")));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(200, "newer value"));
    assert_eq!(cell_ref.version(), 200);
}

#[test]
fn set_older_version_does_not_overwrite() {
    // Test plan: verify that setting a value with an older version
    // does not overwrite the current value.
    let cell = WatchCell::new(VersionedValue::new(100, "version 100 value"));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(100, "version 100 value"));
    assert_eq!(cell_ref.version(), 100);

    // Try to set a value with an older version (50 < 100).
    assert!(!cell.set(VersionedValue::new(50, "version 50 value")));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(100, "version 100 value"));
    assert_eq!(cell_ref.version(), 100);
}

#[test]
fn set_same_version_does_not_overwrite() {
    // Test plan: verify that setting a value with the same version
    // does not overwrite the current value.
    let cell = WatchCell::new(VersionedValue::new(100, "original value"));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(100, "original value"));
    assert_eq!(cell_ref.version(), 100);

    // Try to set a different value with the same version.
    // The set operation should return false indicating it didn't update.
    assert!(!cell.set(VersionedValue::new(100, "new value with same version")));

    // The cell should still have the original value.
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(100, "original value"));
    assert_eq!(cell_ref.version(), 100);

    // Now set a value with a newer version, which should work.
    assert!(cell.set(VersionedValue::new(101, "newer version value")));
    let cell_ref: Ref<VersionedValue> = cell.get();
    assert_eq!(*cell_ref, VersionedValue::new(101, "newer version value"));
    assert_eq!(cell_ref.version(), 101);
}

#[tokio::test]
async fn broadcast() {
    // Test plan: verify that multiple clones of the cell can observe the same
    // value.
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    let cell_clone = cell.clone();

    // Should see initial value.
    assert_eq!(*cell.get(), VersionedValue::new(42, "init value"));
    assert_eq!(*cell_clone.get(), VersionedValue::new(42, "init value"));

    // Update the value. Both cells should see the new value.
    assert!(cell.set(VersionedValue::new(100, "new value")));

    // Use on_changed_since to wait for changes.
    cell.changed_since(42).await;
    cell_clone.changed_since(42).await;

    let updated = cell.get();
    let updated_clone = cell_clone.get();

    assert_eq!(*updated, VersionedValue::new(100, "new value"));
    assert_eq!(*updated_clone, VersionedValue::new(100, "new value"));
}

#[test]
fn drop_cell() {
    // Test plan: verify that a watch cell can be dropped and that clones can
    // still observe the latest value.
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    let cell_clone = cell.clone();
    drop(cell);
    assert_eq!(*cell_clone.get(), VersionedValue::new(42, "init value"));
}

#[tokio::test]
async fn on_changed_since_returns_latest_value() {
    // Test plan: verify that `on_changed_since()` waits for the latest value.
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    assert_eq!(*cell.get(), VersionedValue::new(42, "init value"));

    assert!(cell.set(VersionedValue::new(100, "new value")));

    // Wait for change
    cell.changed_since(42).await;
    let updated = cell.get();
    assert_eq!(*updated, VersionedValue::new(100, "new value"));
}

#[tokio::test]
async fn on_changed_since_version_check() {
    // Test plan: verify that `on_changed_since()` properly checks versions
    let cell = WatchCell::new(VersionedValue::new(42, "init value"));
    assert_eq!(*cell.get(), VersionedValue::new(42, "init value"));

    // Set a new value with a higher version.
    assert!(cell.set(VersionedValue::new(100, "new value")));

    // Wait for changes since version 42.
    cell.changed_since(42).await;
    let updated1 = cell.get();
    assert_eq!(*updated1, VersionedValue::new(100, "new value"));

    // Set another value with an even higher version.
    assert!(cell.set(VersionedValue::new(200, "newest value")));

    // Wait for changes since version 100.
    cell.changed_since(100).await;
    let updated2 = cell.get();
    assert_eq!(*updated2, VersionedValue::new(200, "newest value"));

    // This should immediately return since 50 < 200.
    cell.changed_since(50).await;
    let updated3 = cell.get();
    assert_eq!(*updated3, VersionedValue::new(200, "newest value"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn multi_threaded() {
    // Test plan: verify that multiple tasks can observe the same cell. In this
    // test, we use a payload type that is not `Copy` or `Clone` to validate
    // that the `WatchCell` implementation does not require these traits.
    #[derive(Debug)]
    struct NonCopyClone {
        value: i32,
    }

    impl Versioned for NonCopyClone {
        type Version = i64;

        fn version(&self) -> Self::Version {
            self.value as i64
        }
    }

    let cell = WatchCell::new(NonCopyClone { value: 0 });

    // Spawn a task that will set the value repeatedly.
    let cell_clone = cell.clone();
    let set_task = tokio::spawn(async move {
        for i in 1..=10 {
            // We expect all sets to succeed since versions are monotonically
            // increasing
            assert!(cell_clone.set(NonCopyClone { value: i }));
            tokio::time::sleep(std::time::Duration::from_millis(1)).await;
        }
    });

    // Spawn tasks that will observe the values.
    let mut observe_tasks = Vec::new();
    for _ in 0..10 {
        let observe_cell = cell.clone();
        observe_tasks.push(tokio::spawn(async move {
            // We do not expect to see every value, but we do expect to see
            // values with monotonically increasing versions, and eventually
            // reach the final value.
            let mut current_version = 0;
            let mut value = observe_cell.get().value;

            while value < 10 {
                observe_cell.changed_since(current_version).await;
                let ref_val = observe_cell.get();
                let next_version = ref_val.version();
                let next_value = ref_val.value;

                // With the new versioned API, we only assert that versions
                // increase which guarantees the value should match the version
                assert!(next_version > current_version);

                current_version = next_version;
                value = next_value;
            }
        }));
    }

    // Join the tasks.
    for task in observe_tasks {
        task.await.unwrap();
    }
    set_task.await.unwrap();
}

#[tokio::test]
async fn cell_can_be_dropped_while_waiting() {
    // Test plan: verify that the cell can be dropped while a future is waiting,
    // and the future completes successfully when the version was already updated.
    let cell = WatchCell::new(VersionedValue::new(1, "initial"));

    // Update the value
    cell.set(VersionedValue::new(2, "updated"));

    // Create a future that waits for a change
    let watcher = cell.watcher().clone();
    let wait_future = watcher.changed_since(1);

    // Drop the cell (and thus the sender)
    drop(cell);

    // The future should still complete because version 2 > 1
    wait_future.await.unwrap();
}

#[tokio::test]
async fn cell_dropped_while_pending() {
    // Test plan: verify that when the cell is dropped while a future is
    // waiting for a version that doesn't exist yet, the future completes
    // immediately.
    let cell = WatchCell::new(VersionedValue::new(1, "initial"));

    // Create a future that waits for a version that doesn't exist yet
    let watcher = cell.watcher().clone();
    let wait_future = watcher.changed_since(5);

    // Drop the cell - no version 6 will ever arrive
    drop(cell);

    // The future should complete immediately when cell is dropped with
    // a `WatchCellError::CellDropped` error.
    assert_eq!(wait_future.await.unwrap_err(), WatchCellError::CellDropped);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn set_racing_with_changed_since_does_not_lose_wakeup() {
    // Test plan: race a `set` against a `changed_since` call that is about to
    // park. Repeat many times on fresh versions. Each waiter must return
    // within the timeout, so a lost wake-up fails the test.
    for known_version in 0..500u64 {
        let cell = WatchCell::new(VersionedValue::new(known_version, "initial"));
        let waiter_cell = cell.clone();
        let waiter = tokio::spawn(async move {
            waiter_cell.changed_since(known_version).await;
        });
        let setter_cell = cell.clone();
        let setter = tokio::spawn(async move {
            assert!(setter_cell.set(VersionedValue::new(known_version + 1, "next")));
        });

        tokio::time::timeout(Duration::from_secs(5), waiter)
            .await
            .expect("changed_since did not return after set")
            .unwrap();
        setter.await.unwrap();
        assert_eq!(cell.get().version(), known_version + 1);
    }
}

#[test]
fn concurrent_sets_keep_highest_version() {
    // Test plan: run several threads that each call `set` with interleaved
    // increasing versions. The final value must have the highest version. A
    // check-then-store without mutual exclusion can lose a newer value.
    const THREADS: u64 = 4;
    const SETS_PER_THREAD: u64 = 2000;
    let cell = WatchCell::new(VersionedValue::new(0, "initial"));

    let handles: Vec<thread::JoinHandle<()>> = (0..THREADS)
        .map(|thread_index| {
            let cell = cell.clone();
            thread::spawn(move || {
                for step in 0..SETS_PER_THREAD {
                    let version = step * THREADS + thread_index + 1;
                    cell.set(VersionedValue::new(version, "value"));
                }
            })
        })
        .collect();
    for handle in handles {
        handle.join().unwrap();
    }

    let last_version = (SETS_PER_THREAD - 1) * THREADS + THREADS;
    assert_eq!(cell.get().version(), last_version);
}

#[test]
fn readers_never_observe_older_version() {
    // Test plan: run one writer that sets increasing versions while a reader
    // calls `get` in a loop. Versions seen by the reader must never decrease.
    const SETS: u64 = 5000;
    let cell = WatchCell::new(VersionedValue::new(0, "initial"));

    let reader_cell = cell.clone();
    let reader = thread::spawn(move || {
        let mut last_seen: u64 = 0;
        while last_seen < SETS {
            let version = reader_cell.get().version();
            assert!(version >= last_seen, "version went from {last_seen} to {version}");
            last_seen = version;
        }
    });

    for version in 1..=SETS {
        assert!(cell.set(VersionedValue::new(version, "value")));
    }
    reader.join().unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn drop_racing_with_changed_since_wakes_waiter() {
    // Test plan: park a waiter on a version that is never set, then drop the
    // last cell handle. The waiter must return `CellDropped` within the
    // timeout. Repeat to exercise the drop racing with the park.
    for _ in 0..200 {
        let cell = WatchCell::new(VersionedValue::new(1, "initial"));
        let watcher = cell.watcher().clone();
        let waiter = tokio::spawn(async move { watcher.changed_since(5).await });
        drop(cell);

        let result = tokio::time::timeout(Duration::from_secs(5), waiter)
            .await
            .expect("changed_since did not return after the cell was dropped")
            .unwrap();
        assert_eq!(result.unwrap_err(), WatchCellError::CellDropped);
    }
}

#[test]
fn get_sees_latest_value() {
    // Test plan: verify that `get` returns a guard for the current value
    // through both the cell and a watcher, before and after a `set`.
    let cell = WatchCell::new(VersionedValue::new(1, "initial"));
    assert_eq!(cell.get().version(), 1);
    assert!(cell.set(VersionedValue::new(2, "next")));
    let watcher = cell.watcher().clone();
    assert_eq!(watcher.get().value, "next");
    assert_eq!(cell.get().version(), 2);
}

#[test]
fn ref_is_not_send_and_clone_keeps_value_after_set() {
    // Test plan: check at compile time that `Ref` is not `Send` but is `Sync`.
    // Then clone a `Ref` before a newer `set`. The clone must keep the old
    // value, and a new `get` must see the new one.
    assert_not_impl_any!(Ref<VersionedValue>: Send);
    assert_impl_all!(Ref<VersionedValue>: Sync);

    let cell = WatchCell::new(VersionedValue::new(1, "initial"));
    let original: Ref<VersionedValue> = cell.get();
    let cloned: Ref<VersionedValue> = original.clone();
    assert!(cell.set(VersionedValue::new(2, "next")));
    assert_eq!(cloned.version(), 1);
    assert_eq!(original.version(), 1);
    assert_eq!(cell.get().version(), 2);
}

#[test]
fn into_arc_value_survives_later_sets() {
    // Test plan: convert a `Ref` into an owned `Arc` for the first value. Then
    // call `set` several times and drop intermediate values. The owned `Arc`
    // must still hold the first value and version. A new `get` must return
    // the latest value.
    let cell = WatchCell::new(VersionedValue::new(1, "first"));
    let owned: Arc<VersionedValue> = cell.get().into_arc();
    for version in 2..=5 {
        assert!(cell.set(VersionedValue::new(version, "later")));
        assert_eq!(cell.get().version(), version);
    }
    assert_eq!(owned.version, 1);
    assert_eq!(owned.value, "first");
    assert_eq!(cell.get().version(), 5);
}

#[test]
fn many_live_refs_on_one_thread_stay_correct() {
    // Test plan: hold 64 live `Ref`s on one thread, more than arc-swap's 8
    // fast debt slots per thread, so later `get` calls take arc-swap's
    // fallback path. Also keep 64 owned `Arc`s from `into_arc`. After a newer
    // `set`, every `Ref` and `Arc` must keep its snapshot, and a new `get`
    // must return the latest value. The test does not check which path a
    // `get` took, because arc-swap does not expose it.
    const LIVE_REFS: u64 = 64;
    let cell = WatchCell::new(VersionedValue::new(0, "initial"));
    let refs: Vec<Ref<VersionedValue>> = (0..LIVE_REFS).map(|_| cell.get()).collect();
    let owned: Vec<Arc<VersionedValue>> = (0..LIVE_REFS).map(|_| cell.get().into_arc()).collect();

    assert!(cell.set(VersionedValue::new(1, "newer")));
    for held in &refs {
        assert_eq!(held.version(), 0);
    }
    for held in &owned {
        assert_eq!(held.version(), 0);
    }
    assert_eq!(cell.get().version(), 1);
}

#[test]
fn compute_concurrent_increments_lose_no_updates() {
    // Test plan: run several threads that each increment a counter with
    // `compute`. Each increment reads the current version and stores the next
    // one. The final version must equal the total number of increments.
    const THREADS: usize = 8;
    const INCREMENTS_PER_THREAD: u64 = 1000;
    let cell = WatchCell::new(VersionedValue::new(0, "counter"));

    let handles: Vec<thread::JoinHandle<()>> = (0..THREADS)
        .map(|_| {
            let cell = cell.clone();
            thread::spawn(move || {
                for _ in 0..INCREMENTS_PER_THREAD {
                    cell.compute(|current| {
                        let next = VersionedValue::new(current.version() + 1, "counter");
                        (Some(next), ())
                    });
                }
            })
        })
        .collect();
    for handle in handles {
        handle.join().unwrap();
    }

    assert_eq!(cell.get().version(), THREADS as u64 * INCREMENTS_PER_THREAD);
}

#[tokio::test]
async fn compute_returning_none_does_not_wake_waiter() {
    // Test plan: park a waiter on the current version. Call `compute` with a
    // `None` replacement. The waiter must stay pending. Then store a newer
    // value with `compute` and check that the waiter returns.
    let cell = WatchCell::new(VersionedValue::new(1, "initial"));
    let watcher = cell.watcher().clone();
    let mut waiter = Box::pin(async move { watcher.changed_since(1).await });

    let result: u32 = cell.compute(|_| (None, 7));
    assert_eq!(result, 7);
    assert!(
        tokio::time::timeout(Duration::from_millis(100), waiter.as_mut())
            .await
            .is_err(),
        "changed_since returned after a compute that kept the value"
    );

    cell.compute(|current| (Some(VersionedValue::new(current.version() + 1, "next")), ()));
    tokio::time::timeout(Duration::from_secs(5), waiter)
        .await
        .expect("changed_since did not return after a stored value")
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn compute_racing_with_changed_since_wakes_waiter() {
    // Test plan: race a `compute` that stores a newer version against a
    // `changed_since` call that is about to park. Repeat on fresh cells. Each
    // waiter must return within the timeout, so a lost wake-up fails the test.
    for known_version in 0..500u64 {
        let cell = WatchCell::new(VersionedValue::new(known_version, "initial"));
        let waiter_cell = cell.clone();
        let waiter = tokio::spawn(async move {
            waiter_cell.changed_since(known_version).await;
        });
        let computer_cell = cell.clone();
        let computer = tokio::spawn(async move {
            computer_cell.compute(|_| (Some(VersionedValue::new(known_version + 1, "next")), ()));
        });

        tokio::time::timeout(Duration::from_secs(5), waiter)
            .await
            .expect("changed_since did not return after compute")
            .unwrap();
        computer.await.unwrap();
        assert_eq!(cell.get().version(), known_version + 1);
    }
}

#[cfg(debug_assertions)]
#[test]
#[should_panic(expected = "compute replacement version must be newer")]
fn compute_non_newer_replacement_asserts_in_debug() {
    // Test plan: call `compute` with a replacement whose version equals the
    // current version. Debug builds must assert, which is how a caller bug
    // surfaces in tests. Release builds drop the replacement silently.
    let cell = WatchCell::new(VersionedValue::new(5, "initial"));
    cell.compute(|_| (Some(VersionedValue::new(5, "same version")), ()));
}
