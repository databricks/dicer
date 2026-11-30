//! Tests for static flags against the `DB_CONF` set in `BUILD.bazel`. Tests in this binary
//! run in parallel and share process-wide state: `DB_CONF` is parsed once, and only guards remove
//! overrides. So each test reads and overrides only its own keys.

use std::any::Any;
use std::time::Duration;
use std::{panic, thread};

use common_conf_rust_static_flag::static_flag;
use common_conf_rust_static_flag_test::{
    override_static_flag_value,
    static_flag_override_guard,
    StaticFlagOverrideGuard,
};

// Flags with values in DB_CONF, declared exactly as Dicer declares them.
static_flag!(
    DICER_ASSIGNER_HOST,
    "databricks.dicer.assigner.host",
    String,
    "",
    "The hostname used to talk to the Dicer Assigner"
);
static_flag!(
    DICER_ASSIGNER_RPC_PORT,
    "databricks.dicer.assigner.rpc.port",
    u16,
    24500,
    "The port used to talk to the Dicer Assigner"
);
static_flag!(
    DICER_SLICELET_WATCH_FROM_DATA_PLANE,
    "databricks.dicer.client.watchFromDataPlane",
    bool,
    false,
    "Whether the Slicelet watches assignments from the data plane"
);
static_flag!(
    DICER_WATCH_SERVER_TIMEOUT_SECONDS,
    "databricks.dicer.internal.cachingteamonly.watchServerTimeoutSeconds",
    i64,
    600,
    "The timeout in seconds for watch server RPCs"
);
static_flag!(
    DICER_ENABLE_RATE_LIMITING_OVERRIDE,
    "databricks.dicer.internal.cachingteamonly.enableRateLimitingOverride",
    Option<bool>,
    None,
    "Overrides the client's watch-request rate-limiting policy"
);
static_flag!(
    DICER_WATCH_RPC_TIMEOUT_MILLIS,
    "databricks.dicer.internal.cachingteamonly.watchRpcTimeoutMillis",
    Option<i64>,
    None,
    "Overrides the deadline of watch RPCs"
);
static_flag!(
    CLIENT_BRANCH_NAME,
    "databricks.branch.name",
    String,
    "unknown".to_string(),
    "The branch name of the binary"
);
static_flag!(
    ALLOW_MULTIPLE_MULTI_CLERK_INSTANCES_PER_TARGET,
    "databricks.dicer.internal.allowMultipleMultiClerkInstancesPerTarget",
    bool,
    false,
    "Whether to allow more than one MultiClerk instance per target"
);

// Flags declared without a key, as the test harness servers declare them.
static_flag!(RUST_SUBPROCESS_PORTS_FILE, String, "", "The path to write the subprocess's ports to");
static_flag!(
    CACHING_TEST_HARNESS_USE_FAKE_TIME,
    bool,
    false,
    "Whether to enable fake time support for testing"
);
static_flag!(HARNESS_OVERRIDE_PORT, u16, 24510, "A key-less flag overridden by its lowercase key");

// Flags that DB_CONF does not configure: absent, null, cased differently, or nested.
static_flag!(
    DICER_SLICELET_RPC_PORT,
    "databricks.dicer.slicelet.rpc.port",
    u16,
    24510,
    "The port on which Slicelets listen for assignment watch RPCs; DB_CONF sets only `rpc.Port`"
);
static_flag!(
    ABSENT_BRANCH_NAME,
    "databricks.dicer.test.absent.branchName",
    String,
    "unknown",
    "A string flag absent from DB_CONF with a &str default"
);
static_flag!(
    ABSENT_OPTIONAL_TIMEOUT_MILLIS,
    "databricks.dicer.test.absent.timeoutMillis",
    Option<i64>,
    None,
    "An optional flag absent from DB_CONF"
);
static_flag!(
    DICER_READINESS_PROVIDER_POLL_INTERVAL_MILLIS,
    "databricks.dicer.internal.cachingteamonly.readinessProviderPollIntervalMillis",
    i64,
    1000,
    "A flag whose DB_CONF value is null"
);
static_flag!(
    ABSENT_WATCH_SERVER_TIMEOUT_SECONDS,
    "databricks.dicer.test.absent.watchServerTimeoutSeconds",
    i64,
    Duration::from_mins(10).as_secs() as i64, // 10 minutes
    "An absent i64 flag whose default is computed as Dicer computes it"
);
static_flag!(
    NESTED_SPELLING_PORT,
    "databricks.dicer.test.nested.port",
    u16,
    24510,
    "A flag that DB_CONF sets only through a nested object, not its fully qualified key"
);

