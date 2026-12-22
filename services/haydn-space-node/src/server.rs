use crate::anchor::{
    canonical_anchor_body, encode_quil_anchor_frame, quil_topic_and_bloom, validate_anchor_fields,
    SpaceManifestAnchor,
};
use crate::auth::{canonicalize_origin_authority, origin_scoped_target, SessionAuth};
use crate::merkle::MembershipMerkleTree;
use crate::model::{
    ChannelEvent, ChannelPrivacyTier, MerkleMembershipProof, SpaceChannelDef, SpaceChannelKind,
    SpaceDigestEntry, SpaceManifest, SpaceMemberRecord, SpaceRole, SpaceVoiceSnapshot,
    VoiceParticipant, VoiceStageRole, DEFAULT_MEMBER_PERMS, DEFAULT_MOD_PERMS, DEFAULT_OWNER_PERMS,
    PERM_ADMIN, PERM_BAN_MEMBERS, PERM_MANAGE_CHANNELS, PERM_MANAGE_MESSAGES, PERM_MANAGE_ROLES,
    PERM_READ, PERM_SEND,
};
use crate::sfu::{
    issue_audio_only_sfu_grant, SfuConfig, StageSfuGrant, MAX_STAGE_PARTICIPANTS,
    MAX_STAGE_SPEAKERS,
};
use crate::storage::{EventOverlay, SegmentedChannelLog};
use axum::body::Bytes;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use base64::Engine as _;
use coppice_client::identity::{AccountStatement, RequestProof};
use haydn_core::constants::{
    HAYDN_DEPLOYMENT_BETA_V1, HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE,
};
use rand_core::{OsRng, RngCore};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::{broadcast, mpsc, RwLock, Semaphore};

const MAX_PROOF_HEADER_BYTES: usize = 8192;
const MAX_SESSION_BODY_BYTES: usize = 64 * 1024;
const MAX_NONCE_CACHE_ENTRIES: usize = 100_000;
const NONCE_TTL_SECS: u64 = 600;

#[derive(Clone)]
pub struct SpaceNodeConfig {
    pub operator: String,
    pub public_origin: String,
    pub data_dir: PathBuf,
    pub max_segment_bytes: u64,
    pub deployment_id: [u8; 32],
    pub allow_test_deployment: bool,
    /// Optional Audio-Only LiveKit / Str0m SFU bridge for 100-1,000+ listener Large Stages.
    pub sfu: Option<SfuConfig>,
    /// Optional explicitly configured local/approved Quilibrium node address (NEVER dials mainnet by default!).
    pub quil_node_addr: Option<String>,
    /// Optional pinned Quilibrium server libp2p PeerId (`Qm...`) for PQNoise authentication.
    pub quil_peer_id: Option<String>,
    /// Explicit opt-in required to dial non-loopback Quilibrium mainnet nodes (`AGENTS.md §4`).
    pub enable_mainnet_anchor_broadcast: bool,
}

impl SpaceNodeConfig {
    pub fn local_beta(
        operator: String,
        public_origin: String,
        data_dir: PathBuf,
        max_segment_bytes: u64,
    ) -> Self {
        Self {
            operator,
            public_origin,
            data_dir,
            max_segment_bytes,
            deployment_id: HAYDN_DEPLOYMENT_BETA_V1,
            allow_test_deployment: true,
            sfu: None,
            quil_node_addr: None,
            quil_peer_id: None,
            enable_mainnet_anchor_broadcast: false,
        }
    }
}

pub struct SpaceRuntime {
    pub manifest: SpaceManifest,
    pub members: BTreeMap<String, SpaceMemberRecord>,
    pub channels: HashMap<String, SegmentedChannelLog>,
    /// Zero-copy `Arc<ChannelEvent>` fanout per channel for active foreground viewers.
    pub fanout: HashMap<String, broadcast::Sender<Arc<ChannelEvent>>>,
    /// Live Audio-Only VC / Stage participants (`channel_id -> account_hex -> (conn_id, participant)`).
    pub voice_rooms: HashMap<String, BTreeMap<String, (u64, VoiceParticipant)>>,
    /// Active moderator mutes that persist across disconnect/rejoin (`channel_id -> set of account_hex`).
    pub mod_muted_accounts: HashMap<String, std::collections::HashSet<String>>,
    /// Broadcast fanout of serialized `voice_state` JSON snapshots for Space subscribers.
    pub voice_fanout: broadcast::Sender<Arc<String>>,
    /// Per `(channel_id, account_id_hex)` last message timestamp for `slow_mode_secs` enforcement.
    pub slow_mode_last_ms: HashMap<(String, String), u64>,
    /// Latest Falcon-signed Quilibrium L1 `SpaceManifestAnchor` control-plane checkpoint.
    pub latest_anchor: Option<SpaceManifestAnchor>,
}

impl SpaceRuntime {
    fn voice_snapshot_for(&self, acct: &str) -> SpaceVoiceSnapshot {
        let perms = self.effective_perms(acct);
        let mut channels = BTreeMap::new();
        for (cid, members) in &self.voice_rooms {
            if members.is_empty() {
                continue;
            }
            let readable = self
                .manifest
                .channels
                .iter()
                .find(|c| c.channel_id == *cid)
                .is_some_and(|c| (perms & c.min_read_perm) == c.min_read_perm);
            if readable {
                channels.insert(
                    cid.clone(),
                    members.values().map(|(_, p)| p.clone()).collect(),
                );
            }
        }
        SpaceVoiceSnapshot {
            space_id: self.manifest.space_id.clone(),
            channels,
        }
    }

    fn voice_snapshot(&self) -> SpaceVoiceSnapshot {
        let mut channels = BTreeMap::new();
        for (cid, members) in &self.voice_rooms {
            if !members.is_empty() {
                channels.insert(
                    cid.clone(),
                    members.values().map(|(_, p)| p.clone()).collect(),
                );
            }
        }
        SpaceVoiceSnapshot {
            space_id: self.manifest.space_id.clone(),
            channels,
        }
    }

    fn broadcast_voice_state(&self) {
        let snap = self.voice_snapshot();
        if let Ok(payload) = serde_json::to_string(&serde_json::json!({
            "type": "voice_state",
            "space_id": snap.space_id,
            "channels": snap.channels,
        })) {
            let _ = self.voice_fanout.send(Arc::new(payload));
        }
    }
    fn recompute_roots(&mut self) {
        let sorted: Vec<SpaceMemberRecord> = self.members.values().cloned().collect();
        let tree = MembershipMerkleTree::build(&sorted);
        self.manifest.membership_root_hex = tree.root_hex();
        self.manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;

        let mut rev = Sha256::new();
        rev.update(b"haydn.space.revocations.v1|");
        for m in sorted.iter().filter(|m| m.banned) {
            rev.update(m.account_id_hex.as_bytes());
            rev.update(b"|");
        }
        self.manifest.revocation_root_hex = hex::encode(rev.finalize());
    }

    fn effective_perms(&self, account_id_hex: &str) -> u64 {
        let Some(member) = self.members.get(account_id_hex) else {
            return 0;
        };
        if member.banned {
            return 0;
        }
        let mut mask = 0u64;
        for rid in &member.role_ids {
            if let Some(role) = self.manifest.roles.iter().find(|r| &r.role_id == rid) {
                mask |= role.permissions;
            }
        }
        if self
            .manifest
            .admin_accounts
            .iter()
            .any(|a| a == account_id_hex)
            || self.manifest.founder_account_hex == account_id_hex
        {
            mask |= DEFAULT_OWNER_PERMS;
        }
        mask
    }
}

pub struct SpaceNodeState {
    pub config: SpaceNodeConfig,
    pub auth: SessionAuth,
    pub auth_semaphore: Arc<Semaphore>,
    pub statements: RwLock<HashMap<String, AccountStatement>>,
    pub consumed_nonces: RwLock<HashMap<String, u64>>,
    pub spaces: RwLock<HashMap<String, SpaceRuntime>>,
    pub parked_sessions: RwLock<HashMap<String, u64>>,
    /// Direct signaling mailboxes for active voice WebSocket sessions `(conn_id, bounded_sender)` keyed by `account_id_hex`.
    pub voice_inbox: RwLock<HashMap<String, (u64, mpsc::Sender<String>)>>,
    pub next_ws_conn_id: std::sync::atomic::AtomicU64,
    pub active_ws: AtomicUsize,
}

impl SpaceNodeState {
    pub fn new(config: SpaceNodeConfig) -> std::io::Result<Arc<Self>> {
        fs::create_dir_all(&config.data_dir)?;
        let auth = SessionAuth::load_or_create(&config.data_dir.join("session.key"))?;
        let mut state = Self {
            config,
            auth,
            auth_semaphore: Arc::new(Semaphore::new(32)),
            statements: RwLock::new(HashMap::new()),
            consumed_nonces: RwLock::new(HashMap::new()),
            spaces: RwLock::new(HashMap::new()),
            parked_sessions: RwLock::new(HashMap::new()),
            voice_inbox: RwLock::new(HashMap::new()),
            next_ws_conn_id: std::sync::atomic::AtomicU64::new(1),
            active_ws: AtomicUsize::new(0),
        };
        state.load_persisted_statements()?;
        state.load_persisted_spaces()?;
        Ok(Arc::new(state))
    }

    fn verify_statement(&self, stmt: &AccountStatement) -> Result<(), StatusCode> {
        if stmt
            .verify(HAYDN_IDENTITY_NAMESPACE, &self.config.deployment_id)
            .is_ok()
        {
            return Ok(());
        }
        if self.config.allow_test_deployment
            && stmt
                .verify(HAYDN_IDENTITY_NAMESPACE, &HAYDN_DEPLOYMENT_LOCAL_TEST_V1)
                .is_ok()
        {
            return Ok(());
        }
        Err(StatusCode::UNAUTHORIZED)
    }

    fn load_persisted_statements(&mut self) -> std::io::Result<()> {
        let dir = self.config.data_dir.join("statements");
        if !dir.is_dir() {
            return Ok(());
        }
        let mut loaded = HashMap::new();
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            if !entry.file_type()?.is_file() {
                continue;
            }
            let Ok(raw) = fs::read(entry.path()) else {
                continue;
            };
            let Ok(stmt) = serde_json::from_slice::<AccountStatement>(&raw) else {
                continue;
            };
            if self.verify_statement(&stmt).is_ok() {
                loaded.insert(hex::encode(stmt.account_id()), stmt);
            }
        }
        *self.statements.get_mut() = loaded;
        Ok(())
    }

    fn persist_statement(&self, acct_hex: &str, stmt: &AccountStatement) -> std::io::Result<()> {
        let dir = self.config.data_dir.join("statements");
        fs::create_dir_all(&dir)?;
        let bytes = serde_json::to_vec(stmt)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        let tmp = dir.join(format!("{acct_hex}.json.tmp"));
        fs::write(&tmp, bytes)?;
        fs::rename(tmp, dir.join(format!("{acct_hex}.json")))?;
        Ok(())
    }

    async fn consume_nonce(&self, nonce_hex: String, now_secs: u64) -> Result<(), StatusCode> {
        let mut nonces = self.consumed_nonces.write().await;
        if nonces.len() >= MAX_NONCE_CACHE_ENTRIES {
            nonces.retain(|_, &mut exp| exp >= now_secs);
            if nonces.len() >= MAX_NONCE_CACHE_ENTRIES {
                return Err(StatusCode::SERVICE_UNAVAILABLE);
            }
        }
        if let Some(&exp) = nonces.get(&nonce_hex) {
            if exp >= now_secs {
                return Err(StatusCode::UNAUTHORIZED);
            }
        }
        nonces.insert(nonce_hex, now_secs + NONCE_TTL_SECS);
        Ok(())
    }

    fn load_persisted_spaces(&mut self) -> std::io::Result<()> {
        let spaces_root = self.config.data_dir.join("spaces");
        if !spaces_root.is_dir() {
            return Ok(());
        }
        let max_seg = self.config.max_segment_bytes;
        let guard = self.spaces.get_mut();
        for entry in fs::read_dir(&spaces_root)? {
            let entry = entry?;
            if !entry.file_type()?.is_dir() {
                continue;
            }
            let meta_path = entry.path().join("meta.json");
            if !meta_path.is_file() {
                continue;
            }
            let Ok(raw) = fs::read(&meta_path) else {
                continue;
            };
            let Ok(saved) = serde_json::from_slice::<PersistedSpaceMeta>(&raw) else {
                continue;
            };
            if !valid_id(&saved.manifest.space_id) {
                continue;
            }
            let mut channels = HashMap::new();
            let mut fanout = HashMap::new();
            for ch in &saved.manifest.channels {
                if !valid_id(&ch.channel_id) {
                    continue;
                }
                let log_dir = entry.path().join("channels").join(&ch.channel_id);
                let log = SegmentedChannelLog::open(&log_dir, max_seg)?;
                channels.insert(ch.channel_id.clone(), log);
                let (tx, _) = broadcast::channel(512);
                fanout.insert(ch.channel_id.clone(), tx);
            }
            let anchor_path = entry.path().join("anchor.json");
            let loaded_anchor = fs::read(&anchor_path)
                .ok()
                .and_then(|bytes| serde_json::from_slice::<SpaceManifestAnchor>(&bytes).ok())
                .filter(|a| {
                    a.space_id == saved.manifest.space_id
                        && a.manifest_revision <= saved.manifest.manifest_revision
                        && (a.manifest_revision < saved.manifest.manifest_revision
                            || validate_anchor_fields(a, &saved.manifest))
                })
                .or_else(|| {
                    saved.latest_anchor.filter(|a| {
                        a.space_id == saved.manifest.space_id
                            && a.manifest_revision <= saved.manifest.manifest_revision
                    })
                });
            let (voice_tx, _) = broadcast::channel(64);
            guard.insert(
                saved.manifest.space_id.clone(),
                SpaceRuntime {
                    manifest: saved.manifest,
                    members: saved.members,
                    channels,
                    fanout,
                    voice_rooms: HashMap::new(),
                    mod_muted_accounts: HashMap::new(),
                    voice_fanout: voice_tx,
                    slow_mode_last_ms: HashMap::new(),
                    latest_anchor: loaded_anchor,
                },
            );
        }
        Ok(())
    }

    fn persist_space_meta(&self, rt: &SpaceRuntime) -> std::io::Result<()> {
        self.persist_space_parts_with_anchor(&rt.manifest, &rt.members, rt.latest_anchor.as_ref())
    }

    /// Audit H08: durably persist staged `(manifest, members)` with `sync_data()` BEFORE publishing to RAM.
    fn persist_space_parts(
        &self,
        manifest: &SpaceManifest,
        members: &BTreeMap<String, SpaceMemberRecord>,
    ) -> std::io::Result<()> {
        self.persist_space_parts_with_anchor(manifest, members, None)
    }

    fn persist_space_anchor(
        &self,
        space_id: &str,
        anchor: &SpaceManifestAnchor,
    ) -> std::io::Result<()> {
        use std::io::Write as _;
        if !valid_id(space_id) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "invalid space_id",
            ));
        }
        let dir = self.config.data_dir.join("spaces").join(space_id);
        fs::create_dir_all(&dir)?;
        let bytes = serde_json::to_vec_pretty(anchor)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        let tmp = dir.join("anchor.json.tmp");
        {
            let mut f = fs::File::create(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_data()?;
        }
        fs::rename(tmp, dir.join("anchor.json"))?;
        Ok(())
    }

    fn remove_space_anchor(&self, space_id: &str) {
        if !valid_id(space_id) {
            return;
        }
        let path = self
            .config
            .data_dir
            .join("spaces")
            .join(space_id)
            .join("anchor.json");
        let _ = fs::remove_file(path);
    }

    fn persist_space_parts_with_anchor(
        &self,
        manifest: &SpaceManifest,
        members: &BTreeMap<String, SpaceMemberRecord>,
        latest_anchor: Option<&SpaceManifestAnchor>,
    ) -> std::io::Result<()> {
        use std::io::Write as _;
        if !valid_id(&manifest.space_id) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "invalid space_id",
            ));
        }
        let dir = self
            .config
            .data_dir
            .join("spaces")
            .join(&manifest.space_id);
        fs::create_dir_all(&dir)?;
        let saved = PersistedSpaceMeta {
            manifest: manifest.clone(),
            members: members.clone(),
            latest_anchor: latest_anchor.cloned(),
        };
        let bytes = serde_json::to_vec_pretty(&saved)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        let tmp = dir.join("meta.json.tmp");
        {
            let mut f = fs::File::create(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_data()?;
        }
        fs::rename(tmp, dir.join("meta.json"))?;
        Ok(())
    }
}

