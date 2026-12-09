//! Shared constants and configuration for the Rust Dicer demo client and server.

use anyhow::Context;
use common_conf_rust_static_flag::static_flag;
use dicer_rust_external::{SliceKey, SliceKeyBuilder, Target};
use raf_tls::{TlsOptions, TlsOptionsBuilder};

/// The target name used by the demo service.
pub const TARGET_NAME: &str = "demo-cache-app";

static_flag!(
    TLS_CERT_PATH,
    "databricks.rpc.cert",
    String,
    "",
    "Path to the PEM certificate this process presents. TLS is enabled when any of the TLS path flags is set."
);

static_flag!(
    TLS_KEY_PATH,
    "databricks.rpc.key",
    String,
    "",
    "Path to the PEM private key for the certificate."
);

static_flag!(
    TLS_TRUSTSTORE_PATH,
    "databricks.rpc.truststore",
    String,
    "",
    "Path to the PEM CA bundle used to verify peers."
);

/// Returns the demo's Dicer target.
pub fn target() -> Target {
    Target::new(TARGET_NAME).expect("TARGET_NAME is a valid target name")
}

/// Converts an integer key to a [`SliceKey`] using the standard fingerprint builder.
///
/// # Arguments
///
/// * `key` - Integer key to convert.
pub fn to_slice_key(key: i64) -> SliceKey {
    SliceKey::fingerprint_builder().put_long(key).build()
}

/// Returns the TLS options read from `databricks.rpc.cert`, `databricks.rpc.key` and
/// `databricks.rpc.truststore` in `DB_CONF`, or `None` for plaintext when all three are empty.
///
/// TLS is enabled as soon as any of the three flags is set. The certificate and key together
/// present the process's identity; the truststore holds the CAs used to verify peers.
///
/// # Errors
///
/// Returns an error if exactly one of `databricks.rpc.cert` and `databricks.rpc.key` is set, or
/// if the certificate, key or truststore can't be loaded.
pub fn tls_options() -> anyhow::Result<Option<TlsOptions>> {
    let cert_path: &String = TLS_CERT_PATH.get();
    let key_path: &String = TLS_KEY_PATH.get();
    let truststore_path: &String = TLS_TRUSTSTORE_PATH.get();
    if cert_path.is_empty() && key_path.is_empty() && truststore_path.is_empty() {
        return Ok(None);
    }
    if cert_path.is_empty() != key_path.is_empty() {
        anyhow::bail!("databricks.rpc.cert and databricks.rpc.key must be set together.");
    }
    let mut builder: TlsOptionsBuilder = TlsOptions::builder();
    if !cert_path.is_empty() {
        builder = builder.add_identity(cert_path, key_path);
    }
    if !truststore_path.is_empty() {
        builder = builder.add_root_cert_path(truststore_path);
    }
    let tls_options: TlsOptions = builder.build().context("Failed to load TLS options.")?;
    Ok(Some(tls_options))
}
