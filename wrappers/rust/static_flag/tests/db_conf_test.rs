//! Tests how static flags resolve from the process environment. `DB_CONF` and `BAZEL_TEST` are
//! read once per process, so each case runs the `db_conf_reader` binary with its own environment.

use std::ffi::OsStr;
use std::os::unix::ffi::OsStrExt;
use std::path::PathBuf;
use std::process::{Command, Output};

/// What the reader process is expected to do for a given environment.
enum ExpectedOutcome {
    /// The reader exits successfully and prints this port.
    Prints(&'static str),
    /// The reader panics with a message containing this text.
    Panics(&'static str),
}

/// Whether the reader runs with the `BAZEL_TEST=1` that Bazel sets for this test.
enum BazelTestEnv {
    /// The reader inherits `BAZEL_TEST=1`.
    Inherited,
    /// `BAZEL_TEST` is removed from the reader's environment.
    Removed,
}

/// One reader environment and the outcome it must produce.
struct ReaderCase {
    /// Describes the case in failure messages.
    description: &'static str,
    /// The raw `DB_CONF` value, or `None` to leave it unset.
    db_conf_opt: Option<&'static [u8]>,
    /// The port the reader overrides the flag with before reading it, if any.
    override_port_opt: Option<&'static str>,
    /// Whether the reader runs as part of a Bazel test.
    bazel_test_env: BazelTestEnv,
    /// What the reader must do.
    expected: ExpectedOutcome,
}

/// Runs the reader binary in the environment described by `case` and checks its outcome.
fn check_reader(case: ReaderCase) {
    let runfiles = runfiles::Runfiles::create().expect("failed to create runfiles handle");
    let reader_path: PathBuf = runfiles::rlocation!(runfiles, env!("DB_CONF_READER"))
        .expect("db_conf_reader should be in runfiles");
    let mut command = Command::new(reader_path);
    command.env_remove("DB_CONF");
    if let Some(db_conf) = case.db_conf_opt {
        command.env("DB_CONF", OsStr::from_bytes(db_conf));
    }
    if let Some(override_port) = case.override_port_opt {
        command.arg(override_port);
    }
    match case.bazel_test_env {
        BazelTestEnv::Inherited => {}
        BazelTestEnv::Removed => {
            command.env_remove("BAZEL_TEST");
        }
    }
    let output: Output = command.output().expect("db_conf_reader should start");
    let stdout: String = String::from_utf8_lossy(&output.stdout).into_owned();
    let stderr: String = String::from_utf8_lossy(&output.stderr).into_owned();
    match case.expected {
        ExpectedOutcome::Prints(expected_port) => {
            assert!(output.status.success(), "{}: reader failed: {stderr}", case.description);
            assert_eq!(stdout.trim(), expected_port, "{}", case.description);
        }
        ExpectedOutcome::Panics(expected_message) => {
            assert!(
                !output.status.success(),
                "{}: reader should fail but printed {stdout}",
                case.description
            );
            assert!(
                stderr.contains(expected_message),
                "{}: unexpected stderr: {stderr}",
                case.description
            );
        }
    }
}

/// Returns a case that reads the flag from `db_conf_opt` in a Bazel test without an override.
fn db_conf_case(
    description: &'static str,
    db_conf_opt: Option<&'static [u8]>,
    expected: ExpectedOutcome,
) -> ReaderCase {
    ReaderCase {
        description,
        db_conf_opt,
        override_port_opt: None,
        bazel_test_env: BazelTestEnv::Inherited,
        expected,
    }
}

#[test]
fn db_conf_is_read_by_fully_qualified_key_and_malformed_input_fails_loudly() {
    // Test plan: Verify how DB_CONF resolves a flag in a fresh process. An unset DB_CONF and an
    // empty object yield the default, a fully qualified key beside other keys yields its value,
    // and of literal duplicate keys the last one wins. Keys are not split on dots, so a nested
    // spelling of the key, fully or partly nested, yields the default. Malformed input panics
    // instead of falling back to the default: a value that is not UTF-8, invalid JSON, and a
    // top-level value that is not an object.
    let cases: Vec<ReaderCase> = vec![
        db_conf_case("unset DB_CONF", None, ExpectedOutcome::Prints("24500")),
        db_conf_case("empty object", Some(b"{}"), ExpectedOutcome::Prints("24500")),
        db_conf_case(
            "fully qualified key beside another key",
            Some(
                br#"{"databricks.dicer.assigner.host": "dicer-assigner",
                     "databricks.dicer.assigner.rpc.port": 24600}"#,
            ),
            ExpectedOutcome::Prints("24600"),
        ),
        db_conf_case(
            "literal duplicate keys",
            Some(
                br#"{"databricks.dicer.assigner.rpc.port": 24600,
                     "databricks.dicer.assigner.rpc.port": 24605}"#,
            ),
            ExpectedOutcome::Prints("24605"),
        ),
        db_conf_case(
            "fully nested spelling",
            Some(br#"{"databricks": {"dicer": {"assigner": {"rpc": {"port": 24601}}}}}"#),
            ExpectedOutcome::Prints("24500"),
        ),
        db_conf_case(
            "partly nested spelling",
            Some(br#"{"databricks.dicer.assigner": {"rpc.port": 24602}}"#),
            ExpectedOutcome::Prints("24500"),
        ),
        db_conf_case(
            "not UTF-8",
            Some(b"{\"databricks.dicer.assigner.rpc.port\": \"\xff\"}"),
            ExpectedOutcome::Panics("DB_CONF is not valid UTF-8"),
        ),
        db_conf_case(
            "invalid JSON",
            Some(br#"{"databricks.dicer.assigner.rpc.port": 24600"#),
            ExpectedOutcome::Panics("Failed to parse DB_CONF as JSON"),
        ),
        db_conf_case(
            "top-level array",
            Some(br#"["databricks.dicer.assigner.rpc.port", 24600]"#),
            ExpectedOutcome::Panics("DB_CONF must be a JSON object"),
        ),
    ];
    for case in cases {
        check_reader(case);
    }
}

#[test]
fn overrides_can_only_be_set_in_a_bazel_test() {
    // Test plan: Verify that a test override takes precedence over DB_CONF in a process with
    // `BAZEL_TEST=1`, and that setting one in a process without it panics instead of changing the
    // flag. Run the reader with an override port, once with and once without `BAZEL_TEST`.
    let db_conf: &'static [u8] = br#"{"databricks.dicer.assigner.rpc.port": 24600}"#;
    let cases: Vec<ReaderCase> = vec![
        ReaderCase {
            description: "override in a Bazel test",
            db_conf_opt: Some(db_conf),
            override_port_opt: Some("24610"),
            bazel_test_env: BazelTestEnv::Inherited,
            expected: ExpectedOutcome::Prints("24610"),
        },
        ReaderCase {
            description: "override outside a Bazel test",
            db_conf_opt: Some(db_conf),
            override_port_opt: Some("24610"),
            bazel_test_env: BazelTestEnv::Removed,
            expected: ExpectedOutcome::Panics(
                "Static flag overrides can only be set in a Bazel test",
            ),
        },
    ];
    for case in cases {
        check_reader(case);
    }
}