#[derive(Serialize, Deserialize)]
struct PersistedSpaceMeta {
    manifest: SpaceManifest,
    members: BTreeMap<String, SpaceMemberRecord>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    latest_anchor: Option<SpaceManifestAnchor>,
}

pub fn build_router(state: Arc<SpaceNodeState>) -> Router {
    Router::new()
        .route("/v1/health", get(health))
        .route("/v1/session", post(issue_session))
        .route("/v1/accounts/{account}/statement", get(get_account_statement))
        .route("/v1/spaces", get(list_spaces).post(create_space))
        .route("/v1/spaces/{space_id}/manifest", get(get_manifest))
        .route(
            "/v1/spaces/{space_id}/anchor",
            get(get_space_anchor).post(publish_space_anchor),
        )
        .route("/v1/spaces/{space_id}/voice", get(get_space_voice))
        .route(
            "/v1/spaces/{space_id}/voice/{channel_id}/sfu-token",
            post(issue_stage_sfu_token),
        )
        .route(
            "/v1/spaces/{space_id}/voice/{channel_id}/role",
            post(rest_set_stage_role),
        )
        .route(
            "/v1/spaces/{space_id}/voice/{channel_id}/mod-mute",
            post(rest_mod_mute_stage),
        )
        .route("/v1/spaces/{space_id}/join", post(join_space))
        .route(
            "/v1/spaces/{space_id}/invite/rotate",
            post(rotate_invite_code),
        )
        .route("/v1/spaces/{space_id}/channels", post(create_channel))
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/update",
            post(update_channel),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/delete",
            post(delete_channel),
        )
        .route("/v1/spaces/{space_id}/roles", post(upsert_role))
        .route(
            "/v1/spaces/{space_id}/members/{account}/roles",
            post(assign_member_roles),
        )
        .route("/v1/spaces/{space_id}/bans", post(ban_member))
        .route("/v1/spaces/{space_id}/unban", post(unban_member))
        .route("/v1/spaces/{space_id}/kick", post(kick_member))
        .route("/v1/spaces/{space_id}/leave", post(leave_space))
        .route(
            "/v1/spaces/{space_id}/transfer-owner",
            post(transfer_owner),
        )
        .route(
            "/v1/spaces/{space_id}/replicate",
            get(export_replication_snapshot).post(apply_replication_snapshot),
        )
        .route("/v1/spaces/{space_id}/members", get(list_members_paginated))
        .route(
            "/v1/spaces/{space_id}/membership-proof/{account}",
            get(get_membership_proof),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/events",
            get(get_channel_events).post(post_channel_event),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/events/{event_id}/edit",
            post(edit_channel_event),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/events/{event_id}/delete",
            post(delete_channel_event),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/events/{event_id}/pin",
            post(pin_channel_event),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/events/{event_id}/react",
            post(react_channel_event),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/pins",
            get(list_pinned_events),
        )
        .route(
            "/v1/spaces/{space_id}/channels/{channel_id}/search",
            get(search_channel_events),
        )
        .route("/v1/digests", post(get_unread_digests))
        .route("/v1/session/park", post(park_session))
        .route("/v1/streams", get(ws_streams))
        .with_state(state)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn random_hex(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    OsRng.fill_bytes(&mut buf);
    hex::encode(buf)
}

fn valid_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 64
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// Audit C-04: verify HMAC token AND confirm the bound Falcon device ID is still authorized
/// in the latest persisted `AccountStatement` (revoking a stolen device immediately kills its 24h tokens!).
async fn verify_active_session_token(state: &SpaceNodeState, raw_token: &str) -> Option<String> {
    let claims = state.auth.verify_claims(raw_token.trim(), now_ms())?;
    let stmts = state.statements.read().await;
    let stmt = stmts.get(&claims.account_id_hex)?;
    let device_authorized = stmt
        .devices
        .iter()
        .any(|d| hex::encode(d.id()) == claims.device_id_hex);
    if !device_authorized {
        return None;
    }
    Some(claims.account_id_hex)
}

async fn extract_authed_account(state: &SpaceNodeState, headers: &HeaderMap) -> Option<String> {
    let raw = headers
        .get("x-haydn-session")
        .and_then(|v| v.to_str().ok())?;
    verify_active_session_token(state, raw).await
}

#[derive(Serialize)]
struct HealthResponse {
    ok: bool,
    operator: String,
    public_origin: String,
    version: &'static str,
    spaces_count: usize,
    active_ws: usize,
    parked_sessions: usize,
    hosted_video_enabled: bool,
    falcon_auth_required: bool,
    stage_sfu_enabled: bool,
    quil_anchor_ready: bool,
    quil_mainnet_broadcast_enabled: bool,
}

async fn health(State(state): State<Arc<SpaceNodeState>>) -> Json<HealthResponse> {
    let spaces_count = state.spaces.read().await.len();
    let parked_sessions = state.parked_sessions.read().await.len();
    Json(HealthResponse {
        ok: true,
        operator: state.config.operator.clone(),
        public_origin: state.config.public_origin.clone(),
        version: "0.3.0-spaces-p7",
        spaces_count,
        active_ws: state.active_ws.load(Ordering::Relaxed),
        parked_sessions,
        hosted_video_enabled: false,
        falcon_auth_required: true,
        stage_sfu_enabled: state.config.sfu.is_some(),
        quil_anchor_ready: state.config.quil_node_addr.is_some(),
        quil_mainnet_broadcast_enabled: state.config.enable_mainnet_anchor_broadcast,
    })
}

async fn get_account_statement(
    State(state): State<Arc<SpaceNodeState>>,
    Path(account): Path<String>,
) -> Result<Json<AccountStatement>, StatusCode> {
    let acct = account.trim().to_ascii_lowercase();
    let stmts = state.statements.read().await;
    let stmt = stmts.get(&acct).cloned().ok_or(StatusCode::NOT_FOUND)?;
    Ok(Json(stmt))
}

#[derive(Deserialize)]
struct SessionRequest {
    statement: AccountStatement,
}

#[derive(Serialize)]
struct SessionResponse {
    account_id_hex: String,
    token: String,
    expires_at_ms: u64,
}

fn extract_proof_header(headers: &HeaderMap) -> Result<String, StatusCode> {
    let raw = headers
        .get("x-haydn-proof")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if raw.is_empty() || raw.len() > MAX_PROOF_HEADER_BYTES {
        return Err(StatusCode::UNAUTHORIZED);
    }
    Ok(raw)
}

async fn verify_request_proof_offloaded(
    state: Arc<SpaceNodeState>,
    raw_proof_b64: String,
    stmt: AccountStatement,
    method: &'static str,
    route_target: String,
    body: Bytes,
) -> Result<(String, String, u64, String), StatusCode> {
    let permit = state
        .auth_semaphore
        .clone()
        .try_acquire_owned()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    let now_secs = now_ms() / 1000;
    let state_bg = state.clone();
    let proof_copy = raw_proof_b64.clone();
    let (acct_hex, device_hex, rev, nonce_hex) = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        state_bg.verify_statement(&stmt)?;
        let proof_bytes = base64::engine::general_purpose::STANDARD
            .decode(&proof_copy)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;
        let proof = RequestProof::decode(&proof_bytes).map_err(|_| StatusCode::UNAUTHORIZED)?;
        if proof.account != stmt.account_id() || proof.revision != stmt.revision {
            return Err(StatusCode::UNAUTHORIZED);
        }
        let scoped_target = origin_scoped_target(&state_bg.config.public_origin, &route_target);
        proof
            .verify(&stmt, method, &scoped_target, &body, now_secs)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;
        Ok::<(String, String, u64, String), StatusCode>((
            hex::encode(proof.account),
            hex::encode(proof.device),
            stmt.revision,
            hex::encode(proof.nonce),
        ))
    })
    .await
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)??;

    state.consume_nonce(nonce_hex, now_secs).await?;
    Ok((acct_hex, device_hex, rev, raw_proof_b64))
}

