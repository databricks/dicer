//! A lazily initialized static flag that reads from the `DB_CONF` JSON environment variable.
//! Present values that do not parse as the declared type fail loudly. It doesn't change its
//! value for the lifetime of the application (except in tests).

use std::borrow::Cow;
use std::collections::HashMap;
use std::env::VarError;
use std::ops::Deref;
use std::sync::{LazyLock, Mutex, MutexGuard, OnceLock};

use serde::de::DeserializeOwned;
use serde_json::{Map, Value};

use crate::internal::OverrideValue;

/// The top-level entries of `DB_CONF`, parsed on first access and keyed by fully qualified flag
/// key.
static BASE_CONFIG: LazyLock<Map<String, Value>> =
    LazyLock::new(|| parse_db_conf(std::env::var("DB_CONF")));

/// Whether this process runs as a Bazel test, which Bazel signals by setting `BAZEL_TEST=1`. Test
/// overrides can only be set, and are only read, in a Bazel test.
static IS_BAZEL_TEST: LazyLock<bool> =
    LazyLock::new(|| std::env::var("BAZEL_TEST").is_ok_and(|bazel_test: String| bazel_test == "1"));

/// Test override values keyed by flag key.
static TEST_OVERRIDES: LazyLock<Mutex<HashMap<String, OverrideValue>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Declares a static flag read from `DB_CONF`:
/// `static_flag!(NAME, "dot.separated.key", Type, default, "description")`. Read the value with
/// `NAME.get()` or `*NAME`. Without an explicit key, as in `static_flag!(NAME, Type, default,
/// "description")`, the key is `NAME` in lowercase. A `String` flag accepts any default that
/// implements `ToString`, such as a `&str` literal. The description documents the flag at its
/// declaration and is not retained.
#[macro_export]
macro_rules! static_flag {
    ($visibility:vis $name:ident, $key:literal, String, $default:expr, $description:expr $(,)?) => {
        $visibility static $name: $crate::StaticFlag<String> =
            $crate::StaticFlag::new($key, || ($default).to_string());
    };
    (
        $visibility:vis $name:ident,
        $key:literal,
        $value_type:ty,
        $default:expr,
        $description:expr $(,)?
    ) => {
        $visibility static $name: $crate::StaticFlag<$value_type> =
            $crate::StaticFlag::new($key, || $default);
    };
    ($visibility:vis $name:ident, String, $default:expr, $description:expr $(,)?) => {
        $visibility static $name: $crate::StaticFlag<String> =
            $crate::StaticFlag::new_keyed_by_name(stringify!($name), || ($default).to_string());
    };
    ($visibility:vis $name:ident, $value_type:ty, $default:expr, $description:expr $(,)?) => {
        $visibility static $name: $crate::StaticFlag<$value_type> =
            $crate::StaticFlag::new_keyed_by_name(stringify!($name), || $default);
    };
}

/// A typed flag whose value comes from a test override, else from `DB_CONF`, else from its
/// declared default. Declare instances with [`static_flag!`].
pub struct StaticFlag<T: 'static> {
    /// The key or flag name the flag was declared with.
    name: &'static str,
    /// How the `DB_CONF` key is derived from `name`.
    key_style: KeyStyle,
    /// Produces the value used when the key is absent from `DB_CONF`.
    default_value: fn() -> T,
    /// The `DB_CONF` value or default, resolved on the first read without an override.
    configured_value: OnceLock<T>,
}

impl<T: 'static> StaticFlag<T> {
    /// Creates a flag for the case-sensitive `DB_CONF` key `key`. Use [`static_flag!`] rather
    /// than calling this directly.
    pub const fn new(key: &'static str, default_value: fn() -> T) -> Self {
        Self {
            name: key,
            key_style: KeyStyle::Declared,
            default_value,
            configured_value: OnceLock::new(),
        }
    }

    /// Creates a flag named `name` whose `DB_CONF` key is `name` in lowercase. Use
    /// [`static_flag!`] rather than calling this directly.
    pub const fn new_keyed_by_name(name: &'static str, default_value: fn() -> T) -> Self {
        Self {
            name,
            key_style: KeyStyle::LowercaseName,
            default_value,
            configured_value: OnceLock::new(),
        }
    }

    /// Returns the key or flag name the flag was declared with.
    pub fn name(&self) -> &'static str {
        self.name
    }

    /// Returns the key the flag is read from in `DB_CONF` and in test overrides.
    fn key(&self) -> Cow<'static, str> {
        match self.key_style {
            KeyStyle::Declared => Cow::Borrowed(self.name),
            KeyStyle::LowercaseName => Cow::Owned(self.name.to_ascii_lowercase()),
        }
    }
}

impl<T> StaticFlag<T>
where
    T: DeserializeOwned + Send + Sync + 'static,
{
    /// Returns the test override if one is set, else the `DB_CONF` value, else the declared
    /// default.
    ///
    /// # Panics
    ///
    /// Panics if `DB_CONF` is not UTF-8, not valid JSON, or not a JSON object, if the `DB_CONF`
    /// value present for this flag does not parse as `T`, or if the test override set for this
    /// flag is not a `T`. A failure is never cached, so every later read panics as well.
    pub fn get(&self) -> &T {
        let key: Cow<'static, str> = self.key();
        if *IS_BAZEL_TEST && let Some(override_value) = try_get_override::<T>(&key) {
            return override_value;
        }
        self.configured_value
            .get_or_init(|| match BASE_CONFIG.get(key.as_ref()) {
                None | Some(Value::Null) => (self.default_value)(),
                Some(value) => parse(&key, value),
            })
    }
}

