//! Versioned encrypted application event envelope for Haydn.
//!
//! Security boundary:
//! - Coppice encrypts and authenticates the opaque payload bytes and supplies the
//!   verified `sender` Coppice member ID (resolved via verified `GroupDeviceBinding`).
//! - This envelope MUST NEVER carry a trusted author identity claim.
//! - Logical `event_id` (16 random bytes / 32-char hex) enables deterministic
//!   cross-device deduplication and reply/reaction/edit/delete targeting without
//!   exposing any cross-chat linkage.

use crate::constants::{
    EVENT_ENVELOPE_VERSION, HAYDN_MAX_TEXT_BODY_BYTES, HAYDN_MAX_TRANSPORT_EVENT_BYTES,
    MAX_INTRO_TEXT_BYTES,
};
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Errors validating or decoding a Haydn application event envelope.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum EventError {
    /// Unsupported envelope schema version.
    #[error("unsupported event envelope version: {0}")]
    UnsupportedVersion(u16),
    /// Event JSON encoding/decoding failed.
    #[error("malformed event envelope: {0}")]
    Malformed(String),
    /// Semantic rule violated (e.g. empty text, oversized intro, invalid target).
    #[error("invalid event payload: {0}")]
    InvalidPayload(String),
}

/// Logical 128-bit event identifier (random per event, hex-encoded on wire).
pub type EventId = [u8; 16];

/// Versioned Haydn application event stored inside Coppice encrypted plaintext.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HaydnEvent {
    /// Schema version (currently `1`).
    pub version: u16,
    /// Random 16-byte logical event ID (32-char lowercase hex).
    #[serde(with = "hex_id16")]
    pub event_id: EventId,
    /// Sender wall-clock creation timestamp in Unix milliseconds (informational only;
    /// never trusted for security ordering or expiry without clock sanity checks).
    pub created_at_ms: u64,
    /// Optional authenticated absolute expiration deadline (Unix ms, fixed at first send).
    /// NOTE: Disappearing message UI remains gated until `coppice-client` supports
    /// canonical local SQLite purge (P0.4 Gate a).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expires_at_ms: Option<u64>,
    /// Event body.
    pub kind: EventKind,
}

/// Application payload variants carried inside a `HaydnEvent`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum EventKind {
    /// Plain UTF-8 chat message, optionally replying to a target `event_id` in the same chat.
    Text {
        body: String,
        #[serde(default, skip_serializing_if = "Option::is_none", with = "opt_hex_id16")]
        reply_to: Option<EventId>,
    },
    /// Private first-contact introduction (strictly capped at 512 bytes UTF-8, text-only).
    Introduction { body: String },
    /// Single-emoji reaction (one per account per target message; `None` removes reaction).
    Reaction {
        #[serde(with = "hex_id16")]
        target_id: EventId,
        emoji: Option<String>,
    },
    /// Tap-to-record Opus voice note reference (bytes delivered via iroh/relay/Sia, never Quilibrium).
    VoiceNote {
        duration_ms: u32,
        waveform: Vec<u8>,
        object_ref: EncryptedMediaRef,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        caption: Option<String>,
    },
    /// Encrypted attachment card (PDF, image, ZIP, etc.).
    FileCard {
        display_name: String,
        mime_type: String,
        size_bytes: u64,
        object_ref: EncryptedMediaRef,
    },
    /// Author-only edit of an earlier text message (ordered by monotonic revision then event_id).
    Edit {
        #[serde(with = "hex_id16")]
        target_id: EventId,
        revision: u32,
        new_body: String,
    },
    /// Request everyone in the chat to delete a prior message (best-effort; recipients may retain copies).
    DeleteForEveryone {
        #[serde(with = "hex_id16")]
        target_id: EventId,
    },
    /// Authenticated device delivery receipt (distinct from upload ack and read receipt).
    DeliveryReceipt {
        #[serde(with = "hex_id16")]
        target_id: EventId,
    },
    /// Opt-in read receipt (only sent when user enables read receipts).
    ReadReceipt {
        #[serde(with = "hex_id16")]
        target_id: EventId,
    },
    /// End-to-end encrypted WebRTC call offer (carried inside Coppice; relay never sees SDP).
    CallOffer {
        #[serde(with = "hex_id16")]
        call_id: EventId,
        video: bool,
        relay_only: bool,
        sdp: String,
    },
    /// End-to-end encrypted WebRTC call answer.
    CallAnswer {
        #[serde(with = "hex_id16")]
        call_id: EventId,
        video: bool,
        relay_only: bool,
        sdp: String,
    },
    /// End-to-end encrypted WebRTC ICE candidate (host/srflx filtered when `relay_only = true`).
    CallIce {
        #[serde(with = "hex_id16")]
        call_id: EventId,
        sdp_mid: String,
        sdp_mline_index: u32,
        candidate: String,
    },
    /// End-to-end encrypted call termination / decline / busy signal.
    CallEnd {
        #[serde(with = "hex_id16")]
        call_id: EventId,
        reason: String,
    },
    /// End-to-end encrypted small-group envelope (2..8 members) tunneled over pairwise verified Coppice channels.
    GroupSync {
        group_id: String,
        action: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        owner_account: Option<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        member_accounts: Vec<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        member_names: Vec<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        payload_json: Option<String>,
    },
}