async fn issue_session(
    State(state): State<Arc<SpaceNodeState>>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<SessionResponse>, StatusCode> {
    if body.is_empty() || body.len() > MAX_SESSION_BODY_BYTES {
        return Err(StatusCode::BAD_REQUEST);
    }
    let raw_proof_b64 = extract_proof_header(&headers)?;
    let req: SessionRequest =
        serde_json::from_slice(&body).map_err(|_| StatusCode::BAD_REQUEST)?;
    let stmt = req.statement;
    let (acct, device_hex, rev, _) = verify_request_proof_offloaded(
        state.clone(),
        raw_proof_b64,
        stmt.clone(),
        "POST",
        "/v1/session".to_string(),
        body,
    )
    .await?;

    // Anti-rollback & successor-chain check (Audit H-07): enforce `follows()` for consecutive revisions.
    {
        let mut stmts = state.statements.write().await;
        if let Some(existing) = stmts.get(&acct) {
            if stmt.revision < existing.revision {
                return Err(StatusCode::UNAUTHORIZED);
            }
            if stmt.revision == existing.revision {
                let new_d = stmt.digest().map_err(|_| StatusCode::UNAUTHORIZED)?;
                let old_d = existing
                    .digest()
                    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
                if new_d != old_d {
                    return Err(StatusCode::CONFLICT);
                }
            } else if stmt.revision == existing.revision + 1 {
                stmt.follows(existing).map_err(|_| StatusCode::CONFLICT)?;
            }
        }
        state
            .persist_statement(&acct, &stmt)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        stmts.insert(acct.clone(), stmt);
    }

    let exp = now_ms() + 24 * 60 * 60 * 1000;
    let token = state.auth.issue_token(&acct, &device_hex, rev, exp);
    state.parked_sessions.write().await.remove(&acct);
    Ok(Json(SessionResponse {
        account_id_hex: acct,
        token,
        expires_at_ms: exp,
    }))
}

async fn park_session(
    State(state): State<Arc<SpaceNodeState>>,
    headers: HeaderMap,
) -> Result<StatusCode, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    state.parked_sessions.write().await.insert(acct, now_ms());
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct CreateSpaceRequest {
    name: String,
    #[serde(default)]
    description: String,
    founder_display_name: String,
    #[serde(default)]
    active_hubs: Vec<String>,
}

async fn create_space(
    State(state): State<Arc<SpaceNodeState>>,
    headers: HeaderMap,
    Json(req): Json<CreateSpaceRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let founder = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let name = req.name.trim().to_string();
    if name.is_empty() || name.len() > 64 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let display_name = req.founder_display_name.trim().to_string();
    if display_name.is_empty() || display_name.len() > 48 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let space_id = format!("sp-{}", random_hex(12));
    let invite_code = random_hex(12);
    let ts = now_ms();
    // Audit C-05: validate every active_hubs entry and cap at 5 hubs!
    let hubs = if req.active_hubs.is_empty() {
        vec![state.config.public_origin.clone()]
    } else {
        let mut valid_hubs = Vec::new();
        for h in req.active_hubs.into_iter().take(5) {
            let trimmed = h.trim().trim_end_matches('/').to_string();
            let valid_scheme = trimmed.starts_with("https://")
                || trimmed.starts_with("http://127.0.0.1")
                || trimmed.starts_with("http://10.0.2.2")
                || trimmed.starts_with("http://localhost");
            if valid_scheme
                && canonicalize_origin_authority(&trimmed).is_ok()
                && !valid_hubs.contains(&trimmed)
            {
                valid_hubs.push(trimmed);
            }
        }
        if valid_hubs.is_empty() {
            return Err(StatusCode::BAD_REQUEST);
        }
        valid_hubs
    };

    let roles = vec![
        SpaceRole {
            role_id: "owner".to_string(),
            name: "Owner".to_string(),
            permissions: DEFAULT_OWNER_PERMS,
            position: 100,
        },
        SpaceRole {
            role_id: "moderator".to_string(),
            name: "Moderator".to_string(),
            permissions: DEFAULT_MOD_PERMS,
            position: 50,
        },
        SpaceRole {
            role_id: "member".to_string(),
            name: "Member".to_string(),
            permissions: DEFAULT_MEMBER_PERMS,
            position: 10,
        },
    ];
    let channels_def = vec![
        SpaceChannelDef {
            channel_id: "general".to_string(),
            name: "general".to_string(),
            topic: "Community chat".to_string(),
            kind: SpaceChannelKind::Text,
            privacy_tier: ChannelPrivacyTier::PublicSigned,
            min_read_perm: PERM_READ,
            min_send_perm: PERM_SEND,
            coppice_group_id_hex: None,
            slow_mode_secs: 0,
        },
        SpaceChannelDef {
            channel_id: "announcements".to_string(),
            name: "announcements".to_string(),
            topic: "Updates from moderators".to_string(),
            kind: SpaceChannelKind::Text,
            privacy_tier: ChannelPrivacyTier::PublicSigned,
            min_read_perm: PERM_READ,
            min_send_perm: PERM_MANAGE_CHANNELS,
            coppice_group_id_hex: None,
            slow_mode_secs: 0,
        },
        SpaceChannelDef {
            channel_id: "core-vault".to_string(),
            name: "core-vault".to_string(),
            topic: "End-to-end encrypted private team channel".to_string(),
            kind: SpaceChannelKind::Text,
            privacy_tier: ChannelPrivacyTier::PrivateVault,
            min_read_perm: PERM_ADMIN,
            min_send_perm: PERM_ADMIN,
            coppice_group_id_hex: Some(random_hex(32)),
            slow_mode_secs: 0,
        },
        SpaceChannelDef {
            channel_id: "town-hall".to_string(),
            name: "town-hall".to_string(),
            topic: "Live audio stage (audio only)".to_string(),
            kind: SpaceChannelKind::AudioStage,
            privacy_tier: ChannelPrivacyTier::MembersOnly,
            min_read_perm: PERM_READ,
            min_send_perm: PERM_SEND,
            coppice_group_id_hex: None,
            slow_mode_secs: 0,
        },
    ];

    let mut members = BTreeMap::new();
    members.insert(
        founder.clone(),
        SpaceMemberRecord {
            account_id_hex: founder.clone(),
            display_name,
            role_ids: vec!["owner".to_string(), "member".to_string()],
            joined_at_ms: ts,
            banned: false,
        },
    );

    let mut channels = HashMap::new();
    let mut fanout = HashMap::new();
    for ch in &channels_def {
        let log_dir = state
            .config
            .data_dir
            .join("spaces")
            .join(&space_id)
            .join("channels")
            .join(&ch.channel_id);
        let log = SegmentedChannelLog::open(&log_dir, state.config.max_segment_bytes)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        channels.insert(ch.channel_id.clone(), log);
        let (tx, _) = broadcast::channel(512);
        fanout.insert(ch.channel_id.clone(), tx);
    }

    let manifest = SpaceManifest {
        space_id: space_id.clone(),
        name,
        description: req.description.trim().chars().take(240).collect(),
        invite_code,
        manifest_revision: 1,
        previous_manifest_hash: "0".repeat(64),
        founder_account_hex: founder.clone(),
        admin_accounts: vec![founder],
        approval_threshold: 1,
        active_hubs: hubs,
        roles,
        channels: channels_def,
        membership_root_hex: String::new(),
        revocation_root_hex: String::new(),
        member_count: 1,
        updated_at_ms: ts,
    };

    let (voice_tx, _) = broadcast::channel(64);
    let mut rt = SpaceRuntime {
        manifest,
        members,
        channels,
        fanout,
        voice_rooms: HashMap::new(),
        mod_muted_accounts: HashMap::new(),
        voice_fanout: voice_tx,
        slow_mode_last_ms: HashMap::new(),
        latest_anchor: None,
    };
    rt.recompute_roots();
    state
        .persist_space_meta(&rt)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    let out = rt.manifest.clone();
    state.spaces.write().await.insert(space_id, rt);
    Ok(Json(out))
}

async fn list_spaces(
    State(state): State<Arc<SpaceNodeState>>,
    headers: HeaderMap,
) -> Result<Json<Vec<SpaceManifest>>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let joined: Vec<SpaceManifest> = spaces
        .values()
        .filter(|rt| rt.members.get(&acct).is_some_and(|m| !m.banned))
        .map(|rt| rt.manifest.clone())
        .collect();
    Ok(Json(joined))
}

async fn get_manifest(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let authed = extract_authed_account(&state, &headers).await;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let mut manifest = rt.manifest.clone();
    let is_member = authed
        .as_deref()
        .is_some_and(|a| rt.members.get(a).is_some_and(|m| !m.banned));
    if !is_member {
        // Audit H-05: redact invite_code, admin_accounts, and private channels from non-members!
        manifest.invite_code.clear();
        manifest.admin_accounts.clear();
        manifest
            .channels
            .retain(|c| c.privacy_tier == ChannelPrivacyTier::PublicSigned);
    }
    Ok(Json(manifest))
}

#[derive(Deserialize)]
struct JoinSpaceRequest {
    invite_code: String,
    display_name: String,
}

#[derive(Serialize)]
struct JoinSpaceResponse {
    manifest: SpaceManifest,
    proof: MerkleMembershipProof,
}

async fn join_space(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<JoinSpaceRequest>,
) -> Result<Json<JoinSpaceResponse>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let display_name = req.display_name.trim().to_string();
    if display_name.is_empty() || display_name.len() > 48 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.manifest.invite_code != req.invite_code.trim() {
        return Err(StatusCode::FORBIDDEN);
    }
    if rt.members.get(&acct).is_some_and(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit M-04 & H08: idempotent join if already an active member; otherwise stage & persist first!
    if !rt.members.contains_key(&acct) {
        let mut next_members = rt.members.clone();
        next_members.insert(
            acct.clone(),
            SpaceMemberRecord {
                account_id_hex: acct.clone(),
                display_name,
                role_ids: vec!["member".to_string()],
                joined_at_ms: now_ms(),
                banned: false,
            },
        );
        let mut next_manifest = rt.manifest.clone();
        let prev_hash = next_manifest.canonical_hash_hex();
        next_manifest.manifest_revision += 1;
        next_manifest.previous_manifest_hash = prev_hash;
        next_manifest.updated_at_ms = now_ms();
        let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
        let tree = MembershipMerkleTree::build(&sorted);
        next_manifest.membership_root_hex = tree.root_hex();
        next_manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;
        state
            .persist_space_parts(&next_manifest, &next_members)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        rt.manifest = next_manifest;
        rt.members = next_members;
        let idx = sorted
            .iter()
            .position(|m| m.account_id_hex == acct)
            .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
        let proof = tree
            .proof(&space_id, &sorted, idx)
            .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
        return Ok(Json(JoinSpaceResponse {
            manifest: rt.manifest.clone(),
            proof,
        }));
    }

    let sorted: Vec<SpaceMemberRecord> = rt.members.values().cloned().collect();
    let idx = sorted
        .iter()
        .position(|m| m.account_id_hex == acct)
        .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
    let tree = MembershipMerkleTree::build(&sorted);
    let proof = tree
        .proof(&space_id, &sorted, idx)
        .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(Json(JoinSpaceResponse {
        manifest: rt.manifest.clone(),
        proof,
    }))
}

