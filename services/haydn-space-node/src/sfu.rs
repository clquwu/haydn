use crate::model::VoiceStageRole;
use base64::Engine as _;
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha2::Sha256;

type HmacSha256 = Hmac<Sha256>;

pub const MAX_STAGE_SPEAKERS: usize = 8;
pub const MAX_STAGE_PARTICIPANTS: usize = 1000;
const SFU_TOKEN_TTL_SECS: u64 = 5 * 60;

#[derive(Debug, Clone)]
pub struct SfuConfig {
    pub sfu_url: String,
    pub api_key: String,
    pub api_secret: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StageSfuGrant {
    /// `"sfu"` when an external Audio-Only SFU (LiveKit / Str0m) is configured, else `"mesh"`.
    pub mode: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sfu_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub token: Option<String>,
    pub room_name: String,
    pub role: VoiceStageRole,
    pub can_publish_audio: bool,
    /// Hosted Spaces are strictly audio-only: NEVER true!
    pub can_publish_video: bool,
    pub speaker_limit: usize,
    pub listener_limit: usize,
    pub expires_at_ms: u64,
}

/// Issue an audio-only LiveKit/Str0m-compatible HS256 JWT grant for Large Audio Stages (up to 1,000 listeners).
/// Strictly restricts `canPublishSources: ["microphone"]` and `canPublishData: false` (zero video!).
#[allow(clippy::too_many_arguments)]
pub fn issue_audio_only_sfu_grant(
    cfg: Option<&SfuConfig>,
    space_id: &str,
    channel_id: &str,
    account_id_hex: &str,
    display_name: &str,
    role: VoiceStageRole,
    muted_by_mod: bool,
    now_ms: u64,
) -> StageSfuGrant {
    // Use ':' (disallowed by `valid_id`) so room names can never collide across Space/channel pairs.
    let room_name = format!("haydn-space:{space_id}:{channel_id}");
    let can_publish_audio = role == VoiceStageRole::Speaker && !muted_by_mod;
    let now_secs = now_ms / 1000;
    let exp_secs = now_secs.saturating_add(SFU_TOKEN_TTL_SECS);
    let expires_at_ms = exp_secs.saturating_mul(1000);

    let Some(sfu) = cfg else {
        return StageSfuGrant {
            mode: "mesh".to_string(),
            sfu_url: None,
            token: None,
            room_name,
            role,
            can_publish_audio,
            can_publish_video: false,
            speaker_limit: MAX_STAGE_SPEAKERS,
            listener_limit: MAX_STAGE_PARTICIPANTS,
            expires_at_ms,
        };
    };

    let header_json = r#"{"alg":"HS256","typ":"JWT"}"#;
    let publish_sources: Vec<&str> = if can_publish_audio {
        vec!["microphone"]
    } else {
        vec![]
    };
    let claims = serde_json::json!({
        "iss": sfu.api_key,
        "sub": account_id_hex,
        "name": display_name,
        "nbf": now_secs,
        "exp": exp_secs,
        "video": {
            "room": room_name,
            "roomJoin": true,
            "canPublish": can_publish_audio,
            "canSubscribe": true,
            "canPublishData": false,
            "canPublishSources": publish_sources,
        }
    });
    let payload_json = serde_json::to_string(&claims).unwrap_or_default();
    let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD;
    let signing_input = format!(
        "{}.{}",
        b64.encode(header_json.as_bytes()),
        b64.encode(payload_json.as_bytes())
    );
    let mut mac =
        HmacSha256::new_from_slice(sfu.api_secret.as_bytes()).expect("HMAC accepts any key length");
    mac.update(signing_input.as_bytes());
    let sig = b64.encode(mac.finalize().into_bytes());
    let token = format!("{signing_input}.{sig}");

    StageSfuGrant {
        mode: "sfu".to_string(),
        sfu_url: Some(sfu.sfu_url.clone()),
        token: Some(token),
        room_name,
        role,
        can_publish_audio,
        can_publish_video: false,
        speaker_limit: MAX_STAGE_SPEAKERS,
        listener_limit: MAX_STAGE_PARTICIPANTS,
        expires_at_ms,
    }
}

/// Verify an HS256 SFU JWT issued by `issue_audio_only_sfu_grant` and return its decoded claims.
pub fn verify_audio_only_sfu_jwt(
    api_secret: &str,
    token: &str,
    now_secs: u64,
) -> Option<serde_json::Value> {
    let mut parts = token.split('.');
    let h = parts.next()?;
    let p = parts.next()?;
    let s = parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD;
    let sig_bytes = b64.decode(s).ok()?;
    let signing_input = format!("{h}.{p}");
    let mut mac = HmacSha256::new_from_slice(api_secret.as_bytes()).ok()?;
    mac.update(signing_input.as_bytes());
    mac.verify_slice(&sig_bytes).ok()?;
    let header_bytes = b64.decode(h).ok()?;
    let header: serde_json::Value = serde_json::from_slice(&header_bytes).ok()?;
    if header.get("alg").and_then(|v| v.as_str()) != Some("HS256") {
        return None;
    }
    let payload_bytes = b64.decode(p).ok()?;
    let claims: serde_json::Value = serde_json::from_slice(&payload_bytes).ok()?;
    let nbf = claims.get("nbf")?.as_u64()?;
    let exp = claims.get("exp")?.as_u64()?;
    if now_secs < nbf || now_secs >= exp {
        return None;
    }
    // Enforce strictly audio-only invariants even on verification.
    let video = claims.get("video")?;
    if video.get("roomJoin").and_then(|v| v.as_bool()) != Some(true) {
        return None;
    }
    if video.get("canPublishData").and_then(|v| v.as_bool()) != Some(false) {
        return None;
    }
    let can_publish = video.get("canPublish")?.as_bool()?;
    let sources = video.get("canPublishSources")?.as_array()?;
    if can_publish {
        if sources.is_empty() {
            return None;
        }
        for src in sources {
            if src.as_str() != Some("microphone") {
                return None;
            }
        }
    } else if !sources.is_empty() {
        return None;
    }
    Some(claims)
}