// Flags whose DB_CONF values do not parse as the declared type.
static_flag!(
    MALFORMED_PORT_OUT_OF_RANGE,
    "databricks.dicer.test.malformed.portOutOfRange",
    u16,
    24510,
    "A u16 flag configured with a value above u16::MAX"
);
static_flag!(
    MALFORMED_OBJECT_FOR_BOOLEAN,
    "databricks.dicer.test.malformed.objectForBoolean",
    bool,
    false,
    "A bool flag configured with a JSON object"
);

// Flags configured with scalars of another JSON type.
static_flag!(
    COERCION_PORT_AS_STRING,
    "databricks.dicer.test.coercion.portAsString",
    u16,
    24510,
    "A u16 flag configured with a JSON string of digits"
);
static_flag!(
    COERCION_BOOLEAN_AS_STRING,
    "databricks.dicer.test.coercion.booleanAsString",
    bool,
    false,
    "A bool flag configured with the JSON string \"true\""
);
static_flag!(
    COERCION_HOST_AS_NUMBER,
    "databricks.dicer.test.coercion.hostAsNumber",
    String,
    "localhost",
    "A String flag configured with a JSON number"
);
static_flag!(
    COERCION_TIMEOUT_AS_FLOAT,
    "databricks.dicer.test.coercion.timeoutAsFloat",
    i64,
    600,
    "An i64 flag configured with a JSON float"
);

// Flags reserved for override tests, one group of keys per test.
static_flag!(
    OVERRIDE_CONFIGURED_PORT,
    "databricks.dicer.test.override.configuredPort",
    u16,
    24510,
    "A configured flag overridden several times"
);
static_flag!(
    OVERRIDE_SIBLING_HOST,
    "databricks.dicer.test.override.siblingHost",
    String,
    "localhost",
    "A configured flag that is never overridden, beside one that is"
);
static_flag!(
    OVERRIDE_DEFAULT_HOST,
    "databricks.dicer.test.override.defaultHost",
    String,
    "localhost",
    "An absent flag overridden with a String"
);
static_flag!(
    OVERRIDE_DELAY_MILLIS,
    "databricks.dicer.test.override.delayMillis",
    i64,
    5000,
    "An i64 flag overridden with an i64"
);
static_flag!(
    OVERRIDE_RATE_LIMITING,
    "databricks.dicer.test.override.rateLimiting",
    Option<bool>,
    None,
    "An optional flag overridden with None"
);
static_flag!(
    OVERRIDE_WRONG_TYPE_PORT,
    "databricks.dicer.test.override.wrongTypePort",
    u16,
    24510,
    "A u16 flag overridden with a value of another type"
);
static_flag!(
    GUARD_PORT,
    "databricks.dicer.test.guard.port",
    u16,
    24510,
    "A flag overridden by guards"
);
static_flag!(
    CONCURRENT_PORT,
    "databricks.dicer.test.concurrent.port",
    u16,
    24510,
    "A flag read while another thread overrides it"
);

/// Runs `read`, which must panic, and returns its panic message.
fn panic_message(read: fn()) -> String {
    let payload: Box<dyn Any + Send> = panic::catch_unwind(read).expect_err("read should panic");
    payload
        .downcast_ref::<String>()
        .expect("the panic message should be a formatted String")
        .clone()
}

#[test]
fn configured_values_are_read_for_every_supported_type() {
    // Test plan: Verify that every value type Dicer declares is read from its fully qualified
    // DB_CONF key rather than its default. Read each flag twice to verify the cached value is
    // stable.
    for _ in 0..2 {
        assert_eq!(DICER_ASSIGNER_HOST.get(), "dicer-assigner.dicer-system.svc.cluster.local");
        assert_eq!(*DICER_ASSIGNER_RPC_PORT.get(), 24600);
        assert!(*DICER_SLICELET_WATCH_FROM_DATA_PLANE.get());
        assert_eq!(*DICER_WATCH_SERVER_TIMEOUT_SECONDS.get(), 300);
        assert_eq!(*DICER_ENABLE_RATE_LIMITING_OVERRIDE.get(), Some(false));
        assert_eq!(*DICER_WATCH_RPC_TIMEOUT_MILLIS.get(), Some(1500));
        assert_eq!(CLIENT_BRANCH_NAME.get(), "release-2026-10-29");
    }
}