async fn rotate_invite_code(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let perms = rt.effective_perms(&acct);
    if (perms & (PERM_MANAGE_CHANNELS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H08: stage invite rotation, persist durably first, then publish to memory.
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.invite_code = random_hex(12);
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    state
        .persist_space_parts(&next_manifest, &rt.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    Ok(Json(rt.manifest.clone()))
}

#[derive(Deserialize)]
struct CreateChannelRequest {
    channel_id: String,
    name: String,
    #[serde(default)]
    topic: String,
    kind: SpaceChannelKind,
    privacy_tier: ChannelPrivacyTier,
    #[serde(default)]
    min_read_perm: Option<u64>,
    #[serde(default)]
    min_send_perm: Option<u64>,
    #[serde(default)]
    coppice_group_id_hex: Option<String>,
}

async fn create_channel(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<CreateChannelRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if !valid_id(&space_id)
        || !valid_id(&req.channel_id)
        || req.name.trim().is_empty()
        || req.name.len() > 48
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let caller_perms = rt.effective_perms(&acct);
    if (caller_perms & (PERM_MANAGE_CHANNELS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    if rt.manifest.channels.len() >= 256 || rt.channels.contains_key(&req.channel_id) {
        return Err(StatusCode::CONFLICT);
    }
    // Audit C-03 & H-01: never allow min_send_perm == 0 (banned bypass); PrivateVault defaults to PERM_ADMIN.
    let (min_read, min_send) = if req.privacy_tier == ChannelPrivacyTier::PrivateVault {
        (PERM_ADMIN, PERM_ADMIN)
    } else {
        let r = req.min_read_perm.unwrap_or(PERM_READ) | PERM_READ;
        let s = req.min_send_perm.unwrap_or(PERM_SEND) | PERM_SEND;
        if (caller_perms & r) != r {
            return Err(StatusCode::FORBIDDEN);
        }
        (r, s)
    };
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.channels.push(SpaceChannelDef {
        channel_id: req.channel_id.clone(),
        name: req.name.trim().to_string(),
        topic: req.topic.trim().chars().take(160).collect(),
        kind: req.kind,
        privacy_tier: req.privacy_tier,
        min_read_perm: min_read,
        min_send_perm: min_send,
        coppice_group_id_hex: req.coppice_group_id_hex,
        slow_mode_secs: 0,
    });
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();

    let log_dir = state
        .config
        .data_dir
        .join("spaces")
        .join(&space_id)
        .join("channels")
        .join(&req.channel_id);
    let log = SegmentedChannelLog::open(&log_dir, state.config.max_segment_bytes)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    state
        .persist_space_parts(&next_manifest, &rt.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.channels.insert(req.channel_id.clone(), log);
    let (tx, _) = broadcast::channel(512);
    rt.fanout.insert(req.channel_id, tx);
    rt.manifest = next_manifest;
    Ok(Json(rt.manifest.clone()))
}

async fn upsert_role(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(role): Json<SpaceRole>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if !valid_id(&role.role_id) || role.name.trim().is_empty() || role.role_id == "owner" {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let caller_perms = rt.effective_perms(&acct);
    if (caller_perms & (PERM_MANAGE_ROLES | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit C-03: prevent RBAC privilege escalation! Caller cannot grant permissions they do not hold
    // and only the founder can create/modify roles with PERM_ADMIN.
    if (role.permissions & !caller_perms) != 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    if (role.permissions & PERM_ADMIN) != 0 && acct != rt.manifest.founder_account_hex {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    if let Some(existing) = next_manifest
        .roles
        .iter_mut()
        .find(|r| r.role_id == role.role_id)
    {
        if (existing.permissions & PERM_ADMIN) != 0 && acct != rt.manifest.founder_account_hex {
            return Err(StatusCode::FORBIDDEN);
        }
        *existing = role;
    } else {
        if next_manifest.roles.len() >= 64 {
            return Err(StatusCode::CONFLICT);
        }
        next_manifest.roles.push(role);
    }
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    state
        .persist_space_parts(&next_manifest, &rt.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    Ok(Json(rt.manifest.clone()))
}

#[derive(Deserialize)]
struct AssignRolesRequest {
    role_ids: Vec<String>,
}

async fn assign_member_roles(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, target_acct)): Path<(String, String)>,
    headers: HeaderMap,
    Json(req): Json<AssignRolesRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let caller_perms = rt.effective_perms(&acct);
    if (caller_perms & (PERM_MANAGE_ROLES | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit C-03: protect founder & admins from lower-privileged role edits, forbid assigning "owner",
    // forbid modifying banned members, and reject unknown/escalating roles!
    if target_acct == rt.manifest.founder_account_hex {
        return Err(StatusCode::FORBIDDEN);
    }
    let target_perms = rt.effective_perms(&target_acct);
    if (target_perms & PERM_ADMIN) != 0 && acct != rt.manifest.founder_account_hex {
        return Err(StatusCode::FORBIDDEN);
    }
    if req.role_ids.is_empty() || req.role_ids.len() > 16 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut valid_role_ids = Vec::new();
    for id in req.role_ids {
        if id == "owner" {
            return Err(StatusCode::FORBIDDEN);
        }
        let Some(role) = rt.manifest.roles.iter().find(|r| r.role_id == id) else {
            return Err(StatusCode::BAD_REQUEST);
        };
        if (role.permissions & !caller_perms) != 0 {
            return Err(StatusCode::FORBIDDEN);
        }
        if (role.permissions & PERM_ADMIN) != 0 && acct != rt.manifest.founder_account_hex {
            return Err(StatusCode::FORBIDDEN);
        }
        if !valid_role_ids.contains(&id) {
            valid_role_ids.push(id);
        }
    }
    let mut next_members = rt.members.clone();
    let member = next_members
        .get_mut(&target_acct)
        .filter(|m| !m.banned)
        .ok_or(StatusCode::NOT_FOUND)?;
    member.role_ids = valid_role_ids;
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    Ok(Json(rt.manifest.clone()))
}

#[derive(Deserialize)]
struct BanMemberRequest {
    account_id_hex: String,
}

fn evict_account_from_voice_rooms(rt: &mut SpaceRuntime, acct: &str) {
    let mut changed = false;
    let mut empty_rooms = Vec::new();
    for (cid, room) in &mut rt.voice_rooms {
        if room.remove(acct).is_some() {
            changed = true;
            if room.is_empty() {
                empty_rooms.push(cid.clone());
            }
        }
    }
    for mutes in rt.mod_muted_accounts.values_mut() {
        mutes.remove(acct);
    }
    for cid in empty_rooms {
        rt.voice_rooms.remove(&cid);
    }
    if changed {
        rt.broadcast_voice_state();
    }
}

async fn ban_member(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<BanMemberRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & (PERM_BAN_MEMBERS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    if req.account_id_hex == rt.manifest.founder_account_hex {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit C-03: non-founders cannot ban Space admins.
    if (rt.effective_perms(&req.account_id_hex) & PERM_ADMIN) != 0
        && acct != rt.manifest.founder_account_hex
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut next_members = rt.members.clone();
    let target = next_members
        .get_mut(&req.account_id_hex)
        .ok_or(StatusCode::NOT_FOUND)?;
    target.banned = true;
    target.role_ids.clear();
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest
        .admin_accounts
        .retain(|a| a != &req.account_id_hex);
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    next_manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;
    let mut rev = Sha256::new();
    rev.update(b"haydn.space.revocations.v1|");
    for m in sorted.iter().filter(|m| m.banned) {
        rev.update(m.account_id_hex.as_bytes());
        rev.update(b"|");
    }
    next_manifest.revocation_root_hex = hex::encode(rev.finalize());
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    // Audit C-04: immediately evict banned user from any active voice rooms!
    evict_account_from_voice_rooms(rt, &req.account_id_hex);
    Ok(Json(rt.manifest.clone()))
}

#[derive(Deserialize)]
struct MembersQuery {
    #[serde(default)]
    cursor: usize,
    #[serde(default = "default_page_limit")]
    limit: usize,
}

fn default_page_limit() -> usize {
    50
}

#[derive(Serialize)]
struct MembersPageResponse {
    space_id: String,
    membership_root_hex: String,
    total_members: usize,
    next_cursor: Option<usize>,
    members: Vec<SpaceMemberRecord>,
}

async fn list_members_paginated(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Query(q): Query<MembersQuery>,
) -> Result<Json<MembersPageResponse>, StatusCode> {
    // Audit H-05: require authenticated member with PERM_READ!
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & PERM_READ) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    let limit = q.limit.clamp(1, 100);
    let all: Vec<SpaceMemberRecord> = rt.members.values().filter(|m| !m.banned).cloned().collect();
    let total = all.len();
    let slice: Vec<SpaceMemberRecord> = all.into_iter().skip(q.cursor).take(limit).collect();
    let next = if q.cursor + slice.len() < total {
        Some(q.cursor + slice.len())
    } else {
        None
    };
    Ok(Json(MembersPageResponse {
        space_id,
        membership_root_hex: rt.manifest.membership_root_hex.clone(),
        total_members: total,
        next_cursor: next,
        members: slice,
    }))
}

async fn get_membership_proof(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, target_acct)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Json<MerkleMembershipProof>, StatusCode> {
    // Audit H-05: require authenticated member with PERM_READ!
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & PERM_READ) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    let sorted: Vec<SpaceMemberRecord> = rt.members.values().cloned().collect();
    let idx = sorted
        .iter()
        .position(|m| m.account_id_hex == target_acct)
        .ok_or(StatusCode::NOT_FOUND)?;
    let tree = MembershipMerkleTree::build(&sorted);
    let proof = tree
        .proof(&space_id, &sorted, idx)
        .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(Json(proof))
}

#[derive(Deserialize)]
struct PostEventRequest {
    body: String,
    #[serde(default)]
    author_signature_hex: String,
    #[serde(default)]
    reply_to_event_id: Option<String>,
    #[serde(default)]
    client_event_id: Option<String>,
}

async fn post_channel_event(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    raw_body: Bytes,
) -> Result<Json<ChannelEvent>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if raw_body.is_empty() || raw_body.len() > 16 * 1024 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let req: PostEventRequest =
        serde_json::from_slice(&raw_body).map_err(|_| StatusCode::BAD_REQUEST)?;
    let body = req.body.trim().to_string();
    if body.is_empty() || body.len() > 8192 {
        return Err(StatusCode::BAD_REQUEST);
    }

    // Check channel & permissions before potentially doing Falcon verification (don't hold lock across crypto!).
    let ch_tier = {
        let spaces = state.spaces.read().await;
        let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
        if rt.members.get(&acct).is_none_or(|m| m.banned) {
            return Err(StatusCode::FORBIDDEN);
        }
        let ch = rt
            .manifest
            .channels
            .iter()
            .find(|c| c.channel_id == channel_id)
            .ok_or(StatusCode::NOT_FOUND)?;
        // Audit H-01: hosted plaintext posts on PrivateVault channels are strictly forbidden (vaults use Coppice E2EE!).
        if ch.privacy_tier == ChannelPrivacyTier::PrivateVault {
            return Err(StatusCode::FORBIDDEN);
        }
        let perms = rt.effective_perms(&acct);
        if (perms & ch.min_send_perm) != ch.min_send_perm {
            return Err(StatusCode::FORBIDDEN);
        }
        ch.privacy_tier
    };

    // PublicSigned channels MUST carry a verified Falcon-512 RequestProof bound to this hub & payload.
    let (author_sig, sig_verified) = if ch_tier == ChannelPrivacyTier::PublicSigned {
        let proof_b64 = extract_proof_header(&headers)?;
        let stmt = {
            let stmts = state.statements.read().await;
            stmts.get(&acct).cloned().ok_or(StatusCode::UNAUTHORIZED)?
        };
        let route_target = format!("/v1/spaces/{space_id}/channels/{channel_id}/events");
        let (proof_acct, _, _, verified_b64) = verify_request_proof_offloaded(
            state.clone(),
            proof_b64,
            stmt,
            "POST",
            route_target,
            raw_body,
        )
        .await?;
        if proof_acct != acct {
            return Err(StatusCode::UNAUTHORIZED);
        }
        (verified_b64, true)
    } else {
        (req.author_signature_hex, false)
    };

    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    // Audit M13 & C-03: re-read current channel definition AND non-banned membership under commit lock!
    let member = rt
        .members
        .get(&acct)
        .filter(|m| !m.banned)
        .ok_or(StatusCode::FORBIDDEN)?
        .clone();
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?
        .clone();
    if ch_def.privacy_tier == ChannelPrivacyTier::PrivateVault {
        return Err(StatusCode::FORBIDDEN);
    }
    if ch_def.privacy_tier == ChannelPrivacyTier::PublicSigned && !sig_verified {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let effective = rt.effective_perms(&acct);
    if (effective & ch_def.min_send_perm) != ch_def.min_send_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    let now = now_ms();
    let slow_key = (channel_id.clone(), acct.clone());
    let enforce_slow_mode =
        ch_def.slow_mode_secs > 0 && (effective & (PERM_MANAGE_MESSAGES | PERM_ADMIN)) == 0;
    if enforce_slow_mode {
        if let Some(&last_ms) = rt.slow_mode_last_ms.get(&slow_key) {
            if now.saturating_sub(last_ms) < (ch_def.slow_mode_secs as u64) * 1000 {
                return Err(StatusCode::TOO_MANY_REQUESTS);
            }
        }
    }
    let log = rt
        .channels
        .get_mut(&channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    let reply_to = req
        .reply_to_event_id
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty() && s.len() <= 64);
    let event_id = req
        .client_event_id
        .as_deref()
        .map(str::trim)
        .filter(|id| id.len() >= 16 && valid_id(id))
        .map(ToString::to_string)
        .unwrap_or_else(|| random_hex(16));
    let ev = ChannelEvent {
        seq: 0,
        space_id: space_id.clone(),
        channel_id: channel_id.clone(),
        event_id,
        author_account_hex: acct,
        author_name: member.display_name,
        author_role_ids: member.role_ids,
        created_at_ms: now,
        body,
        privacy_tier: ch_def.privacy_tier,
        author_signature_hex: author_sig,
        signature_verified: sig_verified,
        reply_to_event_id: reply_to,
        edited_at_ms: None,
        deleted: false,
        pinned: false,
        reactions: BTreeMap::new(),
    };
    let committed = log
        .append(ev)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    // Audit M12: record slow_mode timestamp ONLY after durable append succeeds!
    if enforce_slow_mode {
        if rt.slow_mode_last_ms.len() > 10_000 {
            rt.slow_mode_last_ms
                .retain(|_, &mut ts| now.saturating_sub(ts) < 3_600_000);
        }
        rt.slow_mode_last_ms.insert(slow_key, now);
    }
    if let Some(tx) = rt.fanout.get(&channel_id) {
        let _ = tx.send(Arc::new(committed.clone()));
    }
    Ok(Json(committed))
}

#[derive(Deserialize)]
struct EventsQuery {
    #[serde(default)]
    after: u64,
    #[serde(default)]
    before: Option<u64>,
    #[serde(default)]
    since_mutated_ms: Option<u64>,
    #[serde(default = "default_event_limit")]
    limit: usize,
}

fn default_event_limit() -> usize {
    50
}

async fn get_channel_events(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    Query(q): Query<EventsQuery>,
) -> Result<Json<Vec<ChannelEvent>>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    if ch_def.privacy_tier == ChannelPrivacyTier::PrivateVault {
        return Ok(Json(Vec::new()));
    }
    if (rt.effective_perms(&acct) & ch_def.min_read_perm) != ch_def.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let mut events = match q.before {
        Some(before_seq) => log.read_before(before_seq, q.limit),
        None => log.read_after(q.after, q.limit),
    }
    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    // Audit H11: include recently edited/deleted/pinned/reacted events for offline client reconciliation!
    if let Some(since_ms) = q.since_mutated_ms {
        let mutated = log
            .events_mutated_since(since_ms, q.limit)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        for m in mutated {
            if !events.iter().any(|e| e.event_id == m.event_id) {
                events.push(m);
            }
        }
        events.sort_by_key(|e| e.seq);
    }
    Ok(Json(events))
}

#[derive(Deserialize)]
struct EditEventRequest {
    body: String,
}

async fn edit_channel_event(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id, event_id)): Path<(String, String, String)>,
    headers: HeaderMap,
    Json(req): Json<EditEventRequest>,
) -> Result<Json<ChannelEvent>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let new_body = req.body.trim().to_string();
    if new_body.is_empty() || new_body.len() > 8192 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H-04 & H-01: enforce channel read & send permissions and disallow PrivateVault hosted edits!
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    if ch_def.privacy_tier == ChannelPrivacyTier::PrivateVault {
        return Err(StatusCode::FORBIDDEN);
    }
    let perms = rt.effective_perms(&acct);
    if (perms & ch_def.min_read_perm) != ch_def.min_read_perm
        || (perms & ch_def.min_send_perm) != ch_def.min_send_perm
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get_mut(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let existing = log
        .get_by_event_id(&event_id)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    if existing.author_account_hex != acct {
        return Err(StatusCode::FORBIDDEN);
    }
    let updated = log
        .edit_event(&event_id, new_body, now_ms())
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    if let Some(tx) = rt.fanout.get(&channel_id) {
        let _ = tx.send(Arc::new(updated.clone()));
    }
    Ok(Json(updated))
}

async fn delete_channel_event(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id, event_id)): Path<(String, String, String)>,
    headers: HeaderMap,
) -> Result<Json<ChannelEvent>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H-04: verify channel read permission before allowing mod/author deletion!
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    let perms = rt.effective_perms(&acct);
    if (perms & ch_def.min_read_perm) != ch_def.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get_mut(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let existing = log
        .get_by_event_id(&event_id)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    let can_delete = existing.author_account_hex == acct
        || (perms & (PERM_MANAGE_MESSAGES | PERM_ADMIN)) != 0;
    if !can_delete {
        return Err(StatusCode::FORBIDDEN);
    }
    let updated = log
        .delete_event(&event_id, now_ms())
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    if let Some(tx) = rt.fanout.get(&channel_id) {
        let _ = tx.send(Arc::new(updated.clone()));
    }
    Ok(Json(updated))
}

#[derive(Deserialize)]
struct PinEventRequest {
    pinned: bool,
}

async fn pin_channel_event(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id, event_id)): Path<(String, String, String)>,
    headers: HeaderMap,
    Json(req): Json<PinEventRequest>,
) -> Result<Json<ChannelEvent>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H-04: enforce channel min_read_perm so mods cannot pin & read admin-only channels!
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    let perms = rt.effective_perms(&acct);
    if (perms & ch_def.min_read_perm) != ch_def.min_read_perm
        || (perms & (PERM_MANAGE_MESSAGES | PERM_ADMIN)) == 0
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get_mut(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let updated = log
        .toggle_pin(&event_id, req.pinned, now_ms())
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    if let Some(tx) = rt.fanout.get(&channel_id) {
        let _ = tx.send(Arc::new(updated.clone()));
    }
    Ok(Json(updated))
}

async fn list_pinned_events(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Json<Vec<ChannelEvent>>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & ch_def.min_read_perm) != ch_def.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let pins = log
        .pinned_events()
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(Json(pins))
}

#[derive(Deserialize)]
struct ReactEventRequest {
    emoji: String,
}

async fn react_channel_event(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id, event_id)): Path<(String, String, String)>,
    headers: HeaderMap,
    Json(req): Json<ReactEventRequest>,
) -> Result<Json<ChannelEvent>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let emoji = req.emoji.trim();
    if emoji.is_empty() || emoji.len() > 16 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & ch_def.min_read_perm) != ch_def.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    let log = rt.channels.get_mut(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let updated = log
        .toggle_reaction(&event_id, emoji, &acct, now_ms())
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .ok_or(StatusCode::NOT_FOUND)?;
    if let Some(tx) = rt.fanout.get(&channel_id) {
        let _ = tx.send(Arc::new(updated.clone()));
    }
    Ok(Json(updated))
}