/// Opaque client-encrypted media descriptor (direct iroh, operator relay, or 7-day Sia renter).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EncryptedMediaRef {
    /// Transport hint (`iroh`, `relay`, `sia`).
    pub transport: String,
    /// Random opaque object identifier (64-char lowercase hex, never a plaintext filename).
    pub object_id: String,
    /// 32-byte client-side AEAD content key (64-char lowercase hex).
    pub key_hex: String,
    /// 32-byte SHA-256 digest of the ciphertext bytes (64-char lowercase hex).
    pub ciphertext_sha256_hex: String,
    /// Optional expiry timestamp in Unix ms (e.g., 7 days for Sia offline objects).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expires_at_ms: Option<u64>,
    /// Optional operator mirror base URLs (e.g. `["https://op1.haydn.chat", "https://op2.haydn.chat"]`)
    /// so voice notes and offline files fail over seamlessly across independent Sia operators.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub mirrors: Vec<String>,
}

impl EncryptedMediaRef {
    /// Validate media descriptor bounds and hex formats (Audit M-01 / M-06).
    pub fn validate(&self) -> Result<(), EventError> {
        if !matches!(self.transport.as_str(), "iroh" | "relay" | "sia") {
            return Err(EventError::InvalidPayload(
                "media transport must be iroh, relay, or sia".into(),
            ));
        }
        if !is_hex64(&self.object_id) {
            return Err(EventError::InvalidPayload(
                "media object_id must be 64 lowercase hex chars".into(),
            ));
        }
        if !is_hex64(&self.key_hex) {
            return Err(EventError::InvalidPayload(
                "media key_hex must be 64 lowercase hex chars".into(),
            ));
        }
        if !is_hex64(&self.ciphertext_sha256_hex) {
            return Err(EventError::InvalidPayload(
                "media ciphertext_sha256_hex must be 64 lowercase hex chars".into(),
            ));
        }
        if self.mirrors.len() > 4 {
            return Err(EventError::InvalidPayload(
                "media mirrors list cannot exceed 4 entries".into(),
            ));
        }
        for url in &self.mirrors {
            if !is_valid_mirror_url(url) {
                return Err(EventError::InvalidPayload(
                    "invalid media mirror operator URL".into(),
                ));
            }
        }
        Ok(())
    }
}

