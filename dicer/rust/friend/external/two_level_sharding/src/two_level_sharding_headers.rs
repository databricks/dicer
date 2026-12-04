//! Provides friend access to header serialization helpers for Dicer two-level sharding.
//! Usage of this API is currently restricted. Please reach out to the maintainers with any questions.

use std::collections::HashMap;

use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use tonic::Status;
use common_http_headers_rust::HEADER_DICER_SECONDARY_SLICE_KEY;
use dicer_rust_external_types::SliceKey;
use dicer_rust_friend_external_slice_key_accessor::SliceKeyAccessor;

/// Returns a single-entry header map carrying the base64-encoded raw bytes of
/// `secondary_slice_key` under [`HEADER_DICER_SECONDARY_SLICE_KEY`]. Callers should merge the
/// returned map into their request headers.
pub fn create_secondary_slice_key_header(
    secondary_slice_key: &SliceKey,
) -> HashMap<String, String> {
    let mut headers: HashMap<String, String> = HashMap::with_capacity(1);
    headers.insert(
        HEADER_DICER_SECONDARY_SLICE_KEY.to_string(),
        BASE64_STANDARD.encode(secondary_slice_key.to_raw_bytes()),
    );
    headers
}

/// Extracts and decodes the secondary [`SliceKey`] from `headers`. Returns `Ok(None)` if
/// [`HEADER_DICER_SECONDARY_SLICE_KEY`] is absent.
///
/// # Errors
///
/// Returns an `InvalidArgument` [`Status`] if [`HEADER_DICER_SECONDARY_SLICE_KEY`] is present but
/// its value is not valid base64.
pub fn get_secondary_slice_key_from_header(
    headers: &HashMap<String, String>,
) -> Result<Option<SliceKey>, Status> {
    match headers.get(HEADER_DICER_SECONDARY_SLICE_KEY) {
        Some(header_value) => {
            let raw_bytes: Vec<u8> = BASE64_STANDARD.decode(header_value).map_err(|err| {
                Status::invalid_argument(format!(
                    "Secondary slice key header value is not valid base64: {err}"
                ))
            })?;
            Ok(Some(SliceKey::from_raw_bytes(&raw_bytes)))
        }
        None => Ok(None),
    }
}