#[derive(Deserialize)]
struct UpdateChannelRequest {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    topic: Option<String>,
    #[serde(default)]
    slow_mode_secs: Option<u32>,
    #[serde(default)]
    min_send_perm: Option<u64>,
}

async fn update_channel(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    Json(req): Json<UpdateChannelRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let caller_perms = rt.effective_perms(&acct);
    if (caller_perms & (PERM_MANAGE_CHANNELS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    let ch = next_manifest
        .channels
        .iter_mut()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    // Audit C-03: non-admins cannot modify channels they cannot read!
    if (caller_perms & ch.min_read_perm) != ch.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    if let Some(name) = req.name {
        let trimmed = name.trim().to_string();
        if trimmed.is_empty() || trimmed.len() > 48 {
            return Err(StatusCode::BAD_REQUEST);
        }
        ch.name = trimmed;
    }
    if let Some(topic) = req.topic {
        ch.topic = topic.trim().chars().take(160).collect();
    }
    if let Some(sm) = req.slow_mode_secs {
        ch.slow_mode_secs = sm.min(3600);
    }
    if let Some(send_perm) = req.min_send_perm {
        // Audit C-03: never allow min_send_perm == 0 (banned bypass)!
        ch.min_send_perm = send_perm | PERM_SEND;
    }
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    state
        .persist_space_parts(&next_manifest, &rt.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    Ok(Json(rt.manifest.clone()))
}

async fn delete_channel(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if channel_id == "general" || !valid_id(&channel_id) {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & (PERM_MANAGE_CHANNELS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H05 & H08: capture prev_hash BEFORE mutating channels, persist durably first!
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    let before = next_manifest.channels.len();
    next_manifest.channels.retain(|c| c.channel_id != channel_id);
    if next_manifest.channels.len() == before {
        return Err(StatusCode::NOT_FOUND);
    }
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    state
        .persist_space_parts(&next_manifest, &rt.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.channels.remove(&channel_id);
    rt.fanout.remove(&channel_id);
    rt.slow_mode_last_ms.retain(|(cid, _), _| cid != &channel_id);
    if rt.voice_rooms.remove(&channel_id).is_some() {
        rt.broadcast_voice_state();
    }
    // Audit H09: retire deleted channel storage directory so recreating same ID never inherits old history!
    let log_dir = state
        .config
        .data_dir
        .join("spaces")
        .join(&space_id)
        .join("channels")
        .join(&channel_id);
    let _ = fs::remove_dir_all(&log_dir);
    Ok(Json(rt.manifest.clone()))
}

async fn unban_member(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<BanMemberRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & (PERM_BAN_MEMBERS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    let existing_target = rt.members.get(&req.account_id_hex).ok_or(StatusCode::NOT_FOUND)?;
    if !existing_target.banned {
        return Ok(Json(rt.manifest.clone()));
    }
    let mut next_members = rt.members.clone();
    let target = next_members
        .get_mut(&req.account_id_hex)
        .ok_or(StatusCode::NOT_FOUND)?;
    target.banned = false;
    if target.role_ids.is_empty() {
        target.role_ids.push("member".to_string());
    }
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    next_manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;
    let mut rev = Sha256::new();
    rev.update(b"haydn.space.revocations.v1|");
    for m in sorted.iter().filter(|m| m.banned) {
        rev.update(m.account_id_hex.as_bytes());
        rev.update(b"|");
    }
    next_manifest.revocation_root_hex = hex::encode(rev.finalize());
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    Ok(Json(rt.manifest.clone()))
}

async fn kick_member(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<BanMemberRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & (PERM_BAN_MEMBERS | PERM_ADMIN)) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    if req.account_id_hex == rt.manifest.founder_account_hex {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit C-03: non-founders cannot kick Space admins.
    if (rt.effective_perms(&req.account_id_hex) & PERM_ADMIN) != 0
        && acct != rt.manifest.founder_account_hex
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut next_members = rt.members.clone();
    if next_members.remove(&req.account_id_hex).is_none() {
        return Err(StatusCode::NOT_FOUND);
    }
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest
        .admin_accounts
        .retain(|a| a != &req.account_id_hex);
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    next_manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    // Audit C-04: immediately evict kicked user from active voice rooms!
    evict_account_from_voice_rooms(rt, &req.account_id_hex);
    Ok(Json(rt.manifest.clone()))
}

async fn leave_space(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<StatusCode, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    // Prevent stranding a Space without an owner; founder must transfer ownership first.
    if acct == rt.manifest.founder_account_hex {
        return Err(StatusCode::CONFLICT);
    }
    let mut next_members = rt.members.clone();
    if next_members.remove(&acct).is_none() {
        return Err(StatusCode::NOT_FOUND);
    }
    // Audit H05 & H08: capture prev_hash BEFORE mutating admin_accounts!
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.admin_accounts.retain(|a| a != &acct);
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    next_manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    evict_account_from_voice_rooms(rt, &acct);
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct TransferOwnerRequest {
    new_owner_account_hex: String,
}

async fn transfer_owner(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(req): Json<TransferOwnerRequest>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if acct != rt.manifest.founder_account_hex || req.new_owner_account_hex == acct {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut next_members = rt.members.clone();
    let next_owner = next_members
        .get_mut(&req.new_owner_account_hex)
        .filter(|m| !m.banned)
        .ok_or(StatusCode::NOT_FOUND)?;
    if !next_owner.role_ids.iter().any(|r| r == "owner") {
        next_owner.role_ids.push("owner".to_string());
    }
    // Audit C-03 & M08: cleanly strip "owner" role & admin_accounts entry from previous founder!
    if let Some(prev_owner) = next_members.get_mut(&acct) {
        prev_owner.role_ids.retain(|r| r != "owner");
        if prev_owner.role_ids.is_empty() {
            prev_owner.role_ids.push("member".to_string());
        }
    }
    let mut next_manifest = rt.manifest.clone();
    let prev_hash = next_manifest.canonical_hash_hex();
    next_manifest.admin_accounts.retain(|a| a != &acct);
    next_manifest.founder_account_hex = req.new_owner_account_hex.clone();
    if !next_manifest
        .admin_accounts
        .iter()
        .any(|a| a == &req.new_owner_account_hex)
    {
        next_manifest.admin_accounts.push(req.new_owner_account_hex);
    }
    next_manifest.manifest_revision += 1;
    next_manifest.previous_manifest_hash = prev_hash;
    next_manifest.updated_at_ms = now_ms();
    let sorted: Vec<SpaceMemberRecord> = next_members.values().cloned().collect();
    next_manifest.membership_root_hex = MembershipMerkleTree::build(&sorted).root_hex();
    state
        .persist_space_parts(&next_manifest, &next_members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.manifest = next_manifest;
    rt.members = next_members;
    Ok(Json(rt.manifest.clone()))
}

/// Phase 5 Zero-SPOF Standby Replication Snapshot (Primary FI -> Backup AT / Backup PL).
#[derive(Serialize, Deserialize)]
struct SpaceReplicationSnapshot {
    manifest: SpaceManifest,
    members: BTreeMap<String, SpaceMemberRecord>,
    channel_events: BTreeMap<String, Vec<ChannelEvent>>,
    #[serde(default)]
    channel_overlays: BTreeMap<String, HashMap<String, EventOverlay>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    latest_anchor: Option<SpaceManifestAnchor>,
}

async fn export_replication_snapshot(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<SpaceReplicationSnapshot>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & PERM_ADMIN) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H03 & H04: export ALL events AND all overlays (no 200-message truncation!).
    let mut channel_events = BTreeMap::new();
    let mut channel_overlays = BTreeMap::new();
    for (cid, log) in &rt.channels {
        let events = log
            .read_all()
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        channel_events.insert(cid.clone(), events);
        channel_overlays.insert(cid.clone(), log.export_overlays());
    }
    Ok(Json(SpaceReplicationSnapshot {
        manifest: rt.manifest.clone(),
        members: rt.members.clone(),
        channel_events,
        channel_overlays,
        latest_anchor: rt.latest_anchor.clone(),
    }))
}

async fn apply_replication_snapshot(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    Json(mut snap): Json<SpaceReplicationSnapshot>,
) -> Result<Json<SpaceManifest>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    // Audit C-01: strict path-traversal & bounds validation BEFORE touching filesystem!
    if !valid_id(&space_id)
        || snap.manifest.space_id != space_id
        || snap.manifest.channels.len() > 256
        || snap.manifest.channels.iter().any(|c| !valid_id(&c.channel_id))
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    // Validate member map keys match record account_id_hex!
    if snap
        .members
        .iter()
        .any(|(k, v)| k != &v.account_id_hex)
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    // Verify membership Merkle root, revocation root, and member_count!
    let sorted: Vec<SpaceMemberRecord> = snap.members.values().cloned().collect();
    let tree = MembershipMerkleTree::build(&sorted);
    if tree.root_hex() != snap.manifest.membership_root_hex {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut rev = Sha256::new();
    rev.update(b"haydn.space.revocations.v1|");
    for m in sorted.iter().filter(|m| m.banned) {
        rev.update(m.account_id_hex.as_bytes());
        rev.update(b"|");
    }
    if hex::encode(rev.finalize()) != snap.manifest.revocation_root_hex {
        return Err(StatusCode::BAD_REQUEST);
    }
    snap.manifest.member_count = sorted.iter().filter(|m| !m.banned).count() as u64;

    // Phase 7 (Audit H-A2): Validate `snap.latest_anchor` completely BEFORE acquiring locks or touching disk!
    if let Some(ref anchor) = snap.latest_anchor {
        if anchor.space_id != space_id || anchor.manifest_revision > snap.manifest.manifest_revision
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        let (expected_topic, expected_bloom) = quil_topic_and_bloom(&space_id);
        if !anchor
            .quil_topic_hex
            .eq_ignore_ascii_case(&hex::encode(expected_topic))
            || !anchor
                .quil_bloom_filter_hex
                .eq_ignore_ascii_case(&hex::encode(expected_bloom))
            || encode_quil_anchor_frame(anchor).is_none()
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        if anchor.manifest_revision == snap.manifest.manifest_revision
            && !validate_anchor_fields(anchor, &snap.manifest)
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        // Decode & structurally check Falcon RequestProof (and verify signature if signer statement is known).
        let proof_bytes = base64::engine::general_purpose::STANDARD
            .decode(anchor.proof_base64.trim())
            .map_err(|_| StatusCode::BAD_REQUEST)?;
        let proof = RequestProof::decode(&proof_bytes).map_err(|_| StatusCode::BAD_REQUEST)?;
        if hex::encode(proof.account) != anchor.signer_account_hex
            || hex::encode(proof.device) != anchor.signer_device_id_hex
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        let maybe_stmt = {
            let stmts = state.statements.read().await;
            stmts.get(&anchor.signer_account_hex).cloned()
        };
        if let Some(stmt) = maybe_stmt {
            if anchor.manifest_revision == snap.manifest.manifest_revision
                && !anchor.signed_origin.is_empty()
            {
                let route_target = format!("/v1/spaces/{space_id}/anchor");
                let scoped = origin_scoped_target(&anchor.signed_origin, &route_target);
                let expected_body = canonical_anchor_body(&snap.manifest);
                proof
                    .verify(
                        &stmt,
                        "POST",
                        &scoped,
                        &expected_body,
                        anchor.anchored_at_ms / 1000,
                    )
                    .map_err(|_| StatusCode::BAD_REQUEST)?;
            }
        }
    }

    let mut spaces = state.spaces.write().await;
    if let Some(existing) = spaces.get(&space_id) {
        // Audit C-01: when Space already exists on this hub, authorize STRICTLY against EXISTING admins!
        if (existing.effective_perms(&acct) & PERM_ADMIN) == 0 {
            return Err(StatusCode::FORBIDDEN);
        }
        if snap.manifest.manifest_revision < existing.manifest.manifest_revision {
            return Err(StatusCode::CONFLICT);
        }
        // Audit H05: reject forked manifests at identical revision!
        if snap.manifest.manifest_revision == existing.manifest.manifest_revision
            && snap.manifest.canonical_hash_hex() != existing.manifest.canonical_hash_hex()
        {
            return Err(StatusCode::CONFLICT);
        }
        // Audit H-A2: enforce consecutive hash-chain continuity!
        if snap.manifest.manifest_revision == existing.manifest.manifest_revision + 1
            && snap.manifest.previous_manifest_hash != existing.manifest.canonical_hash_hex()
        {
            return Err(StatusCode::CONFLICT);
        }
        // Audit H-A2: forbid rolling back an existing Space's anchor checkpoint!
        if let Some(ref existing_anchor) = existing.latest_anchor {
            if let Some(ref incoming_anchor) = snap.latest_anchor {
                if incoming_anchor.manifest_revision < existing_anchor.manifest_revision {
                    return Err(StatusCode::CONFLICT);
                }
            }
        }
    } else {
        let is_snap_admin = snap.manifest.founder_account_hex == acct
            || snap.manifest.admin_accounts.iter().any(|a| a == &acct);
        if !is_snap_admin {
            return Err(StatusCode::FORBIDDEN);
        }
    }

    let mut channels = HashMap::new();
    let mut fanout = HashMap::new();
    for ch in &snap.manifest.channels {
        let log_dir = state
            .config
            .data_dir
            .join("spaces")
            .join(&space_id)
            .join("channels")
            .join(&ch.channel_id);
        let mut log = SegmentedChannelLog::open(&log_dir, state.config.max_segment_bytes)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        if let Some(evs) = snap.channel_events.get(&ch.channel_id) {
            for ev in evs {
                let mut sanitized = ev.clone();
                // Audit C-01: never blindly trust caller-claimed `signature_verified: true` on replicated events!
                sanitized.signature_verified = false;
                log.append_with_exact_seq(sanitized)
                    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            }
        }
        // Audit H04: reconcile replicated edits/deletes/pins/reactions!
        if let Some(ovs) = snap.channel_overlays.remove(&ch.channel_id) {
            log.merge_overlays(ovs)
                .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        }
        channels.insert(ch.channel_id.clone(), log);
        let (tx, _) = broadcast::channel(512);
        fanout.insert(ch.channel_id.clone(), tx);
    }
    state
        .persist_space_parts(&snap.manifest, &snap.members)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    if let Some(ref anchor) = snap.latest_anchor {
        state
            .persist_space_anchor(&space_id, anchor)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    } else {
        // Audit H-A2: remove any stale anchor.json so restarts cannot resurrect an obsolete checkpoint!
        state.remove_space_anchor(&space_id);
    }
    let (voice_tx, _) = broadcast::channel(64);
    let rt = SpaceRuntime {
        manifest: snap.manifest.clone(),
        members: snap.members,
        channels,
        fanout,
        voice_rooms: HashMap::new(),
        mod_muted_accounts: HashMap::new(),
        voice_fanout: voice_tx,
        slow_mode_last_ms: HashMap::new(),
        latest_anchor: snap.latest_anchor,
    };
    spaces.insert(space_id, rt);
    Ok(Json(snap.manifest))
}

#[derive(Deserialize)]
struct SearchQuery {
    q: String,
    #[serde(default = "default_event_limit")]
    limit: usize,
}

async fn search_channel_events(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    Query(q): Query<SearchQuery>,
) -> Result<Json<Vec<ChannelEvent>>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) {
        return Err(StatusCode::FORBIDDEN);
    }
    let ch_def = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id)
        .ok_or(StatusCode::NOT_FOUND)?;
    if (rt.effective_perms(&acct) & ch_def.min_read_perm) != ch_def.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    if ch_def.privacy_tier == ChannelPrivacyTier::PrivateVault {
        return Ok(Json(Vec::new()));
    }
    let log = rt.channels.get(&channel_id).ok_or(StatusCode::NOT_FOUND)?;
    let hits = log
        .search(&q.q, q.limit)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    Ok(Json(hits))
}

#[derive(Deserialize)]
struct DigestCursor {
    space_id: String,
    channel_id: String,
    seen_seq: u64,
}

#[derive(Deserialize)]
struct DigestsRequest {
    cursors: Vec<DigestCursor>,
}

async fn get_unread_digests(
    State(state): State<Arc<SpaceNodeState>>,
    headers: HeaderMap,
    Json(req): Json<DigestsRequest>,
) -> Result<Json<Vec<SpaceDigestEntry>>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let mut out = Vec::with_capacity(req.cursors.len().min(200));
    for c in req.cursors.into_iter().take(200) {
        let Some(rt) = spaces.get(&c.space_id) else {
            continue;
        };
        if rt.members.get(&acct).is_none_or(|m| m.banned) {
            continue;
        }
        let Some(ch_def) = rt
            .manifest
            .channels
            .iter()
            .find(|ch| ch.channel_id == c.channel_id)
        else {
            continue;
        };
        let perms = rt.effective_perms(&acct);
        if (perms & ch_def.min_read_perm) != ch_def.min_read_perm {
            continue;
        }
        let Some(log) = rt.channels.get(&c.channel_id) else {
            continue;
        };
        let latest = log.latest_seq();
        let unread = latest.saturating_sub(c.seen_seq);
        let (preview, ts) = match log.latest_event().ok().flatten() {
            Some(ev) => {
                let text = if ch_def.privacy_tier == ChannelPrivacyTier::PrivateVault {
                    "Encrypted message".to_string()
                } else {
                    ev.body.chars().take(80).collect()
                };
                (text, ev.created_at_ms)
            }
            None => (String::new(), 0),
        };
        out.push(SpaceDigestEntry {
            space_id: c.space_id,
            channel_id: c.channel_id,
            latest_seq: latest,
            unread_count: unread,
            latest_preview: preview,
            latest_at_ms: ts,
        });
    }
    Ok(Json(out))
}

#[derive(Serialize)]
struct SpaceAnchorStatus {
    space_id: String,
    quil_topic_hex: String,
    quil_bloom_filter_hex: String,
    current_manifest_revision: u64,
    current_anchor_digest_hex: String,
    matches_current_manifest: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    anchor: Option<SpaceManifestAnchor>,
}

async fn get_space_anchor(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<SpaceAnchorStatus>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) || (rt.effective_perms(&acct) & PERM_READ) == 0
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let (topic, bloom) = quil_topic_and_bloom(&space_id);
    let digest = rt.manifest.anchor_digest_hex();
    let matches_current_manifest = rt
        .latest_anchor
        .as_ref()
        .is_some_and(|a| validate_anchor_fields(a, &rt.manifest));
    Ok(Json(SpaceAnchorStatus {
        space_id,
        quil_topic_hex: hex::encode(topic),
        quil_bloom_filter_hex: hex::encode(bloom),
        current_manifest_revision: rt.manifest.manifest_revision,
        current_anchor_digest_hex: digest,
        matches_current_manifest,
        anchor: rt.latest_anchor.clone(),
    }))
}

#[derive(Deserialize)]
struct PublishAnchorRequest {
    space_id: String,
    manifest_revision: u64,
    anchor_digest_hex: String,
}

async fn publish_space_anchor(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
    raw_body: Bytes,
) -> Result<Json<SpaceManifestAnchor>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if !valid_id(&space_id) || raw_body.len() > 8192 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let req: PublishAnchorRequest =
        serde_json::from_slice(&raw_body).map_err(|_| StatusCode::BAD_REQUEST)?;
    if req.space_id != space_id {
        return Err(StatusCode::BAD_REQUEST);
    }
    // Pre-check existence, admin permission, and matching revision/digest BEFORE offloading Falcon verification!
    {
        let spaces = state.spaces.read().await;
        let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
        if rt.members.get(&acct).is_none_or(|m| m.banned)
            || (rt.effective_perms(&acct) & PERM_ADMIN) == 0
        {
            return Err(StatusCode::FORBIDDEN);
        }
        let expected_digest = rt.manifest.anchor_digest_hex();
        if req.manifest_revision != rt.manifest.manifest_revision
            || !req.anchor_digest_hex.eq_ignore_ascii_case(&expected_digest)
        {
            return Err(StatusCode::CONFLICT);
        }
        if rt
            .latest_anchor
            .as_ref()
            .is_some_and(|prev| req.manifest_revision < prev.manifest_revision)
        {
            return Err(StatusCode::CONFLICT);
        }
    }

    let proof_b64 = extract_proof_header(&headers)?;
    let stmt = {
        let stmts = state.statements.read().await;
        stmts.get(&acct).cloned().ok_or(StatusCode::UNAUTHORIZED)?
    };
    let stmt_rev = stmt.revision;
    let route_target = format!("/v1/spaces/{space_id}/anchor");
    let (proof_acct, device_hex, _, verified_b64) = verify_request_proof_offloaded(
        state.clone(),
        proof_b64,
        stmt,
        "POST",
        route_target,
        raw_body,
    )
    .await?;
    if proof_acct != acct {
        return Err(StatusCode::UNAUTHORIZED);
    }

    // Re-confirm statement revision & device authorization remained valid across async proof verification.
    let still_authorized = {
        let stmts = state.statements.read().await;
        stmts.get(&acct).is_some_and(|s| {
            s.revision == stmt_rev && s.devices.iter().any(|d| hex::encode(d.id()) == device_hex)
        })
    };
    if !still_authorized {
        return Err(StatusCode::UNAUTHORIZED);
    }

    // Build anchor and encode exact Quilibrium Dispatch InboxMessagePut frame outside the lock.
    let (mut anchor, frame) = {
        let spaces = state.spaces.read().await;
        let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
        if rt.members.get(&acct).is_none_or(|m| m.banned)
            || (rt.effective_perms(&acct) & PERM_ADMIN) == 0
        {
            return Err(StatusCode::FORBIDDEN);
        }
        let expected_digest = rt.manifest.anchor_digest_hex();
        if req.manifest_revision != rt.manifest.manifest_revision
            || !req.anchor_digest_hex.eq_ignore_ascii_case(&expected_digest)
        {
            return Err(StatusCode::CONFLICT);
        }
        if rt
            .latest_anchor
            .as_ref()
            .is_some_and(|prev| req.manifest_revision < prev.manifest_revision)
        {
            return Err(StatusCode::CONFLICT);
        }
        let (topic, bloom) = quil_topic_and_bloom(&space_id);
        let anchor = SpaceManifestAnchor {
            space_id: space_id.clone(),
            manifest_revision: rt.manifest.manifest_revision,
            anchor_digest_hex: expected_digest,
            previous_manifest_hash: rt.manifest.previous_manifest_hash.clone(),
            membership_root_hex: rt.manifest.membership_root_hex.clone(),
            revocation_root_hex: rt.manifest.revocation_root_hex.clone(),
            active_hubs: rt.manifest.active_hubs.clone(),
            quil_topic_hex: hex::encode(topic),
            quil_bloom_filter_hex: hex::encode(bloom),
            signer_account_hex: acct.clone(),
            signer_device_id_hex: device_hex,
            signed_origin: state.config.public_origin.clone(),
            signer_statement_revision: stmt_rev,
            anchored_at_ms: now_ms(),
            proof_base64: verified_b64,
            quil_dispatch_status: "local_verified_checkpoint".to_string(),
        };
        let frame =
            encode_quil_anchor_frame(&anchor).ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
        (anchor, frame)
    };

    // If a Quilibrium node address is configured, dispatch the encoded frame over PQNoise
    // strictly honoring `enable_mainnet_anchor_broadcast` (loopback-only by default!).
    if let Some(ref addr) = state.config.quil_node_addr {
        let receipt = haydn_quil_client::pqnoise::dispatch_inbox_put_pqnoise(
            addr,
            state.config.quil_peer_id.as_deref(),
            state.config.enable_mainnet_anchor_broadcast,
            &frame,
        )
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
        anchor.quil_dispatch_status = format!("quil_broadcast_confirmed:{receipt}");
    }

    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.manifest.manifest_revision != anchor.manifest_revision
        || !rt
            .manifest
            .anchor_digest_hex()
            .eq_ignore_ascii_case(&anchor.anchor_digest_hex)
    {
        return Err(StatusCode::CONFLICT);
    }
    state
        .persist_space_anchor(&space_id, &anchor)
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    rt.latest_anchor = Some(anchor.clone());
    Ok(Json(anchor))
}

async fn get_space_voice(
    State(state): State<Arc<SpaceNodeState>>,
    Path(space_id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<SpaceVoiceSnapshot>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    if rt.members.get(&acct).is_none_or(|m| m.banned) || (rt.effective_perms(&acct) & PERM_READ) == 0 {
        return Err(StatusCode::FORBIDDEN);
    }
    Ok(Json(rt.voice_snapshot_for(&acct)))
}

/// Centralized Stage moderation hierarchy check (Audit H-S1):
/// - Caller must be non-banned and hold `PERM_MANAGE_MESSAGES | PERM_ADMIN`.
/// - Non-founders CANNOT demote or mod-mute the Space founder.
/// - Non-admin moderators CANNOT target `PERM_ADMIN` holders.
fn can_moderate_stage_target(rt: &SpaceRuntime, caller_acct: &str, target_acct: &str) -> bool {
    if rt.members.get(caller_acct).is_none_or(|m| m.banned) {
        return false;
    }
    let caller_perms = rt.effective_perms(caller_acct);
    if (caller_perms & (PERM_MANAGE_MESSAGES | PERM_ADMIN)) == 0 {
        return false;
    }
    let is_caller_founder = caller_acct == rt.manifest.founder_account_hex;
    let is_caller_admin = (caller_perms & PERM_ADMIN) != 0;
    let is_target_founder = target_acct == rt.manifest.founder_account_hex;
    let is_target_admin = (rt.effective_perms(target_acct) & PERM_ADMIN) != 0;
    if is_target_founder && !is_caller_founder {
        return false;
    }
    if is_target_admin && !is_caller_admin {
        return false;
    }
    true
}

fn apply_stage_role_change(
    rt: &mut SpaceRuntime,
    caller_acct: &str,
    channel_id: &str,
    target_account: &str,
    role: VoiceStageRole,
) -> Result<(), &'static str> {
    let ch = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id && c.kind == SpaceChannelKind::AudioStage)
        .ok_or("not_found")?;
    if (rt.effective_perms(caller_acct) & ch.min_read_perm) != ch.min_read_perm {
        return Err("forbidden");
    }
    if !can_moderate_stage_target(rt, caller_acct, target_account) {
        return Err("forbidden");
    }
    let room = rt.voice_rooms.get_mut(channel_id).ok_or("not_found")?;
    let speakers_other = room
        .iter()
        .filter(|(k, (_, p))| *k != target_account && p.role == VoiceStageRole::Speaker)
        .count();
    if role == VoiceStageRole::Speaker && speakers_other >= MAX_STAGE_SPEAKERS {
        return Err("speaker_limit_reached");
    }
    let (_, target) = room.get_mut(target_account).ok_or("not_found")?;
    // Prevent a mod-muted moderator from clearing their own mod-mute by promoting themselves.
    let was_listener = target.role == VoiceStageRole::Listener;
    let changed = target.role != role || target.hand_raised;
    target.role = role;
    target.hand_raised = false;
    if role == VoiceStageRole::Listener {
        target.muted = true;
        target.speaking = false;
    } else if was_listener && caller_acct != target_account {
        // Explicit promotion of a Listener by another moderator clears mod-mute.
        target.muted_by_mod = false;
        if let Some(mutes) = rt.mod_muted_accounts.get_mut(channel_id) {
            mutes.remove(target_account);
        }
    }
    if changed {
        rt.broadcast_voice_state();
    }
    Ok(())
}

fn apply_stage_mod_mute(
    rt: &mut SpaceRuntime,
    caller_acct: &str,
    channel_id: &str,
    target_account: &str,
    muted: bool,
) -> Result<(), &'static str> {
    let ch = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id && c.kind == SpaceChannelKind::AudioStage)
        .ok_or("not_found")?;
    if (rt.effective_perms(caller_acct) & ch.min_read_perm) != ch.min_read_perm {
        return Err("forbidden");
    }
    if !can_moderate_stage_target(rt, caller_acct, target_account) {
        return Err("forbidden");
    }
    if !muted && caller_acct == target_account && target_account != rt.manifest.founder_account_hex {
        // Non-founder mod cannot lift their own mod-mute.
        return Err("forbidden");
    }
    let mutes = rt
        .mod_muted_accounts
        .entry(channel_id.to_string())
        .or_default();
    if muted {
        mutes.insert(target_account.to_string());
    } else {
        mutes.remove(target_account);
    }
    if let Some((_, target)) = rt
        .voice_rooms
        .get_mut(channel_id)
        .and_then(|r| r.get_mut(target_account))
    {
        if target.muted_by_mod != muted || (muted && !target.muted) {
            target.muted_by_mod = muted;
            if muted {
                target.muted = true;
                target.speaking = false;
            }
            rt.broadcast_voice_state();
        }
    }
    Ok(())
}