fn is_valid_mirror_url(raw: &str) -> bool {
    // Audit R3-L02 / L-05 / R8-M13: match Kotlin `isValidOperatorOriginUrl` strictly (origin-only, bracketed IPv6, valid port 1..=65535)
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty()
        || trimmed.len() > 128
        || trimmed.contains('?')
        || trimmed.contains('#')
        || trimmed.contains('@')
    {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    let (https, rest) = if let Some(r) = lower.strip_prefix("https://") {
        (true, r)
    } else if let Some(r) = lower.strip_prefix("http://") {
        (false, r)
    } else {
        return false;
    };
    if rest.contains('/') {
        return false; // Origin only (no path confusion)
    }
    let (host, port_opt, is_ipv6) = if let Some(after_open) = rest.strip_prefix('[') {
        let Some(close_idx) = after_open.find(']') else {
            return false;
        };
        let ipv6_inner = &after_open[..close_idx];
        if ipv6_inner.parse::<std::net::Ipv6Addr>().is_err() {
            return false;
        }
        let suffix = &after_open[close_idx + 1..];
        let port_opt = if suffix.is_empty() {
            None
        } else if let Some(p) = suffix.strip_prefix(':') {
            Some(p)
        } else {
            return false;
        };
        (&rest[..close_idx + 2], port_opt, true)
    } else {
        if rest.contains('[') || rest.contains(']') {
            return false;
        }
        let mut parts = rest.split(':');
        let h = parts.next().unwrap_or("");
        let p = parts.next();
        if parts.next().is_some() {
            return false; // unbracketed IPv6 rejected
        }
        (h, p, false)
    };
    if let Some(port_str) = port_opt {
        // Audit Neon/Codex R13-L01: require strictly unsigned ASCII decimal digits (reject +443!)
        if port_str.is_empty()
            || port_str.len() > 5
            || !port_str.bytes().all(|b| b.is_ascii_digit())
        {
            return false;
        }
        let Ok(port) = port_str.parse::<u16>() else {
            return false;
        };
        if port == 0 {
            return false;
        }
    }
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') || host.contains("..") {
        return false;
    }
    if https {
        if is_ipv6 {
            true
        } else {
            let labels: Vec<&str> = host.split('.').collect();
            let valid_labels = labels.iter().all(|lbl| {
                !lbl.is_empty()
                    && lbl.len() <= 63
                    && !lbl.starts_with('-')
                    && !lbl.ends_with('-')
                    && lbl
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b == b'-')
            });
            if !valid_labels {
                false
            } else if labels
                .last()
                .is_some_and(|tld| tld.bytes().all(|b| b.is_ascii_digit()))
            {
                // All-numeric TLD MUST be a valid 4-octet IPv4 address (reject 999.999.999.999)
                labels.len() == 4
                    && labels.iter().all(|o| {
                        !o.is_empty()
                            && o.len() <= 3
                            && o.bytes().all(|b| b.is_ascii_digit())
                            && o.parse::<u8>().is_ok()
                    })
            } else {
                true
            }
        }
    } else {
        // Audit Codex R9-M14: matches Kotlin canonicalizeOperatorOriginUrl & Android debug network_security_config.xml
        host == "10.0.2.2" || host == "127.0.0.1" || host == "localhost"
    }
}

fn is_hex64(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// Magic header for fixed-size bucket-padded HaydnEvent envelopes (`HPD1` + 4-byte BE JSON len + JSON + 0x00 pad).
pub const EVENT_PAD_MAGIC: [u8; 4] = *b"HPD1";
/// Fixed plaintext size buckets (bytes) so relays cannot distinguish short replies from medium messages.
pub const EVENT_PAD_BUCKETS: [usize; 4] = [512, 2048, 8192, HAYDN_MAX_TRANSPORT_EVENT_BYTES];

fn pad_event_json(json_bytes: &[u8]) -> Result<Vec<u8>, EventError> {
    let total_needed = 8usize.saturating_add(json_bytes.len());
    let Some(&bucket) = EVENT_PAD_BUCKETS.iter().find(|&&b| b >= total_needed) else {
        return Err(EventError::InvalidPayload(format!(
            "encoded event ({} B) exceeds transport ceiling ({HAYDN_MAX_TRANSPORT_EVENT_BYTES} B)",
            json_bytes.len()
        )));
    };
    let mut out = vec![0u8; bucket];
    out[..4].copy_from_slice(&EVENT_PAD_MAGIC);
    out[4..8].copy_from_slice(&(json_bytes.len() as u32).to_be_bytes());
    out[8..8 + json_bytes.len()].copy_from_slice(json_bytes);
    Ok(out)
}

fn unpad_event_json(bytes: &[u8]) -> Result<&[u8], EventError> {
    if bytes.len() >= 8 && bytes[..4] == EVENT_PAD_MAGIC {
        if !EVENT_PAD_BUCKETS.contains(&bytes.len()) {
            return Err(EventError::Malformed(format!(
                "padded event size ({} B) is not a canonical bucket",
                bytes.len()
            )));
        }
        let json_len = u32::from_be_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]) as usize;
        let end = 8usize.saturating_add(json_len);
        if json_len == 0 || end > bytes.len() {
            return Err(EventError::Malformed("invalid padded event length".into()));
        }
        if bytes[end..].iter().any(|&b| b != 0) {
            return Err(EventError::Malformed("non-zero event padding bytes".into()));
        }
        return Ok(&bytes[8..end]);
    }
    // Backwards-compatible legacy unpadded UTF-8 JSON envelope
    Ok(bytes)
}

impl HaydnEvent {
    /// Construct a new v1 text message event.
    pub fn text(event_id: EventId, created_at_ms: u64, body: impl Into<String>) -> Self {
        Self {
            version: EVENT_ENVELOPE_VERSION,
            event_id,
            created_at_ms,
            expires_at_ms: None,
            kind: EventKind::Text {
                body: body.into(),
                reply_to: None,
            },
        }
    }

    /// Validate invariants and encode to fixed-size bucket-padded UTF-8 JSON bytes for Coppice encryption.
    pub fn encode(&self) -> Result<Vec<u8>, EventError> {
        self.validate()?;
        let encoded = serde_json::to_vec(self).map_err(|e| EventError::Malformed(e.to_string()))?;
        pad_event_json(&encoded)
    }

