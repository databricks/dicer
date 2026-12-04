//! Test overrides for static flags.

use std::error::Error;
use std::fmt;

use common_conf_rust_static_flag::internal::{
    restore_override_for_test,
    set_override_for_test,
    OverrideValue,
};

/// Error returned when a test override cannot be set. Setting an override cannot fail, so this
/// type has no values; it keeps the `Result` that callers already handle.
#[derive(Debug)]
pub enum StaticFlagError {}

impl fmt::Display for StaticFlagError {
    fn fmt(&self, _formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match *self {}
    }
}

impl Error for StaticFlagError {}

/// Overrides the flag keyed `name` with `value` for the rest of the process, replacing any
/// earlier override. `value` must have exactly the flag's type, e.g. `24600u16` for a `u16` flag
/// or a `String` for a `String` flag; reading the flag panics otherwise. `name` is not checked
/// against declared flags, so an override for a misspelled key has no effect.
///
/// # Panics
///
/// Panics if the process is not a Bazel test.
pub fn override_static_flag_value<T>(name: &str, value: T) -> Result<(), StaticFlagError>
where
    T: Send + Sync + 'static,
{
    set_override_for_test(name, value);
    Ok(())
}

/// RAII guard that restores a static flag override when dropped.
///
/// Created by [`static_flag_override_guard`]. The previous override state is saved on construction
/// and restored on drop. The drop restores the flag state saved when the guard was made, so guards
/// must drop in the reverse of the order they were made, as separate `let` bindings do. Guards held
/// in an array, tuple, `Vec` or struct drop first to last, which leaves the earlier guards'
/// overrides in place for later tests.
#[must_use]
pub struct StaticFlagOverrideGuard {
    /// The key of the overridden flag.
    key: String,
    /// The override that the flag had before the guard, or `None` if it had none.
    previous: Option<OverrideValue>,
}

impl Drop for StaticFlagOverrideGuard {
    fn drop(&mut self) {
        restore_override_for_test(&self.key, self.previous);
    }
}

/// Overrides the flag keyed `name` with `value` for the lifetime of the returned guard. `value`
/// has the same requirements as in [`override_static_flag_value`].
///
/// # Panics
///
/// Panics if the process is not a Bazel test.
pub fn static_flag_override_guard<T>(
    name: &str,
    value: T,
) -> Result<StaticFlagOverrideGuard, StaticFlagError>
where
    T: Send + Sync + 'static,
{
    let previous: Option<OverrideValue> = set_override_for_test(name, value);
    Ok(StaticFlagOverrideGuard {
        key: name.to_owned(),
        previous,
    })
}