#[derive(Deserialize)]
struct StageRoleRequest {
    target_account: String,
    role: VoiceStageRole,
}

async fn rest_set_stage_role(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    Json(req): Json<StageRoleRequest>,
) -> Result<Json<SpaceVoiceSnapshot>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    match apply_stage_role_change(rt, &acct, &channel_id, &req.target_account, req.role) {
        Ok(()) => Ok(Json(rt.voice_snapshot_for(&acct))),
        Err("forbidden") => Err(StatusCode::FORBIDDEN),
        Err("speaker_limit_reached") => Err(StatusCode::CONFLICT),
        Err(_) => Err(StatusCode::NOT_FOUND),
    }
}

#[derive(Deserialize)]
struct StageModMuteRequest {
    target_account: String,
    muted: bool,
}

async fn rest_mod_mute_stage(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
    Json(req): Json<StageModMuteRequest>,
) -> Result<Json<SpaceVoiceSnapshot>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut spaces = state.spaces.write().await;
    let rt = spaces.get_mut(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    match apply_stage_mod_mute(rt, &acct, &channel_id, &req.target_account, req.muted) {
        Ok(()) => Ok(Json(rt.voice_snapshot_for(&acct))),
        Err("forbidden") => Err(StatusCode::FORBIDDEN),
        Err(_) => Err(StatusCode::NOT_FOUND),
    }
}

