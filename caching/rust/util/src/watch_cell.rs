use std::fmt;
use std::marker::PhantomData;
use std::ops::Deref;
use std::sync::{Arc, MutexGuard};

use arc_swap::{ArcSwap, Guard};
use tokio::sync::watch;

/// A cell storing a versioned value of type `Value`.
///
/// Writers can call `set()` to update the value, and observers can either call
/// `get()` to access the latest value, or, if they want to be notified when the
/// value changes, they can use `changed_since()` with the last known version
/// to wait until the cell contains a value with a newer version.
///
/// Note that observers are guaranteed to learn about the latest value of the
/// cell but must not assume they will observe every intermediate value, because
/// multiple changes may occur between successive observations.
///
/// # Examples
///
/// ```
/// use caching_rust_util::watch_cell::{Versioned, WatchCell};
///
/// #[derive(Debug, Clone, PartialEq, Eq)]
/// struct VersionedString {
///     version: u64,
///     value: String,
/// }
///
/// impl Versioned for VersionedString {
///     type Version = u64;
///
///     fn version(&self) -> Self::Version {
///         self.version
///     }
/// }
///
/// #[tokio::main]
/// async fn main() {
///     let cell = WatchCell::new(VersionedString {
///         version: 1,
///         value: "initial value".to_string(),
///     });
///     assert_eq!(cell.get().value, "initial value");
///     assert_eq!(cell.get().version, 1);
///     
///     // Set a new value with higher version.
///     cell.set(VersionedString {
///         version: 2,
///         value: "new value".to_string(),
///     });
///     
///     // Set yet another value with even higher version.
///     cell.set(VersionedString {
///         version: 3,
///         value: "newer value".to_string(),
///     });
///     
///     // Wait for a version higher than 1.
///     cell.changed_since(1).await;
///     let updated = cell.get();
///     
///     // We'll get the latest value, skipping the intermediate version 2.
///     assert_eq!(updated.value, "newer value");
///     assert_eq!(updated.version, 3); // latest version
/// }
/// ```
///
/// # Remarks
///
/// This implementation wraps the `tokio::sync::watch` crate to reduce surface
/// and complexity:
///
/// - `get()` does not take a lock. A `Ref` does not hold a lock on the
///   channel, as Tokio's `watch::Ref` does. This avoids potential deadlocks.
/// - A `watch` channel carries only a change signal for `changed_since()`.
///   Its value is `()`, so waiters never hold a reference to the value.
/// - The versioning system ensures that observers can efficiently request
///   only values newer than what they've already seen, avoiding redundant
///   notifications. In addition, the contract is relative to the version of the
///   value, not the time it was set, resulting in cleaner semantics and greater
///   resilience to timing issues in applications.
pub struct WatchCell<Value: Versioned> {
    // Dropping the last sender closes the channel, which ends every pending
    // `changed_since()` call once it has seen the latest value.
    notifier: watch::Sender<()>,
    watcher: Watcher<Value>,
}

/// A trait for types that have monotonically increasing versions.
pub trait Versioned: Send + Sync + 'static {
    /// The type of the version.
    type Version: Copy + Ord + Send;

    /// Returns the version of the value.
    fn version(&self) -> Self::Version;
}

impl<Value: Versioned> WatchCell<Value> {
    /// Creates a new `WatchCell` with the specified initial value.
    pub fn new(initial_value: Value) -> Self {
        let (notifier, receiver) = watch::channel(());
        let current: Arc<ArcSwap<Value>> = Arc::new(ArcSwap::from_pointee(initial_value));
        let watcher = Watcher { current, receiver };
        Self { notifier, watcher }
    }

    /// Stores the given value in the cell if the provided version is greater
    /// than the current version. This is a non-blocking call which will not
    /// wait for receivers to observe the change.
    ///
    /// Returns true if the value was updated (i.e., if the supplied value's
    /// version was greater than the current version), or false otherwise.
    pub fn set(&self, value: Value) -> bool {
        // The check and the store run under the notifier's write lock. This
        // keeps two concurrent `set` calls from both passing the check.
        self.notifier.send_if_modified(move |_: &mut ()| {
            let current: &Arc<ArcSwap<Value>> = &self.watcher.current;
            if current.load().version() < value.version() {
                current.store(Arc::new(value));
                true
            } else {
                false
            }
        })
    }