/// Dereferences to [`StaticFlag::get`], so that `*FLAG` reads the flag.
impl<T> Deref for StaticFlag<T>
where
    T: DeserializeOwned + Send + Sync + 'static,
{
    type Target = T;

    fn deref(&self) -> &T {
        self.get()
    }
}

/// Support for the `testing` crate. Not part of the public API.
#[doc(hidden)]
pub mod internal {
    use std::any::Any;
    use std::collections::HashMap;
    use std::sync::MutexGuard;

    use super::{IS_BAZEL_TEST, TEST_OVERRIDES};

    /// A test override value, leaked so that [`StaticFlag::get`](super::StaticFlag::get) can
    /// return a reference to it that outlives any later override.
    pub type OverrideValue = &'static (dyn Any + Send + Sync);

    /// Sets `value` as the override for the flag keyed `key` for the rest of the process,
    /// replacing any earlier override, and returns the override it replaces, if any. Test-only:
    /// production code must never call this. `key` is not checked against declared flags, so an
    /// override for a misspelled key has no effect.
    ///
    /// # Panics
    ///
    /// Panics if the process is not a Bazel test.
    pub fn set_override_for_test<T: Send + Sync + 'static>(
        key: &str,
        value: T,
    ) -> Option<OverrideValue> {
        assert!(*IS_BAZEL_TEST, "Static flag overrides can only be set in a Bazel test");
        let leaked: OverrideValue = Box::leak(Box::new(value));
        let mut overrides: MutexGuard<'_, HashMap<String, OverrideValue>> =
            TEST_OVERRIDES.lock().expect("TEST_OVERRIDES lock poisoned");
        overrides.insert(key.to_owned(), leaked)
    }

    /// Puts back `previous` as the override for the flag keyed `key`, or removes the flag's
    /// override if `previous` is `None`.
    pub fn restore_override_for_test(key: &str, previous: Option<OverrideValue>) {
        let mut overrides: MutexGuard<'_, HashMap<String, OverrideValue>> =
            TEST_OVERRIDES.lock().expect("TEST_OVERRIDES lock poisoned");
        match previous {
            Some(value) => overrides.insert(key.to_owned(), value),
            None => overrides.remove(key),
        };
    }
}

/// How a [`StaticFlag`]'s `DB_CONF` key is derived from the name it was declared with.
#[derive(Clone, Copy)]
enum KeyStyle {
    /// The name is the key, used as written.
    Declared,
    /// The name is a flag name; the key is the name in lowercase.
    LowercaseName,
}

/// Returns the test override for the flag keyed `key`, if one is set.
///
/// # Panics
///
/// Panics if the override set for `key` is not a `T`.
fn try_get_override<T: 'static>(key: &str) -> Option<&'static T> {
    let overrides: MutexGuard<'_, HashMap<String, OverrideValue>> =
        TEST_OVERRIDES.lock().expect("TEST_OVERRIDES lock poisoned");
    let override_value: OverrideValue = *overrides.get(key)?;
    // Release the lock before a mismatch panics, so that the panic does not poison it.
    drop(overrides);
    let typed: &'static T = override_value.downcast_ref::<T>().unwrap_or_else(|| {
        panic!("Test override for option '{key}' is not of type {}", std::any::type_name::<T>())
    });
    Some(typed)
}

/// Parses the `DB_CONF` value of the flag keyed `key` as `T`.
///
/// # Panics
///
/// Panics if `value` does not parse as `T`. The message omits the value, which may be a
/// credential.
fn parse<T: DeserializeOwned>(key: &str, value: &Value) -> T {
    T::deserialize(value).unwrap_or_else(|_: serde_json::Error| {
        panic!(
            "Failed to parse option '{key}' from DB_CONF. Expected type: {}.",
            std::any::type_name::<T>(),
        )
    })
}

/// Parses the raw `DB_CONF` environment variable into its top-level entries. Keys must be fully
/// qualified: a nested object is the value of its own key and is not split into further keys. An
/// unset variable is an empty configuration.
///
/// # Panics
///
/// Panics if `DB_CONF` is not UTF-8, is not valid JSON, or is not a JSON object. Messages never
/// echo `DB_CONF`, which may hold credentials.
fn parse_db_conf(raw: Result<String, VarError>) -> Map<String, Value> {
    let raw_json: String = match raw {
        Ok(raw_json) => raw_json,
        Err(VarError::NotPresent) => return Map::new(),
        Err(VarError::NotUnicode(_)) => panic!("DB_CONF is not valid UTF-8"),
    };
    let parsed: Value =
        serde_json::from_str(&raw_json).unwrap_or_else(|error: serde_json::Error| {
            panic!("Failed to parse DB_CONF as JSON: {error}")
        });
    match parsed {
        Value::Object(entries) => entries,
        _ => panic!("DB_CONF must be a JSON object"),
    }
}