async fn issue_stage_sfu_token(
    State(state): State<Arc<SpaceNodeState>>,
    Path((space_id, channel_id)): Path<(String, String)>,
    headers: HeaderMap,
) -> Result<Json<StageSfuGrant>, StatusCode> {
    let acct = extract_authed_account(&state, &headers)
        .await
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let spaces = state.spaces.read().await;
    let rt = spaces.get(&space_id).ok_or(StatusCode::NOT_FOUND)?;
    let member = rt
        .members
        .get(&acct)
        .filter(|m| !m.banned)
        .ok_or(StatusCode::FORBIDDEN)?;
    let perms = rt.effective_perms(&acct);
    let ch = rt
        .manifest
        .channels
        .iter()
        .find(|c| c.channel_id == channel_id && c.kind == SpaceChannelKind::AudioStage)
        .ok_or(StatusCode::NOT_FOUND)?;
    if (perms & ch.min_read_perm) != ch.min_read_perm {
        return Err(StatusCode::FORBIDDEN);
    }
    // Audit H-S2: require confirmed room membership so speaker slots are atomically reserved!
    let (_, p) = rt
        .voice_rooms
        .get(&channel_id)
        .and_then(|room| room.get(&acct))
        .ok_or(StatusCode::CONFLICT)?;
    Ok(Json(issue_audio_only_sfu_grant(
        state.config.sfu.as_ref(),
        &space_id,
        &channel_id,
        &acct,
        &member.display_name,
        p.role,
        p.muted_by_mod,
        now_ms(),
    )))
}

const WS_SEND_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);

async fn ws_send_timed(socket: &mut WebSocket, msg: String) -> bool {
    tokio::time::timeout(WS_SEND_TIMEOUT, socket.send(Message::Text(msg.into())))
        .await
        .is_ok_and(|res| res.is_ok())
}

