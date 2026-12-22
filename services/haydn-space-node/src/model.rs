use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const PERM_READ: u64 = 1 << 0;
pub const PERM_SEND: u64 = 1 << 1;
pub const PERM_MANAGE_MESSAGES: u64 = 1 << 2;
pub const PERM_BAN_MEMBERS: u64 = 1 << 3;
pub const PERM_MANAGE_CHANNELS: u64 = 1 << 4;
pub const PERM_MANAGE_ROLES: u64 = 1 << 5;
pub const PERM_ADMIN: u64 = 1 << 6;

pub const DEFAULT_MEMBER_PERMS: u64 = PERM_READ | PERM_SEND;
pub const DEFAULT_MOD_PERMS: u64 =
    PERM_READ | PERM_SEND | PERM_MANAGE_MESSAGES | PERM_BAN_MEMBERS | PERM_MANAGE_CHANNELS;
pub const DEFAULT_OWNER_PERMS: u64 = PERM_READ
    | PERM_SEND
    | PERM_MANAGE_MESSAGES
    | PERM_BAN_MEMBERS
    | PERM_MANAGE_CHANNELS
    | PERM_MANAGE_ROLES
    | PERM_ADMIN;

/// Honest per-channel privacy tier enforcing Haydn's `privacyClaims` rule.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ChannelPrivacyTier {
    PublicSigned,
    MembersOnly,
    PrivateVault,
}

impl ChannelPrivacyTier {
    pub fn e2ee_active(self) -> bool {
        matches!(self, Self::PrivateVault)
    }

    pub fn honest_privacy_label(self) -> &'static str {
        match self {
            Self::PublicSigned => {
                "Public. Signed by author. Members and hosting server can read messages."
            }
            Self::MembersOnly => {
                "Members only. Hosting server enforces access and can read messages."
            }
            Self::PrivateVault => "Private vault. End-to-end encrypted for approved devices.",
        }
    }
}

/// Hosted Spaces support Text and Audio-Only Stage channels (video is excluded on hosted Spaces).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SpaceChannelKind {
    Text,
    AudioStage,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceRole {
    pub role_id: String,
    pub name: String,
    pub permissions: u64,
    pub position: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceChannelDef {
    pub channel_id: String,
    pub name: String,
    pub topic: String,
    pub kind: SpaceChannelKind,
    pub privacy_tier: ChannelPrivacyTier,
    pub min_read_perm: u64,
    pub min_send_perm: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub coppice_group_id_hex: Option<String>,
    pub slow_mode_secs: u32,
}

/// Versioned, hash-linked Space control document anchored on Quilibrium (Zero-SPOF Option 2b+).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceManifest {
    pub space_id: String,
    pub name: String,
    pub description: String,
    pub invite_code: String,
    pub manifest_revision: u64,
    pub previous_manifest_hash: String,
    pub founder_account_hex: String,
    pub admin_accounts: Vec<String>,
    pub approval_threshold: u32,
    /// Ordered failover hub origins [Primary, Backup 1, Backup 2] resolved via Quilibrium.
    pub active_hubs: Vec<String>,
    pub roles: Vec<SpaceRole>,
    pub channels: Vec<SpaceChannelDef>,
    pub membership_root_hex: String,
    pub revocation_root_hex: String,
    pub member_count: u64,
    pub updated_at_ms: u64,
}

impl SpaceManifest {
    /// Audit H-09: include `previous_manifest_hash` in the canonical hash so every revision
    /// transitively commits to the full preceding manifest history!
    pub fn canonical_hash_hex(&self) -> String {
        let bytes = serde_json::to_vec(self).unwrap_or_default();
        let mut h = Sha256::new();
        h.update(b"haydn.space.manifest.v2|");
        h.update(&bytes);
        hex::encode(h.finalize())
    }