    /// See [`Watcher::get`]. Hold the returned `Ref` briefly. Use
    /// [`Ref::into_arc`] to keep the value for longer.
    pub fn get(&self) -> Ref<Value> {
        self.watcher.get()
    }

    /// Atomically replaces the value based on its current contents.
    ///
    /// `f` receives the current value. It returns `(Some(new_value), result)`
    /// to store `new_value`, or `(None, result)` to keep the current value.
    /// `compute` returns `result`. Callers that need to know whether the value
    /// was stored can return that fact in `result`.
    ///
    /// To avoid race conditions, use `compute()` rather than `get()` followed
    /// by `set()`.
    ///
    /// A replacement is stored only if its version is greater than the current
    /// version, as with `set`. A replacement with a version that is not newer
    /// is dropped. That is a caller bug, so debug builds assert. Release builds
    /// drop it silently. Watchers are woken only when a replacement is stored.
    ///
    /// `f` runs while the write lock is held. It must not block. It must not
    /// call `set` or `compute` on this cell, because either call waits for
    /// the same lock and deadlocks.
    pub fn compute<R>(&self, f: impl FnOnce(&Value) -> (Option<Value>, R)) -> R {
        let mut output: Option<R> = None;
        self.notifier.send_if_modified(|_: &mut ()| {
            let (replacement, result) = {
                let current = self.watcher.current.load();
                f(&current)
            };
            output = Some(result);
            let Some(value) = replacement else {
                return false;
            };
            let is_newer = self.watcher.current.load().version() < value.version();
            debug_assert!(
                is_newer,
                "compute replacement version must be newer than the current version"
            );
            if !is_newer {
                return false;
            }
            self.watcher.current.store(Arc::new(value));
            true
        });
        // If the closure panics (in `f` or in the debug assertion),
        // `send_if_modified` releases the lock without poisoning it, wakes no
        // watchers, and re-raises the panic. The store comes last, so the cell
        // keeps its value. This line runs only when the closure returns, so
        // `output` is set.
        output.expect("the send_if_modified closure always runs")
    }

    /// See [`Watcher::changed_since`]. Does not return an error because the
    /// cell cannot be dropped while the future is being awaited.
    pub async fn changed_since(&self, known_version: Value::Version) {
        self.watcher
            .changed_since(known_version)
            .await
            .expect("the cell has been dropped?");
    }

    /// Returns a reference to a watcher for the cell.
    pub fn watcher(&self) -> &Watcher<Value> {
        &self.watcher
    }
}

/// A watcher for a `WatchCell` that can be used to wait for changes to the
/// cell.
pub struct Watcher<Value: Versioned> {
    /// The latest stored value. The cell and all of its clones and watchers
    /// share it. Only `WatchCell::set` stores a value, while it holds the
    /// notifier's write lock.
    // Readers load the value without a lock. Each load takes a thread-local
    // debt slot, which `Ref` keeps until it is dropped (see `Ref::guard`).
    current: Arc<ArcSwap<Value>>,
    receiver: watch::Receiver<()>,
}

impl<Value: Versioned> Watcher<Value> {
    /// Returns a `Ref` to the current value stored in the cell.
    ///
    /// This is a non-blocking call (returns immediately). Hold the returned
    /// `Ref` briefly. See [`Ref`] for details and [`Ref::into_arc`] for
    /// keeping the value.
    pub fn get(&self) -> Ref<Value> {
        Ref {
            guard: self.current.load(),
            _not_send: PhantomData,
        }
    }