    /// Decode and validate a decrypted Coppice payload into a `HaydnEvent` (supports both
    /// `HPD1` bucket-padded payloads and legacy unpadded JSON).
    /// Enforces `HAYDN_MAX_TRANSPORT_EVENT_BYTES` (32 KiB) BEFORE JSON parsing (Audit R8-L03).
    pub fn decode(bytes: &[u8]) -> Result<Self, EventError> {
        if bytes.len() > HAYDN_MAX_TRANSPORT_EVENT_BYTES {
            return Err(EventError::InvalidPayload(format!(
                "wire event ({} B) exceeds transport ceiling ({HAYDN_MAX_TRANSPORT_EVENT_BYTES} B)",
                bytes.len()
            )));
        }
        let json_slice = unpad_event_json(bytes)?;
        let ev: Self =
            serde_json::from_slice(json_slice).map_err(|e| EventError::Malformed(e.to_string()))?;
        ev.validate()?;
        Ok(ev)
    }

    /// Validate version and payload bounds.
    pub fn validate(&self) -> Result<(), EventError> {
        if self.version != EVENT_ENVELOPE_VERSION {
            return Err(EventError::UnsupportedVersion(self.version));
        }
        if self.event_id == [0u8; 16] {
            return Err(EventError::InvalidPayload(
                "event_id must be non-zero".into(),
            ));
        }
        match &self.kind {
            EventKind::Text { body, reply_to } => {
                if body.is_empty() || body.len() > HAYDN_MAX_TEXT_BODY_BYTES {
                    return Err(EventError::InvalidPayload(format!(
                        "text body must be 1..={HAYDN_MAX_TEXT_BODY_BYTES} bytes"
                    )));
                }
                if let Some(target) = reply_to {
                    if *target == [0u8; 16] {
                        return Err(EventError::InvalidPayload(
                            "text reply_to must be non-zero".into(),
                        ));
                    }
                }
            }
            EventKind::Introduction { body } => {
                if body.is_empty() || body.len() > MAX_INTRO_TEXT_BYTES {
                    return Err(EventError::InvalidPayload(format!(
                        "introduction must be 1..={MAX_INTRO_TEXT_BYTES} bytes"
                    )));
                }
            }
            EventKind::Reaction { target_id, emoji } => {
                if *target_id == [0u8; 16] {
                    return Err(EventError::InvalidPayload(
                        "reaction target_id must be non-zero".into(),
                    ));
                }
                if let Some(e) = emoji {
                    if e.is_empty() || e.len() > 32 {
                        return Err(EventError::InvalidPayload(
                            "reaction emoji must be 1..=32 bytes".into(),
                        ));
                    }
                }
            }
            EventKind::Edit {
                target_id,
                revision,
                new_body,
            } => {
                if *target_id == [0u8; 16] || *revision == 0 {
                    return Err(EventError::InvalidPayload(
                        "edit requires non-zero target_id and positive revision".into(),
                    ));
                }
                if new_body.is_empty() || new_body.len() > HAYDN_MAX_TEXT_BODY_BYTES {
                    return Err(EventError::InvalidPayload(format!(
                        "edit body must be 1..={HAYDN_MAX_TEXT_BODY_BYTES} bytes"
                    )));
                }
            }
            EventKind::VoiceNote {
                duration_ms,
                waveform,
                object_ref,
                caption,
            } => {
                if *duration_ms == 0 || *duration_ms > 30 * 60 * 1000 {
                    return Err(EventError::InvalidPayload(
                        "voice note duration_ms must be 1..=1800000".into(),
                    ));
                }
                if waveform.len() > 256 {
                    return Err(EventError::InvalidPayload(
                        "voice note waveform cannot exceed 256 samples".into(),
                    ));
                }
                if let Some(c) = caption {
                    if c.len() > 2048 {
                        return Err(EventError::InvalidPayload(
                            "voice note caption exceeds 2048 bytes".into(),
                        ));
                    }
                }
                object_ref.validate()?;
            }
            EventKind::FileCard {
                display_name,
                mime_type,
                size_bytes,
                object_ref,
            } => {
                if display_name.is_empty()
                    || display_name == "."
                    || display_name.len() > 255
                    || display_name.contains('/')
                    || display_name.contains('\\')
                    || display_name.contains('\0')
                    || display_name.contains("..")
                    || display_name.chars().any(|c| {
                        c.is_control()
                            || matches!(
                                c,
                                '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{200E}' | '\u{200F}'
                            )
                    })
                    || mime_type.is_empty()
                    || mime_type.len() > 128
                    || *size_bytes == 0
                {
                    return Err(EventError::InvalidPayload(
                        "file card requires safe display_name, mime_type, and non-zero size".into(),
                    ));
                }
                object_ref.validate()?;
            }
            EventKind::DeleteForEveryone { target_id }
            | EventKind::DeliveryReceipt { target_id }
            | EventKind::ReadReceipt { target_id } => {
                if *target_id == [0u8; 16] {
                    return Err(EventError::InvalidPayload(
                        "target_id must be non-zero".into(),
                    ));
                }
            }
            EventKind::CallOffer { call_id, sdp, .. }
            | EventKind::CallAnswer { call_id, sdp, .. } => {
                if *call_id == [0u8; 16] || sdp.is_empty() || sdp.len() > HAYDN_MAX_TEXT_BODY_BYTES {
                    return Err(EventError::InvalidPayload(format!(
                        "call offer/answer requires non-zero call_id and 1..={HAYDN_MAX_TEXT_BODY_BYTES} B SDP"
                    )));
                }
            }
            EventKind::CallIce {
                call_id,
                candidate,
                sdp_mid,
                ..
            } => {
                if *call_id == [0u8; 16]
                    || candidate.is_empty()
                    || candidate.len() > 4096
                    || sdp_mid.len() > 128
                {
                    return Err(EventError::InvalidPayload(
                        "call ICE requires non-zero call_id, 1..=4096 B candidate, and <= 128 B sdp_mid".into(),
                    ));
                }
            }
            EventKind::CallEnd { call_id, reason } => {
                if *call_id == [0u8; 16] || reason.is_empty() || reason.len() > 64 {
                    return Err(EventError::InvalidPayload(
                        "call end requires non-zero call_id and reason".into(),
                    ));
                }
            }
            EventKind::GroupSync {
                group_id,
                action,
                title,
                owner_account,
                member_accounts,
                member_names,
                payload_json,
            } => {
                if !is_hex64(group_id)
                    || !matches!(action.as_str(), "create" | "message" | "call" | "leave")
                {
                    return Err(EventError::InvalidPayload(
                        "group_sync requires 64-hex group_id and valid action".into(),
                    ));
                }
                if let Some(t) = title {
                    if t.trim().is_empty() || t.len() > 64 {
                        return Err(EventError::InvalidPayload("invalid group title".into()));
                    }
                }
                if let Some(o) = owner_account {
                    if !is_hex64(o) {
                        return Err(EventError::InvalidPayload("invalid group owner_account".into()));
                    }
                }
                if member_accounts.len() > 8
                    || member_names.len() > 8
                    || member_accounts.iter().any(|a| !is_hex64(a))
                {
                    return Err(EventError::InvalidPayload(
                        "small groups support at most 8 verified members".into(),
                    ));
                }
                if let Some(p) = payload_json {
                    if p.len() > HAYDN_MAX_TEXT_BODY_BYTES {
                        return Err(EventError::InvalidPayload("group payload too large".into()));
                    }
                }
            }
        }
        Ok(())
    }
}

