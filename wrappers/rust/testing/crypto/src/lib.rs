//! Test helper that installs a default rustls crypto provider.

use rustls::crypto::aws_lc_rs;

/// Installs aws-lc-rs as the process-default rustls crypto provider if none is set.
///
/// Safe to call more than once. A later call is a no-op when a provider is already installed.
pub fn ensure_crypto_provider() {
    let _ = aws_lc_rs::default_provider().install_default();
}