    /// Waits for a value with a version greater than the given `known_version`
    /// to become available.
    ///
    /// If a value with a greater version is already available, this method
    /// returns immediately. Otherwise, it waits for the cell to be updated with
    /// a value that has a greater version.
    ///
    /// The watch cell may be dropped while the future is being awaited, in
    /// which case the future will complete immediately with a
    /// `WatchCellError::CellDropped` error.
    pub async fn changed_since(&self, known_version: Value::Version) -> Result<(), WatchCellError> {
        // Clone the receiver to avoid changing the version of the original
        // receiver (which happens when we call `borrow_and_update` or
        // `changed`).
        let mut receiver = self.receiver.clone();
        loop {
            // Mark the current notification as seen before reading the value.
            // A `set` that stores a value after this point also sends a
            // notification, so `changed` returns and the loop reads it. A
            // `set` that ran earlier stored its value before the mark, so the
            // read below sees it. Either way no wake-up is lost.
            receiver.mark_unchanged();
            if self.current.load().version() > known_version {
                return Ok(());
            }
            if receiver.changed().await.is_err() {
                // The sender (i.e., the cell) has been dropped, so we exit the loop.
                return Err(WatchCellError::CellDropped);
            }
        }
    }
}

// Manually implemented since `Value` may not implement `Clone`.
impl<Value: Versioned> Clone for Watcher<Value> {
    fn clone(&self) -> Self {
        Self {
            current: Arc::clone(&self.current),
            receiver: self.receiver.clone(),
        }
    }
}

/// An error that can occur when waiting for a value to change in a `WatchCell`
/// using [`Watcher::changed_since`].
#[derive(Debug, PartialEq, Eq, Hash)]
pub enum WatchCellError {
    CellDropped,
}

impl fmt::Display for WatchCellError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            WatchCellError::CellDropped => write!(f, "The cell has been dropped"),
        }
    }
}

/// Implemented rather than derived because `Value` may not implement `Clone`.
impl<Value: Versioned> Clone for WatchCell<Value> {
    fn clone(&self) -> Self {
        Self {
            notifier: self.notifier.clone(),
            watcher: self.watcher.clone(),
        }
    }
}

/// A reference to the value that was current when it was created. Returned by
/// `WatchCell::get()` and `Watcher::get()`.
///
/// Creating and dropping a `Ref` does not change the reference count of the
/// value, so concurrent readers do not contend on one counter.
///
/// Hold a `Ref` briefly. A long-lived `Ref` can slow other reads on the same
/// thread. To keep the value longer, call [`Ref::into_arc`] and store the
/// `Arc`. Do not hold a `Ref` across an `.await` point.
///
/// A `Ref` is not `Send`. A future that holds a `Ref` across an `.await` is
/// therefore not `Send` either, so `tokio::spawn` on a multi-threaded runtime
/// rejects it at compile time. A single-threaded runtime does not require
/// `Send`, so there the rule above is not checked.
///
/// The `Ref` implements `Deref` to allow direct access to the underlying value
/// and provides a `version()` method to access the associated version.
pub struct Ref<Value: Versioned> {
    // The guard occupies a thread-local debt slot until it is dropped. Every
    // `ArcSwap` in the process shares the slots of a thread. When a thread has
    // no free slot, loads on it fall back to a slower path that bumps the
    // reference count.
    guard: Guard<Arc<Value>>,
    // Makes `Ref` `!Send` (see the type docs). `MutexGuard` is `!Send` but
    // `Sync`, so `&Ref` can still be shared between threads.
    _not_send: PhantomData<MutexGuard<'static, ()>>,
}

impl<Value: Versioned> Ref<Value> {
    /// Returns the version of the referenced value.
    pub fn version(&self) -> Value::Version {
        self.guard.version()
    }

    /// Converts this reference into an owned `Arc` to the same value.
    ///
    /// The returned `Arc` can be stored for any length of time. This costs one
    /// atomic increment.
    pub fn into_arc(self) -> Arc<Value> {
        Guard::into_inner(self.guard)
    }
}

/// Clones the reference. This costs one atomic increment. The clone is as cheap
/// to hold as the original.
impl<Value: Versioned> Clone for Ref<Value> {
    fn clone(&self) -> Self {
        Self {
            guard: Guard::from(Arc::clone(&self.guard)),
            _not_send: PhantomData,
        }
    }
}

impl<Value: Versioned> Deref for Ref<Value> {
    type Target = Value;

    fn deref(&self) -> &Self::Target {
        &self.guard
    }
}
