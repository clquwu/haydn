use crate::model::SpaceManifest;
use haydn_quil_client::filter::filter_for_address;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

/// Signed Quilibrium L1 SpaceManifest Control-Plane Checkpoint (Zero-SPOF Anti-Split-Brain).
///
/// Clients and standby hubs verify that:
/// 1. `anchor_digest_hex == manifest.anchor_digest_hex()` (deterministic length-prefixed SHA-256).
/// 2. `proof_base64` is a valid Falcon-512 `RequestProof` signed by an authorized Space admin's device.
/// 3. `manifest_revision` never rolls back across failovers.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceManifestAnchor {
    pub space_id: String,
    pub manifest_revision: u64,
    pub anchor_digest_hex: String,
    pub previous_manifest_hash: String,
    pub membership_root_hex: String,
    pub revocation_root_hex: String,
    pub active_hubs: Vec<String>,
    pub quil_topic_hex: String,
    pub quil_bloom_filter_hex: String,
    pub signer_account_hex: String,
    pub signer_device_id_hex: String,
    #[serde(default)]
    pub signed_origin: String,
    #[serde(default)]
    pub signer_statement_revision: u64,
    pub anchored_at_ms: u64,
    pub proof_base64: String,
    pub quil_dispatch_status: String,
}

/// Compute the deterministic 32-byte Quilibrium Dispatch address (`addr[0] <= 0x3f`) and exact
/// 3-byte SHAKE256 bloom filter (`get_bloom_filter_indices(addr, 256, 3)`) for a Space.
pub fn quil_topic_and_bloom(space_id: &str) -> ([u8; 32], [u8; 3]) {
    let mut h = Sha256::new();
    h.update(b"haydn.quil.space.manifest.v1|");
    h.update(space_id.as_bytes());
    let mut topic: [u8; 32] = h.finalize().into();
    topic[0] &= 0x3f;
    if topic.iter().all(|&b| b == 0) {
        topic[31] = 1;
    }
    let bloom = filter_for_address(&topic);
    (topic, bloom)
}

/// Verify deterministic routing fields and structural integrity of a `SpaceManifestAnchor`.
pub fn validate_anchor_fields(anchor: &SpaceManifestAnchor, manifest: &SpaceManifest) -> bool {
    if anchor.space_id != manifest.space_id || anchor.manifest_revision != manifest.manifest_revision
    {
        return false;
    }
    let is_admin = anchor.signer_account_hex == manifest.founder_account_hex
        || manifest
            .admin_accounts
            .iter()
            .any(|a| a == &anchor.signer_account_hex);
    if !is_admin {
        return false;
    }
    if !anchor
        .anchor_digest_hex
        .eq_ignore_ascii_case(&manifest.anchor_digest_hex())
        || anchor.previous_manifest_hash != manifest.previous_manifest_hash
        || !anchor
            .membership_root_hex
            .eq_ignore_ascii_case(&manifest.membership_root_hex)
        || !anchor
            .revocation_root_hex
            .eq_ignore_ascii_case(&manifest.revocation_root_hex)
        || anchor.active_hubs != manifest.active_hubs
    {
        return false;
    }
    let (expected_topic, expected_bloom) = quil_topic_and_bloom(&anchor.space_id);
    if !anchor
        .quil_topic_hex
        .eq_ignore_ascii_case(&hex::encode(expected_topic))
        || !anchor
            .quil_bloom_filter_hex
            .eq_ignore_ascii_case(&hex::encode(expected_bloom))
    {
        return false;
    }
    !anchor.proof_base64.trim().is_empty()
}

/// Canonical JSON bytes signed inside `POST /v1/spaces/{space_id}/anchor` via Falcon `RequestProof`.
pub fn canonical_anchor_body(manifest: &SpaceManifest) -> Vec<u8> {
    serde_json::to_vec(&serde_json::json!({
        "space_id": manifest.space_id,
        "manifest_revision": manifest.manifest_revision,
        "anchor_digest_hex": manifest.anchor_digest_hex(),
    }))
    .unwrap_or_default()
}

/// Encode the compact `SpaceManifestAnchor` into an exact Quilibrium v2.1.0.26 `InboxMessagePut`
/// protobuf frame (`haydn_quil_client::proto::InboxMessagePut`), ready for PQNoise
/// dispatch to an explicitly configured local/approved Quilibrium node.
pub fn encode_quil_anchor_frame(anchor: &SpaceManifestAnchor) -> Option<Vec<u8>> {
    let (expected_topic, expected_bloom) = quil_topic_and_bloom(&anchor.space_id);
    let topic = hex::decode(&anchor.quil_topic_hex).ok()?;
    let bloom = hex::decode(&anchor.quil_bloom_filter_hex).ok()?;
    if topic.len() != 32 || topic[0] > 0x3f || topic != expected_topic {
        return None;
    }
    if bloom.len() != 3 || bloom != expected_bloom {
        return None;
    }
    let payload = serde_json::to_vec(anchor).ok()?;
    let inbox_put = haydn_quil_client::proto::InboxMessagePut {
        message: haydn_quil_client::proto::InboxMessage {
            address: topic,
            timestamp: anchor.anchored_at_ms,
            ephemeral_public_key: Vec::new(),
            message: payload,
        },
    };
    Some(inbox_put.encode())
}