    /// Phase 7 (Audit H-A1): Deterministic, length-prefixed binary SHA-256 digest of the Space
    /// control plane (`haydn.space.anchor.v2|`), identical byte-for-byte between Rust and KMP.
    /// Commits to ALL security-relevant fields including ordered `active_hubs`, `roles`, `channels`
    /// (privacy tiers, permission masks, Coppice group ID, slow mode), `name`, and `description`.
    /// Excludes private `invite_code` so public verifiers & standby hubs verify the exact same root!
    pub fn anchor_digest_hex(&self) -> String {
        fn push_field(h: &mut Sha256, bytes: &[u8]) {
            h.update((bytes.len() as u32).to_be_bytes());
            h.update(bytes);
        }
        let mut admins = self.admin_accounts.clone();
        admins.sort();
        let mut roles = self.roles.clone();
        roles.sort_by(|a, b| a.role_id.cmp(&b.role_id));
        let mut channels = self.channels.clone();
        channels.sort_by(|a, b| a.channel_id.cmp(&b.channel_id));

        let mut h = Sha256::new();
        h.update(b"haydn.space.anchor.v2|");
        push_field(&mut h, self.space_id.as_bytes());
        push_field(&mut h, self.name.as_bytes());
        push_field(&mut h, self.description.as_bytes());
        push_field(&mut h, self.manifest_revision.to_string().as_bytes());
        push_field(&mut h, self.previous_manifest_hash.as_bytes());
        push_field(&mut h, self.founder_account_hex.as_bytes());
        push_field(&mut h, (admins.len() as u32).to_string().as_bytes());
        for a in &admins {
            push_field(&mut h, a.as_bytes());
        }
        push_field(&mut h, self.approval_threshold.to_string().as_bytes());
        // Preserve failover priority order of active_hubs!
        push_field(&mut h, (self.active_hubs.len() as u32).to_string().as_bytes());
        for hub in &self.active_hubs {
            push_field(&mut h, hub.as_bytes());
        }
        push_field(&mut h, (roles.len() as u32).to_string().as_bytes());
        for r in &roles {
            push_field(&mut h, r.role_id.as_bytes());
            push_field(&mut h, r.name.as_bytes());
            push_field(&mut h, r.permissions.to_string().as_bytes());
            push_field(&mut h, r.position.to_string().as_bytes());
        }
        push_field(&mut h, (channels.len() as u32).to_string().as_bytes());
        for ch in &channels {
            let kind = match ch.kind {
                SpaceChannelKind::Text => "text",
                SpaceChannelKind::AudioStage => "audio_stage",
            };
            let tier = match ch.privacy_tier {
                ChannelPrivacyTier::PublicSigned => "public_signed",
                ChannelPrivacyTier::MembersOnly => "members_only",
                ChannelPrivacyTier::PrivateVault => "private_vault",
            };
            push_field(&mut h, ch.channel_id.as_bytes());
            push_field(&mut h, ch.name.as_bytes());
            push_field(&mut h, ch.topic.as_bytes());
            push_field(&mut h, kind.as_bytes());
            push_field(&mut h, tier.as_bytes());
            push_field(&mut h, ch.min_read_perm.to_string().as_bytes());
            push_field(&mut h, ch.min_send_perm.to_string().as_bytes());
            push_field(
                &mut h,
                ch.coppice_group_id_hex.as_deref().unwrap_or("").as_bytes(),
            );
            push_field(&mut h, ch.slow_mode_secs.to_string().as_bytes());
        }
        push_field(&mut h, self.membership_root_hex.as_bytes());
        push_field(&mut h, self.revocation_root_hex.as_bytes());
        push_field(&mut h, self.member_count.to_string().as_bytes());
        hex::encode(h.finalize())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceMemberRecord {
    pub account_id_hex: String,
    pub display_name: String,
    pub role_ids: Vec<String>,
    pub joined_at_ms: u64,
    pub banned: bool,
}

impl SpaceMemberRecord {
    /// Audit H-06: length-prefixed canonical encoding prevents delimiter collisions
    /// (e.g., `display_name = "Alice|admin"` can NEVER collide with `role_ids = ["admin"]`).
    pub fn leaf_hash(&self) -> [u8; 32] {
        let mut sorted_roles = self.role_ids.clone();
        sorted_roles.sort();
        let roles_joined = sorted_roles.join(",");
        let mut h = Sha256::new();
        h.update(b"haydn.space.member.v2|");
        for field in [
            self.account_id_hex.as_bytes(),
            self.display_name.as_bytes(),
            roles_joined.as_bytes(),
            if self.banned { b"1".as_slice() } else { b"0".as_slice() },
        ] {
            h.update((field.len() as u32).to_be_bytes());
            h.update(field);
        }
        h.finalize().into()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MerkleMembershipProof {
    pub space_id: String,
    pub membership_root_hex: String,
    pub leaf_index: usize,
    pub total_leaves: usize,
    pub siblings_hex: Vec<String>,
    pub member: SpaceMemberRecord,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChannelEvent {
    pub seq: u64,
    pub space_id: String,
    pub channel_id: String,
    pub event_id: String,
    pub author_account_hex: String,
    pub author_name: String,
    pub author_role_ids: Vec<String>,
    pub created_at_ms: u64,
    pub body: String,
    pub privacy_tier: ChannelPrivacyTier,
    #[serde(default)]
    pub author_signature_hex: String,
    #[serde(default)]
    pub signature_verified: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to_event_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub edited_at_ms: Option<u64>,
    #[serde(default)]
    pub deleted: bool,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default)]
    pub reactions: std::collections::BTreeMap<String, Vec<String>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceDigestEntry {
    pub space_id: String,
    pub channel_id: String,
    pub latest_seq: u64,
    pub unread_count: u64,
    pub latest_preview: String,
    pub latest_at_ms: u64,
}

/// Role inside a Large Audio Stage (up to 8 speakers, up to 1,000 listeners).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VoiceStageRole {
    #[default]
    Speaker,
    Listener,
}

/// Live Audio-Only VC / Stage participant state (strictly audio-only on hosted Spaces; never video).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VoiceParticipant {
    pub account_id_hex: String,
    pub display_name: String,
    pub muted: bool,
    pub speaking: bool,
    pub joined_at_ms: u64,
    #[serde(default)]
    pub role: VoiceStageRole,
    #[serde(default)]
    pub hand_raised: bool,
    #[serde(default)]
    pub muted_by_mod: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceVoiceSnapshot {
    pub space_id: String,
    pub channels: std::collections::BTreeMap<String, Vec<VoiceParticipant>>,
}