#[test]
fn deref_reads_the_flag_value() {
    // Test plan: Verify that dereferencing a flag returns the same value as `get`, both as a
    // bare `*FLAG` and in a condition as Dicer's MultiClerk reads it.
    assert!(*ALLOW_MULTIPLE_MULTI_CLERK_INSTANCES_PER_TARGET);
    assert_eq!(
        *ALLOW_MULTIPLE_MULTI_CLERK_INSTANCES_PER_TARGET,
        *ALLOW_MULTIPLE_MULTI_CLERK_INSTANCES_PER_TARGET.get()
    );
    let rejected: bool = !*ALLOW_MULTIPLE_MULTI_CLERK_INSTANCES_PER_TARGET;
    assert!(!rejected);
    assert_eq!(*DICER_ASSIGNER_HOST, "dicer-assigner.dicer-system.svc.cluster.local");
}

#[test]
fn key_less_flags_use_their_lowercase_name_as_the_key() {
    // Test plan: Verify that a flag declared without a key is read from, and overridden by, its
    // name in lowercase, which is how the test harness passes these keys, and that `name`
    // returns the name as declared. Covers a String flag, a bool flag, and an override of a u16
    // flag.
    assert_eq!(RUST_SUBPROCESS_PORTS_FILE.get(), "/tmp/dicer-test-harness/ports.json");
    assert!(*CACHING_TEST_HARNESS_USE_FAKE_TIME.get());
    assert_eq!(RUST_SUBPROCESS_PORTS_FILE.name(), "RUST_SUBPROCESS_PORTS_FILE");

    assert_eq!(*HARNESS_OVERRIDE_PORT.get(), 24510);
    override_static_flag_value("harness_override_port", 24630u16).expect("override should be set");
    assert_eq!(*HARNESS_OVERRIDE_PORT.get(), 24630);
}

#[test]
fn unconfigured_keys_use_declared_defaults() {
    // Test plan: Verify that the declared default is returned when DB_CONF does not configure the
    // fully qualified key: the key is absent, configured as null, configured only with different
    // casing (keys are case-sensitive), or set only through a nested object (keys are not split
    // on dots). Covers a `&str` default for a String flag, a `None` default for an Option flag,
    // and an i64 default computed from an expression as Dicer writes it.
    assert_eq!(*DICER_SLICELET_RPC_PORT.get(), 24510);
    assert_eq!(ABSENT_BRANCH_NAME.get(), "unknown");
    assert_eq!(*ABSENT_OPTIONAL_TIMEOUT_MILLIS.get(), None);
    assert_eq!(*DICER_READINESS_PROVIDER_POLL_INTERVAL_MILLIS.get(), 1000);
    assert_eq!(*ABSENT_WATCH_SERVER_TIMEOUT_SECONDS.get(), 600);
    assert_eq!(*NESTED_SPELLING_PORT.get(), 24510);
}

#[test]
fn name_returns_the_declared_key() {
    // Test plan: Verify that `name` returns the key exactly as declared, including its casing,
    // for flags whose values come from DB_CONF and from defaults, as Dicer uses it in error
    // messages that tell users which key to configure.
    assert_eq!(DICER_ASSIGNER_HOST.name(), "databricks.dicer.assigner.host");
    assert_eq!(DICER_ASSIGNER_RPC_PORT.name(), "databricks.dicer.assigner.rpc.port");
    assert_eq!(DICER_SLICELET_RPC_PORT.name(), "databricks.dicer.slicelet.rpc.port");
    assert_eq!(
        DICER_ENABLE_RATE_LIMITING_OVERRIDE.name(),
        "databricks.dicer.internal.cachingteamonly.enableRateLimitingOverride"
    );
}