/// Audit H-08: strict RFC 4566 media-line parser for hosted audio-only voice rooms.
/// Requires at least one `m=audio` section and rejects ANY non-audio media section (`m=video`, `m=application`, etc.).
fn is_strict_audio_only_sdp(payload: &str) -> bool {
    let mut saw_audio = false;
    for raw_line in payload.lines() {
        let line = raw_line.trim_end_matches('\r');
        if let Some(rest) = line.strip_prefix("m=").or_else(|| line.strip_prefix("M=")) {
            let media_type = rest.split_ascii_whitespace().next().unwrap_or("");
            if media_type.eq_ignore_ascii_case("audio") {
                saw_audio = true;
            } else {
                return false;
            }
        }
    }
    saw_audio
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
enum WsClientCmd {
    Auth {
        token: String,
    },
    SubscribeForeground {
        space_id: String,
        channel_id: String,
    },
    SubscribeSpace {
        space_id: String,
    },
    VoiceJoin {
        space_id: String,
        channel_id: String,
        #[serde(default)]
        muted: bool,
    },
    VoiceMute {
        muted: bool,
        #[serde(default)]
        speaking: bool,
    },
    VoiceRaiseHand {
        raised: bool,
    },
    VoiceSetRole {
        space_id: String,
        channel_id: String,
        target_account: String,
        role: VoiceStageRole,
    },
    VoiceModMute {
        space_id: String,
        channel_id: String,
        target_account: String,
        muted: bool,
    },
    VoiceLeave,
    VoiceSignal {
        space_id: String,
        channel_id: String,
        to_account: String,
        kind: String,
        payload: String,
    },
    Park,
}

async fn ws_streams(
    ws: WebSocketUpgrade,
    State(state): State<Arc<SpaceNodeState>>,
) -> impl IntoResponse {
    // Audit H-08: bound WebSocket frame/message size to 64 KiB against memory DoS.
    ws.max_message_size(64 * 1024)
        .max_frame_size(64 * 1024)
        .on_upgrade(move |socket| handle_ws(socket, state))
}

async fn remove_from_voice_room(
    state: &SpaceNodeState,
    active_voice: &mut Option<(String, String)>,
    acct: &str,
    conn_id: u64,
) {
    if let Some((prev_sid, prev_cid)) = active_voice.take() {
        let mut spaces = state.spaces.write().await;
        if let Some(rt) = spaces.get_mut(&prev_sid) {
            if let Some(room) = rt.voice_rooms.get_mut(&prev_cid) {
                // Audit H14: only remove if this connection owns the room entry.
                if room.get(acct).is_some_and(|(id, _)| *id == conn_id) {
                    room.remove(acct);
                    if room.is_empty() {
                        rt.voice_rooms.remove(&prev_cid);
                    }
                    rt.broadcast_voice_state();
                }
            }
        }
    }
    let mut inbox = state.voice_inbox.write().await;
    if inbox.get(acct).is_some_and(|(id, _)| *id == conn_id) {
        inbox.remove(acct);
    }
}

async fn handle_ws(mut socket: WebSocket, state: Arc<SpaceNodeState>) {
    state.active_ws.fetch_add(1, Ordering::Relaxed);
    let conn_id = state.next_ws_conn_id.fetch_add(1, Ordering::Relaxed);
    let mut authed_acct: Option<String> = None;
    let mut authed_token: Option<String> = None;
    let mut sub_rx: Option<broadcast::Receiver<Arc<ChannelEvent>>> = None;
    let mut sub_target: Option<(String, String)> = None;
    let mut voice_rx: Option<broadcast::Receiver<Arc<String>>> = None;
    let mut voice_space_id: Option<String> = None;
    // Audit H-08: bounded voice inbox channel so a stalled client cannot exhaust RAM.
    let (direct_tx, mut direct_rx) = mpsc::channel::<String>(64);
    let mut active_voice: Option<(String, String)> = None;

    loop {
        tokio::select! {
            incoming = socket.recv() => {
                let Some(Ok(msg)) = incoming else { break; };
                let Message::Text(txt) = msg else { continue; };
                let Ok(cmd) = serde_json::from_str::<WsClientCmd>(&txt) else { continue; };
                match cmd {
                    WsClientCmd::Auth { token } => {
                        if let Some(acct) = verify_active_session_token(&state, &token).await {
                            state.parked_sessions.write().await.remove(&acct);
                            // Audit H13/H-02: do NOT overwrite `voice_inbox` on generic Auth!
                            // Only `VoiceJoin` binds this connection as the account's active voice endpoint.
                            authed_acct = Some(acct);
                            authed_token = Some(token);
                            if !ws_send_timed(&mut socket, "{\"ok\":true,\"op\":\"authed\"}".to_string()).await {
                                break;
                            }
                        } else {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                    }
                    WsClientCmd::SubscribeForeground { space_id, channel_id } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        // Audit C-02/H18: extract snapshot and DROP `spaces` read lock BEFORE awaiting `socket.send`!
                        let sub_result = {
                            let spaces = state.spaces.read().await;
                            spaces.get(&space_id).and_then(|rt| {
                                let allowed = rt.members.get(acct).is_some_and(|m| !m.banned)
                                    && rt.manifest.channels.iter()
                                        .find(|c| c.channel_id == channel_id)
                                        .is_some_and(|c| (rt.effective_perms(acct) & c.min_read_perm) == c.min_read_perm);
                                if !allowed {
                                    return None;
                                }
                                let tx = rt.fanout.get(&channel_id)?;
                                let snap = rt.voice_snapshot();
                                let vjson = serde_json::to_string(&serde_json::json!({
                                    "type": "voice_state",
                                    "space_id": snap.space_id,
                                    "channels": snap.channels,
                                })).ok();
                                Some((tx.subscribe(), rt.voice_fanout.subscribe(), vjson))
                            })
                        };
                        if let Some((new_sub_rx, new_voice_rx, vjson)) = sub_result {
                            sub_rx = Some(new_sub_rx);
                            sub_target = Some((space_id.clone(), channel_id.clone()));
                            voice_rx = Some(new_voice_rx);
                            voice_space_id = Some(space_id.clone());
                            if !ws_send_timed(&mut socket, "{\"ok\":true,\"op\":\"subscribed\"}".to_string()).await {
                                break;
                            }
                            if let Some(vjson) = vjson {
                                if !ws_send_timed(&mut socket, vjson).await {
                                    break;
                                }
                            }
                        }
                    }
                    WsClientCmd::SubscribeSpace { space_id } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        // Audit C-02/H18: DROP `spaces` read lock BEFORE awaiting `socket.send`!
                        let sub_result = {
                            let spaces = state.spaces.read().await;
                            spaces.get(&space_id).and_then(|rt| {
                                if rt.members.get(acct).is_none_or(|m| m.banned)
                                    || (rt.effective_perms(acct) & PERM_READ) == 0
                                {
                                    return None;
                                }
                                let snap = rt.voice_snapshot();
                                let vjson = serde_json::to_string(&serde_json::json!({
                                    "type": "voice_state",
                                    "space_id": snap.space_id,
                                    "channels": snap.channels,
                                })).ok();
                                Some((rt.voice_fanout.subscribe(), vjson))
                            })
                        };
                        if let Some((new_voice_rx, vjson)) = sub_result {
                            voice_rx = Some(new_voice_rx);
                            voice_space_id = Some(space_id.clone());
                            if let Some(vjson) = vjson {
                                if !ws_send_timed(&mut socket, vjson).await {
                                    break;
                                }
                            }
                        }
                    }
                    WsClientCmd::VoiceJoin { space_id, channel_id, muted } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        remove_from_voice_room(&state, &mut active_voice, acct, conn_id).await;
                        // Audit C-02/H18: DROP `spaces` write lock BEFORE awaiting `socket.send`!
                        enum JoinOutcome {
                            Joined(broadcast::Receiver<Arc<String>>, Option<String>),
                            Full,
                            Denied,
                        }
                        let outcome = {
                            let mut spaces = state.spaces.write().await;
                            if let Some(rt) = spaces.get_mut(&space_id) {
                                let is_audio_stage = rt.manifest.channels.iter().any(|c| {
                                    c.channel_id == channel_id
                                        && c.kind == SpaceChannelKind::AudioStage
                                        && (rt.effective_perms(acct) & c.min_read_perm) == c.min_read_perm
                                });
                                if !is_audio_stage {
                                    JoinOutcome::Denied
                                } else if let Some(member) = rt.members.get(acct).filter(|m| !m.banned) {
                                    let display_name = member.display_name.clone();
                                    let caller_perms = rt.effective_perms(acct);
                                    let is_mod = (caller_perms & (PERM_MANAGE_MESSAGES | PERM_ADMIN)) != 0;
                                    // Preserve active moderator mute across disconnect/rejoin!
                                    let persisted_mod_mute = rt
                                        .mod_muted_accounts
                                        .get(&channel_id)
                                        .is_some_and(|s| s.contains(acct));
                                    let room = rt.voice_rooms.entry(channel_id.clone()).or_default();
                                    if !room.contains_key(acct) && room.len() >= MAX_STAGE_PARTICIPANTS {
                                        JoinOutcome::Full
                                    } else {
                                        let speaker_count = room
                                            .iter()
                                            .filter(|(k, (_, p))| *k != acct && p.role == VoiceStageRole::Speaker)
                                            .count();
                                        let assigned_role = if (state.config.sfu.is_none() || is_mod)
                                            && speaker_count < MAX_STAGE_SPEAKERS
                                        {
                                            VoiceStageRole::Speaker
                                        } else {
                                            VoiceStageRole::Listener
                                        };
                                        let effective_muted =
                                            assigned_role == VoiceStageRole::Listener
                                                || persisted_mod_mute
                                                || muted;
                                        let participant = VoiceParticipant {
                                            account_id_hex: acct.clone(),
                                            display_name,
                                            muted: effective_muted,
                                            speaking: false,
                                            joined_at_ms: now_ms(),
                                            role: assigned_role,
                                            hand_raised: false,
                                            muted_by_mod: persisted_mod_mute,
                                        };
                                        room.insert(acct.clone(), (conn_id, participant));
                                        let rx = rt.voice_fanout.subscribe();
                                        rt.broadcast_voice_state();
                                        let snap = rt.voice_snapshot_for(acct);
                                        let vjson = serde_json::to_string(&serde_json::json!({
                                            "type": "voice_state",
                                            "space_id": snap.space_id,
                                            "channels": snap.channels,
                                        })).ok();
                                        JoinOutcome::Joined(rx, vjson)
                                    }
                                } else {
                                    JoinOutcome::Denied
                                }
                            } else {
                                JoinOutcome::Denied
                            }
                        };
                        match outcome {
                            JoinOutcome::Joined(new_voice_rx, vjson) => {
                                // Audit H13/H-02: bind `voice_inbox` ONLY when actually joining voice!
                                state.voice_inbox.write().await.insert(acct.clone(), (conn_id, direct_tx.clone()));
                                voice_rx = Some(new_voice_rx);
                                voice_space_id = Some(space_id.clone());
                                active_voice = Some((space_id.clone(), channel_id.clone()));
                                if let Some(vjson) = vjson {
                                    if !ws_send_timed(&mut socket, vjson).await {
                                        break;
                                    }
                                }
                            }
                            JoinOutcome::Full => {
                                if !ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"voice_room_full\"}".to_string()).await {
                                    break;
                                }
                            }
                            JoinOutcome::Denied => {}
                        }
                    }
                    WsClientCmd::VoiceMute { muted, speaking } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        if let Some((ref sid, ref cid)) = active_voice {
                            let mut spaces = state.spaces.write().await;
                            if let Some(rt) = spaces.get_mut(sid) {
                                if let Some((id, p)) = rt.voice_rooms.get_mut(cid).and_then(|r| r.get_mut(acct)) {
                                    if *id == conn_id {
                                        let (next_muted, next_speaking) =
                                            if p.role == VoiceStageRole::Listener || p.muted_by_mod {
                                                (true, false)
                                            } else {
                                                (muted, if muted { false } else { speaking })
                                            };
                                        if p.muted != next_muted || p.speaking != next_speaking {
                                            p.muted = next_muted;
                                            p.speaking = next_speaking;
                                            rt.broadcast_voice_state();
                                        }
                                    }
                                }
                            }
                        }
                    }
                    WsClientCmd::VoiceRaiseHand { raised } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        if let Some((ref sid, ref cid)) = active_voice {
                            let mut spaces = state.spaces.write().await;
                            if let Some(rt) = spaces.get_mut(sid) {
                                if let Some((id, p)) = rt.voice_rooms.get_mut(cid).and_then(|r| r.get_mut(acct)) {
                                    if *id == conn_id && p.hand_raised != raised {
                                        p.hand_raised = raised;
                                        rt.broadcast_voice_state();
                                    }
                                }
                            }
                        }
                    }
                    WsClientCmd::VoiceSetRole { space_id, channel_id, target_account, role } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        let err_msg: Option<&'static str> = {
                            let mut spaces = state.spaces.write().await;
                            match spaces.get_mut(&space_id) {
                                Some(rt) => match apply_stage_role_change(rt, acct, &channel_id, &target_account, role) {
                                    Ok(()) => None,
                                    Err("forbidden") => Some("{\"ok\":false,\"error\":\"forbidden\"}"),
                                    Err("speaker_limit_reached") => Some("{\"ok\":false,\"error\":\"speaker_limit_reached\"}"),
                                    Err(_) => None,
                                },
                                None => None,
                            }
                        };
                        if let Some(msg) = err_msg {
                            if !ws_send_timed(&mut socket, msg.to_string()).await {
                                break;
                            }
                        }
                    }
                    WsClientCmd::VoiceModMute { space_id, channel_id, target_account, muted } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        let err_msg: Option<&'static str> = {
                            let mut spaces = state.spaces.write().await;
                            match spaces.get_mut(&space_id) {
                                Some(rt) => match apply_stage_mod_mute(rt, acct, &channel_id, &target_account, muted) {
                                    Ok(()) => None,
                                    Err("forbidden") => Some("{\"ok\":false,\"error\":\"forbidden\"}"),
                                    Err(_) => None,
                                },
                                None => None,
                            }
                        };
                        if let Some(msg) = err_msg {
                            if !ws_send_timed(&mut socket, msg.to_string()).await {
                                break;
                            }
                        }
                    }
                    WsClientCmd::VoiceLeave => {
                        if let Some(ref acct) = authed_acct {
                            remove_from_voice_room(&state, &mut active_voice, acct, conn_id).await;
                        }
                    }
                    WsClientCmd::VoiceSignal { space_id, channel_id, to_account, kind, payload } => {
                        let (Some(ref acct), Some(ref tok)) = (&authed_acct, &authed_token) else { continue; };
                        if verify_active_session_token(&state, tok).await.is_none() {
                            let _ = ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"unauthorized\"}".to_string()).await;
                            break;
                        }
                        if to_account == *acct {
                            continue;
                        }
                        let valid_kind = matches!(kind.as_str(), "offer" | "answer" | "ice");
                        // Audit H-08: Hosted Spaces are strictly AUDIO-ONLY!
                        // Offers/answers must pass strict `m=audio`-only SDP validation (rejects m=video, m=application, etc.).
                        let audio_ok = match kind.as_str() {
                            "offer" | "answer" => payload.len() <= 32 * 1024 && is_strict_audio_only_sdp(&payload),
                            "ice" => payload.len() <= 4096 && !payload.to_ascii_lowercase().contains("m=video"),
                            _ => false,
                        };
                        if !valid_kind || !audio_ok {
                            if !ws_send_timed(&mut socket, "{\"ok\":false,\"error\":\"audio_only_voice\"}".to_string()).await {
                                break;
                            }
                            continue;
                        }
                        // Disable mesh WS signaling when external SFU mode is configured (zero listener spam!).
                        if state.config.sfu.is_some() {
                            continue;
                        }
                        let target_conn_id = {
                            let spaces = state.spaces.read().await;
                            spaces.get(&space_id).and_then(|rt| {
                                let caller_ok = rt.members.get(acct).is_some_and(|m| !m.banned);
                                let target_ok = rt.members.get(&to_account).is_some_and(|m| !m.banned);
                                if !caller_ok || !target_ok {
                                    return None;
                                }
                                let room = rt.voice_rooms.get(&channel_id)?;
                                let sender_ok = room.get(acct).is_some_and(|(id, p)| {
                                    *id == conn_id && (kind != "offer" || p.role == VoiceStageRole::Speaker)
                                });
                                if !sender_ok {
                                    return None;
                                }
                                room.get(&to_account).map(|(tid, _)| *tid)
                            })
                        };
                        if let Some(dest_conn_id) = target_conn_id {
                            let inbox = state.voice_inbox.read().await;
                            if let Some((inbox_conn_id, tx)) = inbox.get(&to_account) {
                                if *inbox_conn_id == dest_conn_id {
                                    if let Ok(fwd) = serde_json::to_string(&serde_json::json!({
                                        "type": "voice_signal",
                                        "space_id": space_id,
                                        "channel_id": channel_id,
                                        "from_account": acct,
                                        "kind": kind,
                                        "payload": payload,
                                    })) {
                                        // Bounded try_send: drops under extreme backpressure instead of blocking or OOMing.
                                        let _ = tx.try_send(fwd);
                                    }
                                }
                            }
                        }
                    }
                    WsClientCmd::Park => {
                        if let Some(ref acct) = authed_acct {
                            remove_from_voice_room(&state, &mut active_voice, acct, conn_id).await;
                            state.parked_sessions.write().await.insert(acct.clone(), now_ms());
                        }
                        break;
                    }
                }
            }
            ev = async {
                match sub_rx.as_mut() {
                    Some(rx) => Some(rx.recv().await),
                    None => std::future::pending().await,
                }
            } => {
                match ev {
                    Some(Ok(event)) => {
                        // Audit C-04: verify session token & channel read permission are still valid before forwarding!
                        let authorized = match (&authed_acct, &authed_token, &sub_target) {
                            (Some(acct), Some(tok), Some((sid, cid))) => {
                                if verify_active_session_token(&state, tok).await.is_none() {
                                    break;
                                }
                                let spaces = state.spaces.read().await;
                                spaces.get(sid).is_some_and(|rt| {
                                    rt.members.get(acct).is_some_and(|m| !m.banned)
                                        && rt.manifest.channels.iter()
                                            .find(|c| c.channel_id == *cid)
                                            .is_some_and(|c| (rt.effective_perms(acct) & c.min_read_perm) == c.min_read_perm)
                                })
                            }
                            _ => false,
                        };
                        if !authorized {
                            sub_rx = None;
                            sub_target = None;
                            continue;
                        }
                        if let Ok(json) = serde_json::to_string(&*event) {
                            if !ws_send_timed(&mut socket, json).await {
                                break;
                            }
                        }
                    }
                    Some(Err(broadcast::error::RecvError::Lagged(_))) => {
                        // Audit H10: notify client so it immediately runs a bounded REST catch-up!
                        if let Some((ref sid, ref cid)) = sub_target {
                            if let Ok(notice) = serde_json::to_string(&serde_json::json!({
                                "type": "resync_required",
                                "space_id": sid,
                                "channel_id": cid,
                            })) {
                                if !ws_send_timed(&mut socket, notice).await {
                                    break;
                                }
                            }
                        }
                    }
                    Some(Err(broadcast::error::RecvError::Closed)) => {
                        sub_rx = None;
                        sub_target = None;
                    }
                    None => {}
                }
            }
            vstate = async {
                match voice_rx.as_mut() {
                    Some(rx) => Some(rx.recv().await),
                    None => std::future::pending().await,
                }
            } => {
                match vstate {
                    Some(Ok(payload)) => {
                        let authorized = match (&authed_acct, &authed_token, &voice_space_id) {
                            (Some(acct), Some(tok), Some(sid)) => {
                                if verify_active_session_token(&state, tok).await.is_none() {
                                    break;
                                }
                                let spaces = state.spaces.read().await;
                                spaces.get(sid).is_some_and(|rt| {
                                    rt.members.get(acct).is_some_and(|m| !m.banned)
                                        && (rt.effective_perms(acct) & PERM_READ) != 0
                                })
                            }
                            _ => false,
                        };
                        if !authorized {
                            voice_rx = None;
                            voice_space_id = None;
                            continue;
                        }
                        if !ws_send_timed(&mut socket, (*payload).clone()).await {
                            break;
                        }
                    }
                    Some(Err(broadcast::error::RecvError::Lagged(_))) => {
                        if let (Some(ref acct), Some(ref sid)) = (&authed_acct, &voice_space_id) {
                            let vjson = {
                                let spaces = state.spaces.read().await;
                                spaces.get(sid).and_then(|rt| {
                                    let snap = rt.voice_snapshot_for(acct);
                                    serde_json::to_string(&serde_json::json!({
                                        "type": "voice_state",
                                        "space_id": snap.space_id,
                                        "channels": snap.channels,
                                    })).ok()
                                })
                            };
                            if let Some(msg) = vjson {
                                if !ws_send_timed(&mut socket, msg).await {
                                    break;
                                }
                            }
                        }
                    }
                    Some(Err(broadcast::error::RecvError::Closed)) => {
                        voice_rx = None;
                        voice_space_id = None;
                    }
                    None => {}
                }
            }
            sig = direct_rx.recv() => {
                if let Some(payload) = sig {
                    if !ws_send_timed(&mut socket, payload).await {
                        break;
                    }
                }
            }
        }
    }

    if let Some(ref acct) = authed_acct {
        remove_from_voice_room(&state, &mut active_voice, acct, conn_id).await;
    }
    state.active_ws.fetch_sub(1, Ordering::Relaxed);
}
