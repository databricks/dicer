//! Parses feature-rollout config textprotos into config protos.
//!
//! Parses with the Buffa text format. Then serializes and deserializes the message into the Prost message type.

use buffa::text::decode_from_str;
use buffa::Message as BuffaMessage;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library::dicer::DicerClientFeatureRolloutConfigP;
use dicer_client_feature_rollouts_proto_dicer_client_feature_rollout_config_proto_library_buffa::dicer as buffa_config;
use prost::Message as ProstMessage;

/// Parses file string as a [`DicerClientFeatureRolloutConfigP`] textproto. Field names that the
/// message type does not define are skipped.
///
/// # Arguments
///
/// * `file_content` - Config file represented as a string.
///
/// Returns an error if `file_content` is not a valid textproto for that message type.
pub(crate) fn parse_config_proto(
    file_content: &str,
) -> anyhow::Result<DicerClientFeatureRolloutConfigP> {
    let buffa_proto: buffa_config::DicerClientFeatureRolloutConfigP =
        decode_from_str(file_content)?;
    // We are converting Buffa to Prost as we parse text protos using Buffa but internal APIs use Prost.
    // Decoding should not fail, because the Buffa and Prost types are generated from the same message,
    // so they share a wire format.
    let encoded_proto: Vec<u8> = buffa_proto.encode_to_vec();
    Ok(DicerClientFeatureRolloutConfigP::decode(encoded_proto.as_slice())
        .expect("Buffa and Prost DicerClientFeatureRolloutConfigP share a wire format"))
}