mod hex_id16 {
    use serde::{de, Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(val: &[u8; 16], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&hex::encode(val))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<[u8; 16], D::Error> {
        let raw = String::deserialize(d)?;
        // Audit R4-L01: canonical lowercase 32-char hex matching KMP HaydnEvent.kt!
        if raw.len() != 32 || !raw.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
            return Err(de::Error::custom("expected 32-char lowercase hex id"));
        }
        let bytes = hex::decode(&raw).map_err(de::Error::custom)?;
        bytes
            .try_into()
            .map_err(|_| de::Error::custom("expected 16-byte hex id"))
    }
}

mod opt_hex_id16 {
    use serde::{de, Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(val: &Option<[u8; 16]>, s: S) -> Result<S::Ok, S::Error> {
        match val {
            Some(id) => s.serialize_some(&hex::encode(id)),
            None => s.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<[u8; 16]>, D::Error> {
        let opt = Option::<String>::deserialize(d)?;
        match opt {
            None => Ok(None),
            Some(raw) => {
                if raw.len() != 32 || !raw.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
                    return Err(de::Error::custom("expected 32-char lowercase hex id"));
                }
                let bytes = hex::decode(&raw).map_err(de::Error::custom)?;
                let arr: [u8; 16] = bytes
                    .try_into()
                    .map_err(|_| de::Error::custom("expected 16-byte hex id"))?;
                Ok(Some(arr))
            }
        }
    }
}