#[test]
fn malformed_values_fail_loudly_on_every_read() {
    // Test plan: Verify that a DB_CONF value present for a flag but not parseable as its type
    // panics with the key and expected type instead of returning the default, and that the
    // message omits the value, which may be a credential. Covers an out-of-range integer and an
    // object for a bool. Read each flag twice to verify a failure is never cached as a default.
    // Values are read on first `get`, so a malformed value fails only its own reads: a
    // well-formed flag in the same DB_CONF still reads its configured value afterwards.
    let cases: Vec<(fn(), &str, &str)> = vec![
        (
            || {
                MALFORMED_PORT_OUT_OF_RANGE.get();
            },
            "Failed to parse option 'databricks.dicer.test.malformed.portOutOfRange' from \
             DB_CONF. Expected type: u16.",
            "70000",
        ),
        (
            || {
                MALFORMED_OBJECT_FOR_BOOLEAN.get();
            },
            "Failed to parse option 'databricks.dicer.test.malformed.objectForBoolean' from \
             DB_CONF. Expected type: bool.",
            "enabled",
        ),
    ];
    for (read, expected_message, configured_value) in cases {
        for _ in 0..2 {
            let message: String = panic_message(read);
            assert!(message.contains(expected_message), "unexpected panic message: {message}");
            assert!(!message.contains(configured_value), "message leaks the value: {message}");
        }
    }
    assert_eq!(*DICER_ASSIGNER_RPC_PORT.get(), 24600);
}

#[test]
fn scalars_of_another_json_type_are_not_coerced() {
    // Test plan: Verify that a DB_CONF scalar of a different JSON type than the flag panics
    // instead of being converted to the flag's type, and that the message omits the value.
    // Covers a string of digits for a u16, the string "true" for a bool, a number for a String,
    // and a float for an i64.
    let cases: Vec<(fn(), &str, &str)> = vec![
        (
            || {
                COERCION_PORT_AS_STRING.get();
            },
            "Failed to parse option 'databricks.dicer.test.coercion.portAsString' from DB_CONF. \
             Expected type: u16.",
            "24600",
        ),
        (
            || {
                COERCION_BOOLEAN_AS_STRING.get();
            },
            "Failed to parse option 'databricks.dicer.test.coercion.booleanAsString' from \
             DB_CONF. Expected type: bool.",
            "\"true\"",
        ),
        (
            || {
                COERCION_HOST_AS_NUMBER.get();
            },
            "Failed to parse option 'databricks.dicer.test.coercion.hostAsNumber' from DB_CONF. \
             Expected type: alloc::string::String.",
            "24600",
        ),
        (
            || {
                COERCION_TIMEOUT_AS_FLOAT.get();
            },
            "Failed to parse option 'databricks.dicer.test.coercion.timeoutAsFloat' from \
             DB_CONF. Expected type: i64.",
            "600.0",
        ),
    ];
    for (read, expected_message, configured_value) in cases {
        let message: String = panic_message(read);
        assert!(message.contains(expected_message), "unexpected panic message: {message}");
        assert!(!message.contains(configured_value), "message leaks the value: {message}");
    }
}

#[test]
fn overrides_replace_configured_and_default_values_and_the_latest_override_wins() {
    // Test plan: Verify that an override takes effect even after the DB_CONF value has been read
    // and cached, that each later override replaces the earlier one, including returning to a
    // value used before, and that overrides also replace declared defaults. An override replaces
    // only its own key: a sibling flag configured in DB_CONF keeps its configured value. Covers
    // String and i64 overrides typed as Dicer tests type them.
    let port_key: &str = "databricks.dicer.test.override.configuredPort";
    assert_eq!(*OVERRIDE_CONFIGURED_PORT.get(), 24700);
    for port in [25000u16, 26000, 25000] {
        override_static_flag_value(port_key, port).expect("override should be set");
        assert_eq!(*OVERRIDE_CONFIGURED_PORT.get(), port);
        assert_eq!(OVERRIDE_SIBLING_HOST.get(), "dicer-assigner.staging.svc.cluster.local");
    }

    assert_eq!(OVERRIDE_DEFAULT_HOST.get(), "localhost");
    override_static_flag_value(
        "databricks.dicer.test.override.defaultHost",
        "dicer-assigner.staging.svc.cluster.local".to_string(),
    )
    .expect("override should be set");
    assert_eq!(OVERRIDE_DEFAULT_HOST.get(), "dicer-assigner.staging.svc.cluster.local");

    assert_eq!(*OVERRIDE_DELAY_MILLIS.get(), 5000);
    override_static_flag_value("databricks.dicer.test.override.delayMillis", 50i64)
        .expect("override should be set");
    assert_eq!(*OVERRIDE_DELAY_MILLIS.get(), 50);
}

