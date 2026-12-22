//! Short-lived (5-minute TTL) encrypted ephemeral pairing mailbox for seed-free
//! multi-device & browser linking (`AGENTS.md §2.6`).
//!
//! Security boundary:
//! - Payloads are AES-256-GCM ciphertexts encrypted under an ephemeral 256-bit key
//!   carried strictly in the QR/link fragment `#k=...` (never seen by the relay).
//! - Zero 24-word seeds, zero plaintext device names, and zero account IDs appear on the wire.
//! - Strictly bounded (5-minute TTL, max 512 live sessions, max 32 KiB per payload).

use crate::*;

const PAIRING_TTL_MS: u64 = 5 * 60 * 1_000;
const MAX_PAIRING_SESSIONS: usize = 512;
const MAX_PAIRING_PAYLOAD_BYTES: usize = 32 * 1024;

#[derive(Clone)]
pub(crate) struct PairingEntry {
    pub request_ciphertext: Option<Vec<u8>>,
    pub reply_ciphertext: Option<Vec<u8>>,
    pub expires_at_ms: u64,
}

#[derive(Default)]
pub(crate) struct PairingStore {
    entries: HashMap<String, PairingEntry>,
}

impl PairingStore {
    pub fn prune(&mut self, now: u64) {
        self.entries.retain(|_, e| e.expires_at_ms > now);
    }
}

/// Companion/browser posts its AES-GCM encrypted device authorization request (`POST /v1/pairing/{session_id}`).
pub(crate) async fn post_pairing_request(
    State(state): State<Arc<RelayState>>,
    Path(session_id): Path<String>,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&session_id, 32)
        || body.is_empty()
        || body.len() > MAX_PAIRING_PAYLOAD_BYTES
    {
        return StatusCode::BAD_REQUEST;
    }
    let now = now_ms();
    let Ok(mut store) = state.pairing_store.lock() else {
        return StatusCode::SERVICE_UNAVAILABLE;
    };
    store.prune(now);
    if let Some(existing) = store.entries.get(&session_id) {
        if existing.request_ciphertext.is_some() {
            return StatusCode::CONFLICT;
        }
    } else if store.entries.len() >= MAX_PAIRING_SESSIONS {
        return StatusCode::TOO_MANY_REQUESTS;
    }
    let entry = store.entries.entry(session_id).or_insert(PairingEntry {
        request_ciphertext: None,
        reply_ciphertext: None,
        expires_at_ms: now.saturating_add(PAIRING_TTL_MS),
    });
    entry.request_ciphertext = Some(body.to_vec());
    StatusCode::CREATED
}

/// Phone polls for companion's encrypted pairing request (`GET /v1/pairing/{session_id}`).
pub(crate) async fn get_pairing_request(
    State(state): State<Arc<RelayState>>,
    Path(session_id): Path<String>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&session_id, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let now = now_ms();
    let Ok(mut store) = state.pairing_store.lock() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    store.prune(now);
    match store.entries.get(&session_id).and_then(|e| e.request_ciphertext.clone()) {
        Some(bytes) => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/octet-stream")],
            bytes,
        )
            .into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}

/// Phone posts encrypted approval/authorization reply (`POST /v1/pairing/{session_id}/reply`).
pub(crate) async fn post_pairing_reply(
    State(state): State<Arc<RelayState>>,
    Path(session_id): Path<String>,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&session_id, 32)
        || body.is_empty()
        || body.len() > MAX_PAIRING_PAYLOAD_BYTES
    {
        return StatusCode::BAD_REQUEST;
    }
    let now = now_ms();
    let Ok(mut store) = state.pairing_store.lock() else {
        return StatusCode::SERVICE_UNAVAILABLE;
    };
    store.prune(now);
    let Some(entry) = store.entries.get_mut(&session_id) else {
        return StatusCode::NOT_FOUND;
    };
    if entry.reply_ciphertext.is_some() {
        return StatusCode::CONFLICT;
    }
    entry.reply_ciphertext = Some(body.to_vec());
    // Scrub request once replied
    entry.request_ciphertext = None;
    StatusCode::CREATED
}

/// Companion/browser polls for phone's encrypted authorization reply (`GET /v1/pairing/{session_id}/reply`).
pub(crate) async fn get_pairing_reply(
    State(state): State<Arc<RelayState>>,
    Path(session_id): Path<String>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&session_id, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let now = now_ms();
    let Ok(mut store) = state.pairing_store.lock() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    store.prune(now);
    match store.entries.get(&session_id).and_then(|e| e.reply_ciphertext.clone()) {
        Some(bytes) => {
            // Single-use delivery: remove session once companion fetches the reply
            store.entries.remove(&session_id);
            (
                StatusCode::OK,
                [(header::CONTENT_TYPE, "application/octet-stream")],
                bytes,
            )
                .into_response()
        }
        None => StatusCode::NOT_FOUND.into_response(),
    }
}