#[test]
fn none_override_is_not_treated_as_absent() {
    // Test plan: Verify that overriding an Option flag configured as Some(true) with None makes
    // the flag read None rather than falling back to the DB_CONF value.
    assert_eq!(*OVERRIDE_RATE_LIMITING.get(), Some(true));
    override_static_flag_value("databricks.dicer.test.override.rateLimiting", None::<bool>)
        .expect("override should be set");
    assert_eq!(*OVERRIDE_RATE_LIMITING.get(), None);
}

#[test]
fn override_of_another_type_fails_loudly_until_replaced() {
    // Test plan: Verify that reading a flag whose override is not of the flag's type panics with
    // the key and expected type on every read, rather than converting the value, and that a
    // later override of the right type is read normally, so the failed read leaves the flag
    // usable. Covers a String and an i32 for a u16 flag.
    let key: &str = "databricks.dicer.test.override.wrongTypePort";
    override_static_flag_value(key, "24600".to_string()).expect("override should be set");
    for _ in 0..2 {
        let message: String = panic_message(|| {
            OVERRIDE_WRONG_TYPE_PORT.get();
        });
        assert!(
            message.contains(
                "Test override for option 'databricks.dicer.test.override.wrongTypePort' is not \
                 of type u16"
            ),
            "unexpected panic message: {message}"
        );
    }
    override_static_flag_value(key, 24600i32).expect("override should be set");
    let message: String = panic_message(|| {
        OVERRIDE_WRONG_TYPE_PORT.get();
    });
    assert!(message.contains("is not of type u16"), "unexpected panic message: {message}");

    override_static_flag_value(key, 24601u16).expect("override should be set");
    assert_eq!(*OVERRIDE_WRONG_TYPE_PORT.get(), 24601);
}

#[test]
fn concurrent_reads_observe_only_configured_or_overridden_values() {
    // Test plan: Verify that reads racing with overrides set on another thread never deadlock and
    // only ever observe the DB_CONF value or one of the override values. Run four reader threads
    // alongside one thread that alternates between two override values, then verify the last
    // override is in effect.
    let key: &str = "databricks.dicer.test.concurrent.port";
    thread::scope(|scope: &thread::Scope<'_, '_>| {
        for _ in 0..4 {
            scope.spawn(|| {
                for _ in 0..1000 {
                    let port: u16 = *CONCURRENT_PORT.get();
                    assert!([24800, 25800, 25900].contains(&port), "unexpected port: {port}");
                }
            });
        }
        scope.spawn(|| {
            for _ in 0..200 {
                for port in [25800u16, 25900] {
                    override_static_flag_value(key, port).expect("override should be set");
                }
            }
        });
    });
    assert_eq!(*CONCURRENT_PORT.get(), 25900);
}

#[test]
fn override_guard_reverts_to_the_previous_override_on_drop() {
    // Test plan: Verify that a guard's override is in effect while the guard is alive, and that
    // dropping the guard puts back what the flag had before: its default when it had no
    // override, else the earlier override. Nest two guards over an existing override and drop
    // them in reverse order to verify each drop reverts one step.
    let key: &str = "databricks.dicer.test.guard.port";
    {
        let _guard: StaticFlagOverrideGuard =
            static_flag_override_guard(key, 25000u16).expect("override should be set");
        assert_eq!(*GUARD_PORT.get(), 25000);
    }
    assert_eq!(*GUARD_PORT.get(), 24510);

    override_static_flag_value(key, 26000u16).expect("override should be set");
    let outer_guard: StaticFlagOverrideGuard =
        static_flag_override_guard(key, 27000u16).expect("override should be set");
    let inner_guard: StaticFlagOverrideGuard =
        static_flag_override_guard(key, 28000u16).expect("override should be set");
    assert_eq!(*GUARD_PORT.get(), 28000);
    drop(inner_guard);
    assert_eq!(*GUARD_PORT.get(), 27000);
    drop(outer_guard);
    assert_eq!(*GUARD_PORT.get(), 26000);
}
