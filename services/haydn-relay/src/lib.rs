//! Haydn Beta Relay Service (`services/haydn-relay`)
//!
//! Zero-account, minimal-metadata operator relay providing:
//! 1. Credential-free Coppice Delivery RPC (`ReplicaServer<SqliteReplicaStore>`) + owner-bound group registration
//! 2. Signed `AccountStatement` registry (verifies Falcon root signature + consecutive revision chain)
//! 3. Single-use NTRU-sealed private invitations (`GET` never consumes, zero plaintext intros, authenticated decisions)
//! 4. Participant-ACLed enrollment mailboxes & bounded authenticated owner RPC bridge
//! 5. Content-free 7-day encrypted media blob storage (per-account + global quotas)
//! 6. Optional exact-match public handles (zero prefix search, zero block oracle)
//! 7. Ephemeral RFC 8489 / coturn TURN credentials (CSPRNG tags, operator-provisioned secret)
//!
//! Privacy rule: Never log request bodies, tokens, IP addresses, or account identifiers.

use axum::{
    body::{Body, Bytes},
    extract::{DefaultBodyLimit, Path, Query, Request, State},
    http::{header, HeaderMap, Method, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, post, put},
    Json, Router,
};
use coppice_client::identity::{
    AccountStatement, OwnerAnchorContext, OwnerDeviceBinding, RequestProof,
};
use coppice_client::{
    DeliveryConfig, Fetch, FetchKind, GroupDocument, QuotaAdmission, ReplicaLimits, ReplicaServer,
    ReplicaStore, SqliteReplicaStore, Transport,
};
use haydn_core::constants::{
    HAYDN_DEPLOYMENT_BETA_V1, HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE,
};
use hmac::{Hmac, Mac};
use rand_core::{OsRng, RngCore};
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::net::Ipv6Addr;
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::{oneshot, OwnedSemaphorePermit, Semaphore};

mod transfer;

mod accounts;
mod attestation;
mod backup;
mod blobs;
mod delivery;
mod gifs;
mod handles;
mod invites;
mod mailbox_owner;
mod ohttp;
mod pairing;
mod turn;

pub use attestation::AttestationDocument;
pub use handles::normalize_exact_handle;
use accounts::{latest_statement, list_statements, publish_statement};
use attestation::{compute_current_binary_sha256, get_attestation};
use ohttp::{forward_ohttp, get_ohttp_key, OhttpGatewayKeys};
use pairing::{
    get_pairing_reply, get_pairing_request, post_pairing_reply, post_pairing_request, PairingStore,
};
use backup::{
    delete_backup_chunk, delete_backup_slot, get_backup_chunk, get_backup_slot, put_backup_chunk,
    put_backup_slot, MAX_BACKUP_CHUNK_BYTES, MAX_BACKUP_SLOT_BYTES,
};
use blobs::{get_blob, put_blob};
pub use gifs::{GifSearchItem, GifSearchResponse};
use gifs::{get_local_gif, get_trending_gifs, proxy_gif_media, search_gifs};
use delivery::{
    delete_unfinalized_delivery_group, delivery_rpc, reclaim_unfinalized_group_if_unused,
    register_delivery_group,
};
use handles::{
    decide_handle_request, delete_handle, get_handle_decision, get_own_handle,
    list_handle_requests, lookup_handle_exact, register_handle, submit_handle_request,
};
use invites::{
    create_invite, decide_invite, get_invite_decision, list_invite_requests, preview_invite,
    reserve_invite, static_invite_landing_page,
};
use mailbox_owner::{
    create_owner_rpc_session, owner_rpc_forward, owner_rpc_pending, owner_rpc_reply,
    poll_mailbox, post_mailbox, register_mailbox_caps,
};
use turn::issue_turn_credentials;
pub use transfer::{StallGuardListener, TransferLimits, WriteStallGuard};
use transfer::{BodyReadError, PermitGuardedBody};

const MAX_RPC_BYTES: usize = 8 * 1024 * 1024;
/// Raw owner RPC frame cap (`<= 512 KiB`), guaranteeing base64 JSON item fits strictly within `768 KiB` (Audit R5-M06).
const MAX_OWNER_RPC_BYTES: usize = 512 * 1024;
const MAX_OWNER_BRIDGE_TOTAL_BYTES: usize = 16 * 1024 * 1024;
const MAX_OWNER_PENDING_PAGE_BYTES: usize = 768 * 1024;
const MAX_STATEMENT_PAGE_BYTES: usize = 768 * 1024;
const MAX_BLOB_BYTES: usize = 8 * 1024 * 1024;
const MAX_CONCURRENT_BLOB_READS: usize = 8;
const MAX_TOTAL_BLOB_BYTES: i64 = 512 * 1024 * 1024;
const MAX_BLOB_BYTES_PER_ACCOUNT: i64 = 64 * 1024 * 1024;
const MAX_TOTAL_BLOBS: i64 = 4096;
const MAX_BLOBS_PER_ACCOUNT: i64 = 64;
const MAX_REGISTERED_GROUPS: i64 = 1024;
const MAX_GROUPS_PER_ACCOUNT: i64 = 64;
const MAX_TOTAL_STATEMENTS: i64 = 16_384;
const MAX_STATEMENTS_PER_ACCOUNT: i64 = 256;
const REVOCATION_STATEMENT_RESERVE: i64 = 16;
const MAX_ACTIVE_INVITES: i64 = 4096;
const MAX_INVITES_PER_ACCOUNT: i64 = 32;
const MAX_DECISION_PAYLOAD_BYTES: usize = 32 * 1024;
const MAX_MAILBOX_ROWS: i64 = 8192;
const MAX_MAILBOX_ROWS_PER_CHANNEL: i64 = 64;
const MAX_MAILBOX_TOTAL_BYTES: i64 = 16 * 1024 * 1024;
const MAX_MAILBOX_PAGE_BYTES: usize = 768 * 1024;
const MAX_OWNER_BRIDGE_GROUPS: usize = 256;
const MAX_OWNER_BRIDGE_SESSIONS: usize = 512;
const MAX_OWNER_SESSIONS_PER_GROUP_ACCOUNT: usize = 2;
const MAX_OWNER_PENDING_PER_GROUP: usize = 16;
const MAX_OWNER_PENDING_PER_GROUP_ACCOUNT: usize = 8;
const MAX_OWNER_SESSIONS_PER_ACCOUNT: usize = 8;
const OWNER_SESSION_TTL_MS: u64 = 90_000;
const MAX_TOTAL_HANDLES: i64 = 16_384;
const MAX_TOTAL_HANDLE_REQUESTS: i64 = 8192;
const MAX_PROOF_HEADER_BYTES: usize = 8192;
const MAX_CONCURRENT_AUTH_OPS: usize = 32;
const MAX_CONCURRENT_DELIVERY_OPS: usize = 12;
/// Aggregate in-flight memory admission budget in MiB (Audit R4-H14: stays well below 512 MiB container cap).
const MEMORY_BUDGET_MIB: usize = 96;
const MAX_JSON_RESPONSE_PAGE_BYTES: usize = 768 * 1024;
const MAX_MAILBOX_DECODED_BYTES: usize = 384 * 1024;
const MAX_TURN_ISSUANCES_PER_WINDOW: usize = 6;
const BLOB_TTL_MS: u64 = 7 * 24 * 60 * 60 * 1_000;
const MAILBOX_TTL_MS: u64 = 7 * 24 * 60 * 60 * 1_000;
/// Audit Codex R12-H03: retain accepted decisions for 30 days (and allow owner anchor refresh)
/// so a joiner offline > 7 days immediately after acceptance still converges cleanly!
const DECISION_TTL_MS: u64 = 30 * 24 * 60 * 60 * 1_000;
const DECLINED_DECISION_TTL_MS: u64 = 24 * 60 * 60 * 1_000;
const HANDLE_REQ_TTL_MS: u64 = 30 * 24 * 60 * 60 * 1_000;
/// Audit Codex R11-M03 / R12-H03: unfinalized never-activated delivery groups (zero published head, zero active
/// enrollment mailboxes, zero unexpired invite/handle decisions) are safely reclaimed after 61 days
/// (strictly beyond the 30d handle-request + 30d accepted-decision retention window).
const UNFINALIZED_GROUP_TTL_MS: u64 = 61 * 24 * 60 * 60 * 1_000;
/// Audit Codex R13-H05: preserve live Coppice delivery objects for >= 14 days (strictly exceeding
/// the P0.3 8-day offline-member return requirement by 6 full days while bounded by per-group quotas!).
pub const RELAY_OBJECT_MIN_AGE_SECS: u64 = 14 * 24 * 3600;
const OWNER_RPC_TIMEOUT: Duration = Duration::from_secs(20);
const MAX_HANDLE_PENDING_REQUESTS: i64 = 16;
const TURN_CREDENTIAL_TTL_SECS: u64 = 600;

type HmacSha1 = Hmac<Sha1>;

/// Strictly validate and canonicalize a public origin authority (`host` or `host:port`, Audit R4-M04 / R5-M03).
/// Rejects schemes, paths, userinfo, whitespace, or control chars, and strips default `:443` / `:80`
/// (preserving IPv6 brackets `[::1]:8787` consistently across signing, registration, and verification).
pub fn canonicalize_origin_authority(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim().to_ascii_lowercase();
    let (scheme_opt, authority) = if let Some(rest) = trimmed.strip_prefix("https://") {
        (Some("https"), rest.trim_end_matches('/'))
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
        (Some("http"), rest.trim_end_matches('/'))
    } else {
        (None, trimmed.as_str())
    };
    if authority.is_empty()
        || authority.contains("://")
        || authority.contains('/')
        || authority.contains('?')
        || authority.contains('#')
        || authority.contains('@')
        || authority.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return Err(format!("invalid public origin authority: {raw:?}"));
    }
    if !authority
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b':' | b'[' | b']'))
    {
        return Err(format!("unsupported characters in public origin authority: {raw:?}"));
    }
    // Audit R7-M15 / R8-M13: parse bracketed IPv6 `[addr]` / `[addr]:port` vs hostname/IPv4 `host[:port]` cleanly!
    let (host, port): (&str, Option<u16>) = if let Some(after_open) = authority.strip_prefix('[') {
        let Some((addr_str, rest)) = after_open.split_once(']') else {
            return Err(format!("malformed bracketed IPv6 authority: {raw:?}"));
        };
        if Ipv6Addr::from_str(addr_str).is_err() {
            return Err(format!("invalid IPv6 address in authority: {raw:?}"));
        }
        let port = if rest.is_empty() {
            None
        } else if let Some(p_str) = rest.strip_prefix(':') {
            let p = p_str
                .parse::<u16>()
                .map_err(|_| format!("invalid port in authority: {raw:?}"))?;
            if p == 0 {
                return Err(format!("port 0 invalid in authority: {raw:?}"));
            }
            Some(p)
        } else {
            return Err(format!("malformed bracketed IPv6 authority suffix: {raw:?}"));
        };
        (&authority[..=addr_str.len() + 1], port)
    } else {
        if authority.contains('[') || authority.contains(']') {
            return Err(format!("malformed brackets in authority: {raw:?}"));
        }
        if let Some((h, p_str)) = authority.rsplit_once(':') {
            if h.contains(':') {
                return Err(format!("unbracketed IPv6 authority must use brackets: {raw:?}"));
            }
            let p = p_str
                .parse::<u16>()
                .map_err(|_| format!("invalid port in authority: {raw:?}"))?;
            if p == 0 {
                return Err(format!("port 0 invalid in authority: {raw:?}"));
            }
            (h, Some(p))
        } else {
            (authority, None)
        }
    };
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') || host.contains("..") {
        return Err(format!("empty or malformed host in public origin authority: {raw:?}"));
    }
    // Audit R8-M13: strip ONLY the scheme-appropriate default port (`:443` for https, `:80` for http/loopback)!
    let is_loopback_host = host == "127.0.0.1" || host == "10.0.2.2" || host == "[::1]";
    let default_port = match scheme_opt {
        Some("https") => Some(443),
        Some("http") => Some(80),
        _ => {
            if is_loopback_host {
                Some(80)
            } else {
                Some(443)
            }
        }
    };
    let canonical = match port {
        None => host.to_string(),
        Some(p) if Some(p) == default_port => host.to_string(),
        Some(p) => format!("{host}:{p}"),
    };
    Ok(canonical)
}

/// Build the canonical origin-bound `RequestProof.target` string (Audit R3-H01 / H-05 / R4-M04 / R5-M03):
/// binds every Falcon proof to the client-known, TLS-authenticated operator origin authority
/// (`host[:port]` lowercased, default `:443`/`:80` stripped) instead of any server-reported `/v1/health` label!
/// Satisfies Coppice's `target.starts_with('/') && !target.starts_with("//")` rule.
pub fn origin_scoped_target(origin_authority: &str, route_target: &str) -> String {
    let clean = canonicalize_origin_authority(origin_authority).unwrap_or_else(|_| {
        origin_authority
            .trim()
            .to_ascii_lowercase()
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | ':' | '[' | ']'))
            .collect()
    });
    format!("/origin/{clean}{route_target}")
}

/// Compatibility alias — always delegates to [`origin_scoped_target`].
pub fn operator_scoped_target(origin_authority: &str, route_target: &str) -> String {
    origin_scoped_target(origin_authority, route_target)
}

/// Per-component readiness advertised by `GET /v1/health` (`docs/QUILIBRIUM-BETA-INFRA.md`).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SubsystemHealth {
    pub edge: bool,
    pub quil_anchor: bool,
    pub sia: bool,
    pub turn: bool,
    pub wake: bool,
}

impl Default for SubsystemHealth {
    fn default() -> Self {
        Self {
            edge: true,
            quil_anchor: true,
            sia: true,
            turn: false,
            wake: true,
        }
    }
}

/// Relay configuration (zero-wallet public edge boundary).
#[derive(Debug, Clone)]
pub struct RelayConfig {
    pub data_dir: PathBuf,
    pub operator_name: String,
    /// Client-known canonical public origin authority (`host[:port]`) for Falcon proof domain separation (Audit R3-H01 / H-05).
    pub public_origin: String,
    pub deployment_id: [u8; 32],
    pub allow_test_deployment: bool,
    pub turn_secret: String,
    pub turn_urls: Vec<String>,
    /// Optional TCP `host:port` probe target (e.g. `coturn:3478`) to verify live coturn reachability (Audit R7-M25).
    pub turn_health_addr: Option<String>,
    pub initial_services: SubsystemHealth,
    /// How long one HTTP transfer may hold relay memory before it is cut off.
    pub transfer_limits: TransferLimits,
    /// Optional path to a real hardware TEE attestation quote JSON (AWS Nitro / AMD SEV-SNP / Intel TDX).
    pub attestation_quote_path: Option<PathBuf>,
    /// Explicit allowlist of canonical target origins for 2-hop OHTTP forwarding (empty = OHTTP gateway disabled).
    pub ohttp_allowed_targets: Vec<String>,
    /// Upstream GIF search provider (`"gifcities"`, `"local"`, `"klipy"`, `"tenor"`, or `"giphy"`).
    pub gif_provider: String,
    /// Optional API key for relay-proxied GIF search. When unset, serves built-in local animated GIFs (zero public traffic).
    pub gif_api_key: Option<String>,
}

impl RelayConfig {
    pub fn beta(data_dir: PathBuf, operator_name: impl Into<String>) -> Self {
        let op = operator_name.into();
        Self {
            data_dir,
            public_origin: op.clone(),
            operator_name: op,
            deployment_id: HAYDN_DEPLOYMENT_BETA_V1,
            allow_test_deployment: false,
            turn_secret: String::new(),
            turn_urls: Vec::new(),
            turn_health_addr: None,
            initial_services: SubsystemHealth::default(),
            transfer_limits: TransferLimits::default(),
            attestation_quote_path: None,
            ohttp_allowed_targets: Vec::new(),
            gif_provider: "gifcities".to_string(),
            gif_api_key: None,
        }
    }

    pub fn local_test(data_dir: PathBuf, operator_name: impl Into<String>) -> Self {
        let op = operator_name.into();
        Self {
            data_dir,
            public_origin: op.clone(),
            operator_name: op,
            deployment_id: HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
            allow_test_deployment: true,
            turn_secret: "haydn-local-test-turn-secret-only".into(),
            turn_urls: vec!["turn:127.0.0.1:3478?transport=udp".into()],
            turn_health_addr: None,
            initial_services: SubsystemHealth {
                edge: true,
                quil_anchor: true,
                sia: true,
                turn: true,
                wake: true,
            },
            transfer_limits: TransferLimits::default(),
            attestation_quote_path: None,
            ohttp_allowed_targets: Vec::new(),
            gif_provider: "local".to_string(),
            gif_api_key: None,
        }
    }

    pub fn with_gif_provider(mut self, provider: impl Into<String>) -> Self {
        let cleaned = provider.into().trim().to_ascii_lowercase();
        if !cleaned.is_empty() {
            self.gif_provider = cleaned;
        }
        self
    }

    pub fn with_gif_api_key(mut self, key: Option<String>) -> Self {
        self.gif_api_key = key.map(|k| k.trim().to_string()).filter(|k| !k.is_empty());
        self
    }

    pub fn with_attestation_quote_path(mut self, path: Option<PathBuf>) -> Self {
        self.attestation_quote_path = path;
        self
    }

    pub fn with_ohttp_allowed_targets(mut self, targets: Vec<String>) -> Self {
        self.ohttp_allowed_targets = targets;
        self
    }

    pub fn with_transfer_limits(mut self, limits: TransferLimits) -> Self {
        self.transfer_limits = limits;
        self
    }

    pub fn with_public_origin(mut self, origin_authority: impl Into<String>) -> Self {
        self.public_origin = origin_authority.into();
        self
    }

    pub fn with_turn(mut self, secret: impl Into<String>, urls: Vec<String>) -> Self {
        self.turn_secret = secret.into();
        self.turn_urls = urls;
        self.initial_services.turn = !self.turn_secret.is_empty() && !self.turn_urls.is_empty();
        self
    }

    pub fn with_turn_health_addr(mut self, addr: impl Into<String>) -> Self {
        let trimmed = addr.into().trim().to_string();
        self.turn_health_addr = if trimmed.is_empty() { None } else { Some(trimmed) };
        self
    }

    pub fn with_services(mut self, services: SubsystemHealth) -> Self {
        self.initial_services = services;
        self
    }
}

struct PendingOwnerRpc {
    id: u64,
    account_id: String,
    request_b64: String,
    byte_weight: usize,
    responder: Option<oneshot::Sender<Vec<u8>>>,
}

struct OwnerBridgeSession {
    group_id: String,
    account_id: String,
    stmt_rev: u64,
    stmt_digest: String,
    created_at_ms: u64,
    expires_at_ms: u64,
}

#[derive(Default)]
struct OwnerBridge {
    next_id: u64,
    total_bytes: usize,
    pending: HashMap<String, Vec<PendingOwnerRpc>>,
    sessions: HashMap<String, OwnerBridgeSession>,
}

impl OwnerBridge {
    /// Whether `account_id` may queue one more sealed RPC of `weight` bytes for `group_id`.
    /// One participant may hold at most half of a group's queue, so it cannot lock the other
    /// participants out of reaching the owner.
    fn can_enqueue(&self, group_id: &str, account_id: &str, weight: usize) -> bool {
        if self.total_bytes.saturating_add(weight) > MAX_OWNER_BRIDGE_TOTAL_BYTES {
            return false;
        }
        let Some(queue) = self.pending.get(group_id) else {
            return self.pending.len() < MAX_OWNER_BRIDGE_GROUPS;
        };
        queue.len() < MAX_OWNER_PENDING_PER_GROUP
            && queue.iter().filter(|item| item.account_id == account_id).count()
                < MAX_OWNER_PENDING_PER_GROUP_ACCOUNT
    }

    fn remove_entry(&mut self, group_id: &str, req_id: u64) -> Option<PendingOwnerRpc> {
        let mut removed = None;
        let mut empty_group = false;
        if let Some(list) = self.pending.get_mut(group_id) {
            if let Some(pos) = list.iter().position(|item| item.id == req_id) {
                let item = list.remove(pos);
                self.total_bytes = self.total_bytes.saturating_sub(item.byte_weight);
                removed = Some(item);
            }
            empty_group = list.is_empty();
        }
        if empty_group {
            self.pending.remove(group_id);
        }
        removed
    }

    fn prune_sessions(&mut self, now: u64) {
        self.sessions.retain(|_, s| s.expires_at_ms > now);
        // Audit R5-M05: independently prune any pending responders whose caller dropped/closed and reconcile total_bytes!
        let mut recalc_bytes = 0usize;
        self.pending.retain(|_, list| {
            list.retain(|item| {
                item.responder
                    .as_ref()
                    .map(|tx| !tx.is_closed())
                    .unwrap_or(false)
            });
            for item in list.iter() {
                recalc_bytes = recalc_bytes.saturating_add(item.byte_weight);
            }
            !list.is_empty()
        });
        self.total_bytes = recalc_bytes;
    }
}

struct PendingOwnerGuard {
    state: Arc<RelayState>,
    group_id: String,
    req_id: u64,
    active: bool,
}

impl Drop for PendingOwnerGuard {
    fn drop(&mut self) {
        if self.active {
            if let Ok(mut bridge) = self.state.owner_bridge.lock() {
                let _ = bridge.remove_entry(&self.group_id, self.req_id);
            }
        }
    }
}

/// Shared relay state across HTTP handlers.
pub struct RelayState {
    config: RelayConfig,
    services: RwLock<SubsystemHealth>,
    replica: Mutex<ReplicaServer<SqliteReplicaStore, QuotaAdmission>>,
    db: Mutex<Connection>,
    owner_bridge: Mutex<OwnerBridge>,
    turn_rate: Mutex<HashMap<String, Vec<u64>>>,
    auth_semaphore: Arc<Semaphore>,
    delivery_semaphore: Arc<Semaphore>,
    blob_read_semaphore: Arc<Semaphore>,
    memory_budget_mib: Arc<Semaphore>,
    maintenance_healthy: AtomicBool,
    maintenance_failures: AtomicU64,
    last_maintenance_ok_ms: AtomicU64,
    turn_reachable: AtomicBool,
    binary_sha256: String,
    ohttp_keys: OhttpGatewayKeys,
    ohttp_http: reqwest::Client,
    pairing_store: Mutex<PairingStore>,
}

impl RelayState {
    pub fn open(mut config: RelayConfig) -> Result<Arc<Self>, Box<dyn std::error::Error>> {
        config.public_origin = canonicalize_origin_authority(&config.public_origin)?;
        std::fs::create_dir_all(&config.data_dir)?;
        let replica_path = config.data_dir.join("coppice_replica.sqlite");
        let meta_path = config.data_dir.join("haydn_relay_meta.sqlite");

        let replica_store = SqliteReplicaStore::open(&replica_path)
            .map_err(|e| format!("open coppice replica store: {e:?}"))?;
        // Audit H-07: conservative per-group replica limits so one group cannot exhaust replica capacity!
        let conservative_limits = ReplicaLimits {
            objects: 100_000,
            bytes: 512 * 1024 * 1024,
            objects_per_group: 4_096,
            bytes_per_group: 16 * 1024 * 1024,
            variants_per_ciphertext: 4,
        };
        let mut replica =
            ReplicaServer::new(replica_store, QuotaAdmission, conservative_limits);
        let now_secs = now_ms() / 1000;
        // Audit R4-M08: propagate replica clock rewind / persistence errors instead of ignoring!
        replica
            .tick(now_secs)
            .map_err(|e| format!("replica retention clock error: {e:?}"))?;

        let mut db = Connection::open(&meta_path)?;
        db.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA synchronous=FULL;
             CREATE TABLE IF NOT EXISTS account_statements (
                 account_id TEXT NOT NULL,
                 revision INTEGER NOT NULL,
                 digest TEXT NOT NULL,
                 statement_json TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL,
                 PRIMARY KEY (account_id, revision)
             );
             CREATE TABLE IF NOT EXISTS invites (
                 token TEXT PRIMARY KEY,
                 creator_account TEXT NOT NULL,
                 creator_display_name TEXT NOT NULL,
                 creator_offer_json TEXT NOT NULL,
                 expires_at_ms INTEGER NOT NULL,
                 decision_expires_at_ms INTEGER,
                 status TEXT NOT NULL,
                 joiner_account TEXT,
                 joiner_display_name TEXT,
                 sealed_intro_json TEXT,
                 decision_payload TEXT,
                 updated_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_invites_exp ON invites(expires_at_ms);
             CREATE INDEX IF NOT EXISTS idx_invites_creator ON invites(creator_account, status);
             CREATE TABLE IF NOT EXISTS group_owners (
                 group_id TEXT PRIMARY KEY,
                 owner_account TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_group_owners_acct ON group_owners(owner_account);
             CREATE TABLE IF NOT EXISTS group_participants (
                 group_id TEXT NOT NULL,
                 account_id TEXT NOT NULL,
                 role TEXT NOT NULL DEFAULT 'joiner',
                 PRIMARY KEY (group_id, account_id)
             );
             CREATE TABLE IF NOT EXISTS mailboxes (
                 seq INTEGER PRIMARY KEY AUTOINCREMENT,
                 channel_id TEXT NOT NULL,
                 payload_b64 TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL,
                 sender_account TEXT NOT NULL DEFAULT '',
                 replace_key TEXT
             );
             CREATE INDEX IF NOT EXISTS idx_mailboxes_channel ON mailboxes(channel_id, seq);
             CREATE INDEX IF NOT EXISTS idx_mailboxes_created ON mailboxes(created_at_ms);
             CREATE TABLE IF NOT EXISTS blobs (
                 object_id TEXT PRIMARY KEY,
                 owner_account TEXT NOT NULL,
                 data BLOB NOT NULL,
                 expires_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_blobs_exp ON blobs(expires_at_ms);
             CREATE INDEX IF NOT EXISTS idx_blobs_owner ON blobs(owner_account);
             CREATE TABLE IF NOT EXISTS consumed_nonces (
                 nonce_hex TEXT PRIMARY KEY,
                 expires_at_secs INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_consumed_nonces_exp ON consumed_nonces(expires_at_secs);
             CREATE TABLE IF NOT EXISTS handles (
                 handle TEXT PRIMARY KEY,
                 account_id TEXT NOT NULL,
                 display_name TEXT NOT NULL,
                 updated_at_ms INTEGER NOT NULL
             );
             CREATE UNIQUE INDEX IF NOT EXISTS idx_handles_account ON handles(account_id);
             CREATE TABLE IF NOT EXISTS handle_requests (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 target_account TEXT NOT NULL,
                 handle TEXT NOT NULL,
                 sender_account TEXT NOT NULL,
                 sender_display_name TEXT NOT NULL,
                 intro_text TEXT NOT NULL,
                 intro_proof_json TEXT NOT NULL DEFAULT '',
                 status TEXT NOT NULL,
                 decision_payload TEXT,
                 decision_expires_at_ms INTEGER,
                 client_request_id TEXT NOT NULL DEFAULT '',
                 created_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_handle_reqs_target ON handle_requests(target_account, status);
             CREATE INDEX IF NOT EXISTS idx_handle_reqs_sender ON handle_requests(sender_account, handle, status);
             CREATE INDEX IF NOT EXISTS idx_handle_reqs_created ON handle_requests(created_at_ms);
             CREATE TABLE IF NOT EXISTS blocked_senders (
                 target_account TEXT NOT NULL,
                 sender_account TEXT NOT NULL,
                 PRIMARY KEY (target_account, sender_account)
             );
             CREATE TABLE IF NOT EXISTS backup_slots (
                 slot_id TEXT PRIMARY KEY,
                 owner_account TEXT NOT NULL,
                 revision INTEGER NOT NULL,
                 payload BLOB NOT NULL,
                 updated_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_backup_slots_owner ON backup_slots(owner_account);
             CREATE TABLE IF NOT EXISTS backup_chunks (
                 object_id TEXT PRIMARY KEY,
                 owner_account TEXT NOT NULL,
                 data BLOB NOT NULL,
                 expires_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_backup_chunks_owner ON backup_chunks(owner_account);
             CREATE INDEX IF NOT EXISTS idx_backup_chunks_exp ON backup_chunks(expires_at_ms);
             CREATE TABLE IF NOT EXISTS mailbox_caps (
                 channel_id TEXT PRIMARY KEY,
                 post_cap_sha256 TEXT NOT NULL,
                 get_cap_sha256 TEXT NOT NULL,
                 created_at_ms INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_mailbox_caps_ts ON mailbox_caps(created_at_ms);",
        )?;
        // Safe idempotent schema migrations + transactional owner-role backfill (Audit R4-M06 / R5-M08)
        for stmt in [
            "ALTER TABLE group_participants ADD COLUMN role TEXT NOT NULL DEFAULT 'joiner'",
            "ALTER TABLE handle_requests ADD COLUMN intro_proof_json TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE invites ADD COLUMN decision_expires_at_ms INTEGER",
            "ALTER TABLE handle_requests ADD COLUMN decision_expires_at_ms INTEGER",
            "ALTER TABLE handle_requests ADD COLUMN client_request_id TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE mailboxes ADD COLUMN sender_account TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE mailboxes ADD COLUMN replace_key TEXT",
            "ALTER TABLE handles ADD COLUMN sealed_intro_pubkey_hex TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE handles ADD COLUMN sealed_intro_proof_json TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE handle_requests ADD COLUMN sealed_request_json TEXT NOT NULL DEFAULT ''",
        ] {
            if let Err(e) = db.execute(stmt, []) {
                let msg = e.to_string();
                if !msg.contains("duplicate column name") {
                    return Err(Box::new(e));
                }
            }
        }
        {
            let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
            tx.execute(
                "UPDATE group_participants SET role = 'owner' WHERE EXISTS (SELECT 1 FROM group_owners go WHERE go.group_id = group_participants.group_id AND go.owner_account = group_participants.account_id)",
                [],
            )?;
            tx.execute(
                "INSERT OR IGNORE INTO group_participants(group_id, account_id, role) SELECT group_id, owner_account, 'owner' FROM group_owners",
                [],
            )?;
            // Audit Codex R9-M04 / Neon R9-L03: deduplicate any legacy duplicate handle requests sharing a non-empty
            // client_request_id (preferring terminal rows, then earliest row id) and enforce DB-level uniqueness!
            tx.execute(
                "DELETE FROM handle_requests
                 WHERE client_request_id != ''
                   AND id NOT IN (
                       SELECT id FROM (
                           SELECT id,
                                  ROW_NUMBER() OVER (
                                      PARTITION BY target_account, sender_account, client_request_id
                                      ORDER BY CASE status WHEN 'pending' THEN 1 ELSE 0 END ASC, id ASC
                                  ) AS rn
                           FROM handle_requests
                           WHERE client_request_id != ''
                       ) WHERE rn = 1
                   )",
                [],
            )?;
            tx.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_handle_reqs_client_req_unique
                 ON handle_requests(target_account, sender_account, client_request_id)
                 WHERE client_request_id != ''",
                [],
            )?;
            tx.execute(
                "CREATE INDEX IF NOT EXISTS idx_mailboxes_replace
                 ON mailboxes(channel_id, sender_account, replace_key)
                 WHERE replace_key IS NOT NULL",
                [],
            )?;
            tx.commit()?;
        }

        let mut initial_services = config.initial_services.clone();
        if config.turn_secret.is_empty() || config.turn_urls.is_empty() {
            initial_services.turn = false;
        }
        let initial_turn_reachable = config.turn_health_addr.is_none();
        let ohttp_http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(15))
            .build()?;
        let state = Arc::new(Self {
            config,
            services: RwLock::new(initial_services),
            replica: Mutex::new(replica),
            db: Mutex::new(db),
            owner_bridge: Mutex::new(OwnerBridge::default()),
            turn_rate: Mutex::new(HashMap::new()),
            auth_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_AUTH_OPS)),
            delivery_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_DELIVERY_OPS)),
            blob_read_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_BLOB_READS)),
            memory_budget_mib: Arc::new(Semaphore::new(MEMORY_BUDGET_MIB)),
            maintenance_healthy: AtomicBool::new(true),
            maintenance_failures: AtomicU64::new(0),
            last_maintenance_ok_ms: AtomicU64::new(0),
            turn_reachable: AtomicBool::new(initial_turn_reachable),
            binary_sha256: compute_current_binary_sha256(),
            ohttp_keys: OhttpGatewayKeys::generate(),
            ohttp_http,
            pairing_store: Mutex::new(PairingStore::default()),
        });
        state.run_maintenance();
        Ok(state)
    }

    /// Audit R7-M13: record a background maintenance JoinError/panic so `/v1/health` surfaces it immediately.
    pub fn mark_maintenance_task_failed(&self) {
        self.maintenance_healthy.store(false, Ordering::SeqCst);
        self.maintenance_failures.fetch_add(1, Ordering::SeqCst);
    }

    /// Periodic retention pruning + dependency-preserving Coppice replica collection (Audit R4-M08, R5-H03 / Neon H-04).
    pub fn run_maintenance(&self) {
        let now = now_ms();
        let now_i64 = now as i64;
        let now_secs = now / 1000;
        let mut all_ok = true;
        let group_ids: Vec<([u8; 32], String, u64)> = if let Ok(db) = self.db.lock() {
            if db
                .execute(
                    "DELETE FROM consumed_nonces WHERE expires_at_secs < ?1",
                    params![now_secs as i64],
                )
                .is_err()
            {
                all_ok = false;
            }
            if db
                .execute("DELETE FROM blobs WHERE expires_at_ms < ?1", params![now_i64])
                .is_err()
            {
                all_ok = false;
            }
            if db
                .execute("DELETE FROM backup_chunks WHERE expires_at_ms < ?1", params![now_i64])
                .is_err()
            {
                all_ok = false;
            }
            if db
                .execute(
                    "DELETE FROM mailboxes WHERE created_at_ms < ?1",
                    params![now.saturating_sub(MAILBOX_TTL_MS) as i64],
                )
                .is_err()
            {
                all_ok = false;
            }
            if db
                .execute(
                    "DELETE FROM mailbox_caps WHERE created_at_ms < ?1",
                    params![now.saturating_sub(DECISION_TTL_MS) as i64],
                )
                .is_err()
            {
                all_ok = false;
            }
            if db
                .execute(
                    "DELETE FROM invites WHERE COALESCE(decision_expires_at_ms, expires_at_ms) < ?1",
                    params![now_i64],
                )
                .is_err()
            {
                all_ok = false;
            }
            if prune_expired_handle_requests(&db, now).is_err() {
                all_ok = false;
            }
            // Audit R7-M13 / Codex R11-M03: propagate EVERY SQLite row/decoding error and track created_at_ms
            // for safe abandoned unfinalized group reclamation!
            let mut decoded_groups: Vec<([u8; 32], String, u64)> = Vec::new();
            match db.prepare("SELECT group_id, created_at_ms FROM group_owners") {
                Ok(mut st) => match st.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))) {
                    Ok(rows) => {
                        for row_res in rows {
                            match row_res {
                                Ok((h, created_ms)) => match hex::decode(&h).ok().and_then(|b| <[u8; 32]>::try_from(b).ok()) {
                                    Some(gid) => decoded_groups.push((gid, h, created_ms.max(0) as u64)),
                                    None => all_ok = false,
                                },
                                Err(_) => all_ok = false,
                            }
                        }
                    }
                    Err(_) => all_ok = false,
                },
                Err(_) => all_ok = false,
            }
            decoded_groups
        } else {
            all_ok = false;
            Vec::new()
        };
        if let Ok(mut bridge) = self.owner_bridge.lock() {
            bridge.prune_sessions(now);
        } else {
            all_ok = false;
        }
        if let Ok(mut ps) = self.pairing_store.lock() {
            ps.prune(now);
        }
        let mut stale_unfinalized_groups: Vec<String> = Vec::new();
        if let Ok(mut replica) = self.replica.lock() {
            if replica.tick(now_secs).is_ok() {
                let min_age_secs = RELAY_OBJECT_MIN_AGE_SECS;
                for (gid, gid_hex, created_ms) in group_ids {
                    let cfg = match replica.storage().group(gid) {
                        Ok(Some(c)) => c,
                        // Audit R7-M13: missing delivery group for registered group_owner is an inconsistency!
                        Ok(None) => {
                            all_ok = false;
                            continue;
                        }
                        Err(_) => {
                            all_ok = false;
                            continue;
                        }
                    };
                    // Audit R5-H03 / Neon H-04: MUST use FetchKind::Object (NOT FetchKind::Discovery!)
                    // and NEVER call `collect(gid, &[], ...)` when head is absent or lookup fails!
                    let cert = match replica.published_head(&Fetch {
                        kind: FetchKind::Object,
                        selector: gid,
                        authorization: cfg.control_capability,
                    }) {
                        Ok(Some(c)) => c,
                        Ok(None) => {
                            // Audit Codex R11-M03 / R13-L04: candidate for abandoned unfinalized reclamation once past 61d TTL!
                            if now.saturating_sub(created_ms) > UNFINALIZED_GROUP_TTL_MS {
                                stale_unfinalized_groups.push(gid_hex);
                            }
                            continue;
                        }
                        Err(_) => {
                            all_ok = false;
                            continue;
                        }
                    };
                    let mut roots: Vec<[u8; 32]> = Vec::new();
                    if let Ok(val) = serde_json::to_value(&cert) {
                        if let Some(cp) = val
                            .get("checkpoint")
                            .and_then(|v| serde_json::from_value::<[u8; 32]>(v.clone()).ok())
                        {
                            if cp != [0u8; 32] {
                                roots.push(cp);
                            }
                        }
                        if let Some(dc) = val
                            .get("delivery_commit")
                            .and_then(|v| serde_json::from_value::<[u8; 32]>(v.clone()).ok())
                        {
                            if dc != [0u8; 32] && !roots.contains(&dc) {
                                roots.push(dc);
                            }
                        }
                    }
                    if roots.is_empty() {
                        all_ok = false;
                        continue;
                    }
                    if replica.collect(gid, &roots, min_age_secs).is_err() {
                        all_ok = false;
                    }
                }
            } else {
                all_ok = false;
            }
        } else {
            all_ok = false;
        }
        if !stale_unfinalized_groups.is_empty() {
            // Audit Codex R11-M03: reclaim abandoned never-finalized groups ONLY when zero mailboxes,
            // zero unexpired invites, and zero unexpired handle decisions reference them (lock order: db -> replica).
            if let Ok(mut db) = self.db.lock() {
                for gid_hex in stale_unfinalized_groups {
                    if reclaim_unfinalized_group_if_unused(&mut db, &self.replica, &gid_hex, now).is_err() {
                        all_ok = false;
                    }
                }
            } else {
                all_ok = false;
            }
        }
        self.maintenance_healthy.store(all_ok, Ordering::SeqCst);
        if all_ok {
            self.last_maintenance_ok_ms.store(now, Ordering::SeqCst);
        } else {
            self.maintenance_failures.fetch_add(1, Ordering::SeqCst);
        }
    }

    /// Audit R7-M25 / R8-M21 / R8-M22 / Neon R8-L03: async bounded TURN reachability probe isolated
    /// from DB maintenance — bounds DNS resolution + tries ALL resolved addresses (dual-stack safe)!
    pub async fn probe_turn_health(&self) {
        let Some(ref addr) = self.config.turn_health_addr else {
            return;
        };
        let resolved = tokio::time::timeout(
            Duration::from_secs(3),
            tokio::net::lookup_host(addr.as_str()),
        )
        .await;
        let mut reachable = false;
        if let Ok(Ok(addrs)) = resolved {
            for sock in addrs.take(8) {
                if let Ok(Ok(_)) = tokio::time::timeout(
                    Duration::from_secs(2),
                    tokio::net::TcpStream::connect(sock),
                )
                .await
                {
                    reachable = true;
                    break;
                }
            }
        }
        self.turn_reachable.store(reachable, Ordering::SeqCst);
    }

    pub fn subsystem_health(&self) -> SubsystemHealth {
        const MAINTENANCE_MAX_AGE_MS: u64 = 10 * 60 * 1000; // 2x 5-minute maintenance cadence (Audit R8-M21)
        let mut h = self
            .services
            .read()
            .map(|g| g.clone())
            .unwrap_or(SubsystemHealth {
                edge: false,
                quil_anchor: false,
                sia: false,
                turn: false,
                wake: false,
            });
        // Audit R5-H03 / R5-M16 / R7-M13 / R8-M21: degrade edge health on maintenance failure OR stalled maintenance deadline!
        let last_ok = self.last_maintenance_ok_ms.load(Ordering::SeqCst);
        let maint_stale = last_ok == 0 || now_ms().saturating_sub(last_ok) > MAINTENANCE_MAX_AGE_MS;
        if !self.maintenance_healthy.load(Ordering::SeqCst) || maint_stale {
            h.edge = false;
        }
        if self.config.turn_secret.is_empty()
            || self.config.turn_urls.is_empty()
            || (self.config.turn_health_addr.is_some()
                && !self.turn_reachable.load(Ordering::SeqCst))
        {
            h.turn = false;
        }
        h
    }

    pub fn set_subsystem_health(&self, next: SubsystemHealth) {
        if let Ok(mut guard) = self.services.write() {
            *guard = next;
        }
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
}

/// Shared status-aware handle-request expiration routine (Audit R5-M07):
/// preserves accepted decisions until their actual `decision_expires_at_ms`!
fn prune_expired_handle_requests(db: &Connection, now: u64) -> rusqlite::Result<usize> {
    db.execute(
        "DELETE FROM handle_requests WHERE (status = 'pending' AND created_at_ms < ?1) OR (status != 'pending' AND COALESCE(decision_expires_at_ms, created_at_ms + ?2) < ?3)",
        params![
            now.saturating_sub(HANDLE_REQ_TTL_MS) as i64,
            DECISION_TTL_MS as i64,
            now as i64
        ],
    )
}

/// Memory charged for a buffered request body: twice its length (the buffer plus one working
/// copy), at least 1 MiB and at most 16 MiB.
fn request_body_mib(len: usize) -> u32 {
    (((len.saturating_mul(2)) + (1024 * 1024 - 1)) / (1024 * 1024)).clamp(1, 16) as u32
}

/// Grow `held` to `want_mib` permits without waiting. False when the budget is exhausted.
fn reserve_up_to(
    budget: &Arc<Semaphore>,
    held: &mut Option<OwnedSemaphorePermit>,
    want_mib: u32,
) -> bool {
    let have = held.as_ref().map_or(0, |p| p.num_permits() as u32);
    if want_mib <= have {
        return true;
    }
    match budget.clone().try_acquire_many_owned(want_mib - have) {
        Ok(more) => {
            match held {
                Some(permit) => permit.merge(more),
                None => *held = Some(more),
            }
            true
        }
        Err(_) => false,
    }
}

/// Aggregate memory admission middleware (Audit R4-H14 / Neon R5-H03 / Codex R5-M04 / R7-M12).
///
/// Charges conservative `request_mib + response_mib` simultaneous resident buffers against one
/// budget while the handler runs, then only the actual response size until it is written. Two
/// properties the budget depends on:
/// - The request share is reserved as body bytes ARRIVE, never from the announced
///   `Content-Length`, and a body must keep arriving (`TransferLimits`). A connection that
///   announces a large body and then idles reserves nothing and is answered `408`.
/// - The whole reservation follows the response bytes until they are written or dropped
///   (`PermitGuardedBody`), so bytes queued for a peer that is not reading stay accounted.
async fn admit_memory_budget(
    State(state): State<Arc<RelayState>>,
    req: Request,
    next: Next,
) -> Response {
    let path = req.uri().path();
    let method = req.method();
    let content_len = req
        .headers()
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<usize>().ok());
    // Largest body any route in each class accepts; the route's own `DefaultBodyLimit` still applies.
    let route_req_cap_mib: usize = if path == "/v1/delivery"
        || (path.starts_with("/v1/blobs/") && *method == Method::PUT)
    {
        8
    } else if path == "/v1/delivery/groups" || path.starts_with("/v1/owner/") {
        2
    } else {
        1
    };
    let max_body_bytes = route_req_cap_mib * 1024 * 1024;
    if content_len.is_some_and(|len| len > max_body_bytes) {
        return StatusCode::PAYLOAD_TOO_LARGE.into_response();
    }
    let resp_mib: u32 = if path.starts_with("/v1/blobs/") && *method == Method::GET {
        8
    } else if path == "/v1/delivery" {
        8
    } else if path.starts_with("/v1/owner/") || path.starts_with("/v1/mailbox/") {
        2
    } else {
        1
    };

    let (parts, body) = req.into_parts();
    let budget = state.memory_budget_mib.clone();
    let mut held: Option<OwnedSemaphorePermit> = None;
    let read = transfer::read_body_within(
        body,
        max_body_bytes,
        &state.config.transfer_limits,
        |received| reserve_up_to(&budget, &mut held, request_body_mib(received)),
    )
    .await;
    let body = match read {
        Ok(body) => body,
        Err(BodyReadError::TimedOut) => return StatusCode::REQUEST_TIMEOUT.into_response(),
        Err(BodyReadError::TooLarge) => return StatusCode::PAYLOAD_TOO_LARGE.into_response(),
        Err(BodyReadError::Refused) => return StatusCode::SERVICE_UNAVAILABLE.into_response(),
        Err(BodyReadError::Broken) => return StatusCode::BAD_REQUEST.into_response(),
    };
    let total_mib = request_body_mib(body.len()).saturating_add(resp_mib).min(24);
    if !reserve_up_to(&budget, &mut held, total_mib) {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let Some(mut mem_permit) = held else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    let resp = next.run(Request::from_parts(parts, Body::from(body))).await;
    // The handler has returned: the request buffer and its working copies are gone and only
    // the response bytes stay resident until they are written. Give back the rest now, so a
    // peer that is slow to read a small response does not sit on a worst-case reservation.
    if let Some(len) = http_body::Body::size_hint(resp.body()).exact() {
        let keep = (len.div_ceil(1024 * 1024)).clamp(1, 24) as usize;
        let excess = mem_permit.num_permits().saturating_sub(keep);
        if excess > 0 {
            drop(mem_permit.split(excess));
        }
    }
    resp.map(|body| Body::new(PermitGuardedBody::new(body, mem_permit)))
}

/// Serve the relay on `listener`. Every connection is wrapped in a [`WriteStallGuard`], so a
/// peer that stops reading a response is disconnected and the memory that response holds is
/// released. Prefer this to calling `axum::serve` with [`router`] directly.
pub async fn serve(
    listener: tokio::net::TcpListener,
    state: Arc<RelayState>,
) -> std::io::Result<()> {
    let limits = state.config.transfer_limits;
    axum::serve(StallGuardListener::new(listener, limits), router(state)).await
}

/// Build the complete Haydn Beta Relay HTTP router.
pub fn router(state: Arc<RelayState>) -> Router {
    Router::new()
        .route("/v1/health", get(health))
        // 1. Credential-free Coppice delivery RPC + owner-bound group registration
        .route(
            "/v1/delivery",
            post(delivery_rpc).layer(DefaultBodyLimit::max(MAX_RPC_BYTES)),
        )
        .route(
            "/v1/delivery/groups",
            post(register_delivery_group).layer(DefaultBodyLimit::max(1024 * 1024)),
        )
        .route(
            "/v1/delivery/groups/{group_id}",
            delete(delete_unfinalized_delivery_group),
        )
        // 2. Signed account statement registry (256 KiB MAX_STATEMENT_BYTES cap)
        .route(
            "/v1/accounts/{account_id}/statements",
            post(publish_statement)
                .get(list_statements)
                .layer(DefaultBodyLimit::max(256 * 1024)),
        )
        .route(
            "/v1/accounts/{account_id}/statements/latest",
            get(latest_statement),
        )
        // 3. Single-use NTRU-sealed private invitations (GET never consumes! Explicit 64 KiB cap — Audit Neon H-03)
        .route(
            "/v1/invites",
            post(create_invite).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route("/v1/invites/{token}", get(preview_invite))
        .route(
            "/v1/invites/{token}/reserve",
            post(reserve_invite).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route(
            "/v1/invites/{token}/decision",
            post(decide_invite)
                .get(get_invite_decision)
                .layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route("/v1/invites/inbox/{account_id}", get(list_invite_requests))
        .route("/i/{token}", get(static_invite_landing_page))
        // 4. Participant-ACLed & unlinkable capability-token enrollment mailboxes + owner RPC bridge
        .route(
            "/v1/mailbox/caps",
            post(register_mailbox_caps).layer(DefaultBodyLimit::max(8 * 1024)),
        )
        .route(
            "/v1/mailbox/{channel_id}",
            post(post_mailbox)
                .get(poll_mailbox)
                .layer(DefaultBodyLimit::max(560 * 1024)),
        )
        .route(
            "/v1/owner/{group_id}/session",
            post(create_owner_rpc_session).layer(DefaultBodyLimit::max(4 * 1024)),
        )
        .route(
            "/v1/owner/{group_id}/rpc",
            post(owner_rpc_forward).layer(DefaultBodyLimit::max(MAX_OWNER_RPC_BYTES)),
        )
        .route("/v1/owner/{group_id}/pending", get(owner_rpc_pending))
        .route(
            "/v1/owner/{group_id}/reply/{req_id}",
            post(owner_rpc_reply).layer(DefaultBodyLimit::max(MAX_OWNER_RPC_BYTES)),
        )
        // 5. Content-free 7-day encrypted media blobs (voice notes / files)
        .route(
            "/v1/blobs/{object_id}",
            put(put_blob)
                .get(get_blob)
                .layer(DefaultBodyLimit::max(MAX_BLOB_BYTES)),
        )
        // 6. Optional exact-match public handles (ZERO prefix search / suggestions! Explicit 64 KiB cap)
        .route("/v1/handles/account/{account_id}", get(get_own_handle))
        .route(
            "/v1/handles/{handle}",
            put(register_handle)
                .get(lookup_handle_exact)
                .delete(delete_handle)
                .layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route(
            "/v1/handles/{handle}/request",
            post(submit_handle_request).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route(
            "/v1/handles/outgoing/{handle}/decision",
            get(get_handle_decision),
        )
        .route(
            "/v1/handles/inbox/{account_id}",
            get(list_handle_requests),
        )
        .route(
            "/v1/handles/requests/{req_id}/decision",
            post(decide_handle_request).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        // 7. Ephemeral TURN REST credentials (Falcon RequestProof admitted, zero account ID in tag)
        .route("/v1/turn/credentials", get(issue_turn_credentials))
        // 8. Zero-knowledge encrypted recovery directory slots & opt-in encrypted message archive chunks
        .route(
            "/v1/backup/slots/{slot_id}",
            put(put_backup_slot)
                .get(get_backup_slot)
                .delete(delete_backup_slot)
                .layer(DefaultBodyLimit::max(MAX_BACKUP_SLOT_BYTES)),
        )
        .route(
            "/v1/backup/chunks/{object_id}",
            put(put_backup_chunk)
                .get(get_backup_chunk)
                .delete(delete_backup_chunk)
                .layer(DefaultBodyLimit::max(MAX_BACKUP_CHUNK_BYTES)),
        )
        // 9. Remote attestation & 2-hop Oblivious HTTP (OHTTP) IP-hiding gateway
        .route("/v1/attestation", get(get_attestation))
        .route("/v1/ohttp/key", get(get_ohttp_key))
        .route(
            "/v1/ohttp",
            post(forward_ohttp).layer(DefaultBodyLimit::max(MAX_RPC_BYTES)),
        )
        // 10. Short-lived encrypted pairing channel for seed-free device/browser linking (AGENTS.md §2.6)
        .route(
            "/v1/pairing/{session_id}",
            post(post_pairing_request)
                .get(get_pairing_request)
                .layer(DefaultBodyLimit::max(32 * 1024)),
        )
        .route(
            "/v1/pairing/{session_id}/reply",
            post(post_pairing_reply)
                .get(get_pairing_reply)
                .layer(DefaultBodyLimit::max(32 * 1024)),
        )
        // 11. Unauthenticated, zero-logging, SSRF-proof GIF search & media proxy
        .route("/v1/gifs/trending", get(get_trending_gifs))
        .route("/v1/gifs/search", get(search_gifs))
        .route("/v1/gifs/local/{filename}", get(get_local_gif))
        .route("/v1/gifs/media", get(proxy_gif_media))
        .layer(middleware::from_fn_with_state(state.clone(), admit_memory_budget))
        .with_state(state)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn is_valid_hex_id(s: &str, expected_len: usize) -> bool {
    s.len() == expected_len && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

fn extract_enroll_group_id(channel_id: &str) -> Option<&str> {
    let rest = channel_id.strip_prefix("enroll-")?;
    let group_id = rest
        .strip_suffix("-to-owner")
        .or_else(|| rest.strip_suffix("-to-joiner"))?;
    if is_valid_hex_id(group_id, 64) {
        Some(group_id)
    } else {
        None
    }
}

pub(crate) fn is_cap_mailbox_channel(channel_id: &str) -> bool {
    channel_id
        .strip_prefix("cap-")
        .is_some_and(|hex_part| is_valid_hex_id(hex_part, 64))
}

pub(crate) fn constant_time_eq_bytes(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

#[derive(Serialize)]
struct HealthResponse {
    ok: bool,
    operator: String,
    deployment: String,
    version: &'static str,
    maintenance_failures: u64,
    last_maintenance_ok_ms: u64,
    services: SubsystemHealth,
}

async fn health(State(state): State<Arc<RelayState>>) -> Json<HealthResponse> {
    let services = state.subsystem_health();
    Json(HealthResponse {
        ok: services.edge,
        operator: state.config.operator_name.clone(),
        deployment: hex::encode(state.config.deployment_id),
        version: "0.1.0-beta",
        maintenance_failures: state.maintenance_failures.load(Ordering::SeqCst),
        last_maintenance_ok_ms: state.last_maintenance_ok_ms.load(Ordering::SeqCst),
        services,
    })
}

struct VerifiedCaller {
    account: String,
    stmt: AccountStatement,
    rev: u64,
    digest: String,
}

fn ensure_account_head_current(
    db: &Connection,
    account: &str,
    expected_rev: u64,
    expected_digest: &str,
) -> Result<(), StatusCode> {
    let head: Option<(i64, String)> = db
        .query_row(
            "SELECT revision, digest FROM account_statements WHERE account_id = ?1 ORDER BY revision DESC LIMIT 1",
            params![account],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    match head {
        Some((rev, digest)) if rev as u64 == expected_rev && digest == expected_digest => Ok(()),
        _ => Err(StatusCode::UNAUTHORIZED),
    }
}

/// Offloaded Falcon `RequestProof` verification with origin domain separation, concurrency admission,
/// and durable nonce consumption (Audits H-07, R2-M06, R3-H01, H-05, M-11):
/// - Bounds concurrent verification work via `auth_semaphore` (returns `503` under saturation).
/// - Never holds `state.db.lock()` across Falcon verification or body hashing.
/// - Decodes proof via `RequestProof::decode` with `<= 8192 B` header cap.
/// - Verifies `target = /origin/{configured_public_origin}{route_target}`.
/// - Returns verified `(account, stmt, rev, digest)` so mutating SQLite transactions re-check head!
async fn verify_and_consume_proof_async(
    state: Arc<RelayState>,
    headers: &HeaderMap,
    method: &'static str,
    route_target: String,
    body: Bytes,
) -> Result<VerifiedCaller, StatusCode> {
    let raw_hdr = headers
        .get("x-haydn-proof")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if raw_hdr.is_empty() || raw_hdr.len() > MAX_PROOF_HEADER_BYTES {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let permit = state
        .auth_semaphore
        .clone()
        .try_acquire_owned()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

    let res = tokio::task::spawn_blocking(move || {
        // Audit R4-H14: bind semaphore permit lifetime to blocking task completion!
        let _permit = permit;
        use base64::Engine as _;
        let proof_bytes = base64::engine::general_purpose::STANDARD
            .decode(&raw_hdr)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;
        let proof = RequestProof::decode(&proof_bytes).map_err(|_| StatusCode::UNAUTHORIZED)?;
        let account_hex = hex::encode(proof.account);
        let now_secs = now_ms() / 1000;

        // 1. Briefly fetch account statement and release SQLite mutex immediately!
        let (stmt_json, stmt_digest): (String, String) = {
            let db = state
                .db
                .lock()
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            db.query_row(
                "SELECT statement_json, digest FROM account_statements WHERE account_id = ?1 ORDER BY revision DESC LIMIT 1",
                params![account_hex],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
            .ok_or(StatusCode::UNAUTHORIZED)?
        };

        // 2. Cryptographic verification & body SHA-256 run OUTSIDE any mutex!
        let stmt: AccountStatement =
            serde_json::from_str(&stmt_json).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        state.verify_statement(&stmt)?;
        if proof.revision != stmt.revision {
            return Err(StatusCode::UNAUTHORIZED);
        }
        let scoped_target = origin_scoped_target(&state.config.public_origin, &route_target);
        proof
            .verify(&stmt, method, &scoped_target, &body, now_secs)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;

        // 3. Re-acquire SQLite mutex briefly to re-check head (Audit M-11) & durably consume nonce
        let nonce_hex = hex::encode(proof.nonce);
        {
            let db = state
                .db
                .lock()
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            ensure_account_head_current(&db, &account_hex, stmt.revision, &stmt_digest)?;
            let _ = db.execute(
                "DELETE FROM consumed_nonces WHERE expires_at_secs < ?1",
                params![now_secs as i64],
            );
            let inserted = db
                .execute(
                    "INSERT OR IGNORE INTO consumed_nonces(nonce_hex, expires_at_secs) VALUES(?1, ?2)",
                    params![nonce_hex, (now_secs + 600) as i64],
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if inserted != 1 {
                return Err(StatusCode::UNAUTHORIZED);
            }
        }
        let rev = stmt.revision;
        Ok(VerifiedCaller {
            account: account_hex,
            stmt,
            rev,
            digest: stmt_digest,
        })
    })
    .await;

    match res {
        Ok(inner) => inner,
        Err(_) => Err(StatusCode::INTERNAL_SERVER_ERROR),
    }
}

// --- 1. Coppice Delivery RPC + Owner-Bound Group Registration ---


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handle_request_unique_client_request_id_prevents_post_accept_duplicates() {
        let dir = std::env::temp_dir().join(format!(
            "haydn-relay-r9-m04-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let mut cfg = RelayConfig::local_test(dir.clone(), "test-op");
        cfg.public_origin = "127.0.0.1:8787".to_string();
        let state = RelayState::open(cfg).expect("open relay state");
        let db = state.db.lock().unwrap();
        let req_id = "aa".repeat(32);
        db.execute(
            "INSERT INTO handle_requests(target_account, handle, sender_account, sender_display_name, intro_text, intro_proof_json, status, client_request_id, created_at_ms)
             VALUES('t1', 'alice', 's1', 'Bob', 'hi', '{}', 'accepted', ?1, 1000)",
            params![req_id],
        )
        .unwrap();
        // Attempting to insert a second 'pending' row with the same client_request_id MUST fail DB uniqueness!
        let dup = db.execute(
            "INSERT INTO handle_requests(target_account, handle, sender_account, sender_display_name, intro_text, intro_proof_json, status, client_request_id, created_at_ms)
             VALUES('t1', 'alice', 's1', 'Bob', 'hi', '{}', 'pending', ?1, 2000)",
            params![req_id],
        );
        assert!(dup.is_err(), "duplicate client_request_id across terminal/pending must fail unique index");
        // And the lookup query resolves the existing terminal row's client_request_id cleanly
        let found: Option<String> = db
            .query_row(
                "SELECT client_request_id FROM handle_requests WHERE target_account = 't1' AND sender_account = 's1' AND client_request_id = ?1 LIMIT 1",
                params![req_id],
                |r| r.get(0),
            )
            .optional()
            .unwrap();
        assert_eq!(found.as_deref(), Some(req_id.as_str()));
        drop(db);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn abandoned_unfinalized_group_reclaimed_only_when_no_dependencies_remain() {
        let dir = std::env::temp_dir().join(format!(
            "haydn-relay-r11-m03-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let mut cfg = RelayConfig::local_test(dir.clone(), "test-op");
        cfg.public_origin = "127.0.0.1:8787".to_string();
        let state = RelayState::open(cfg).expect("open relay state");
        let gid = [0x42u8; 32];
        let gid_hex = hex::encode(gid);
        {
            let mut replica = state.replica.lock().unwrap();
            replica
                .configure(&DeliveryConfig {
                    group: gid,
                    control_capability: [0x11u8; 32],
                    authority_key: vec![0x22u8; 897],
                })
                .unwrap();
        }
        let now = now_ms();
        let stale_ts = now.saturating_sub(UNFINALIZED_GROUP_TTL_MS + 10_000);
        {
            let db = state.db.lock().unwrap();
            db.execute(
                "INSERT INTO group_owners(group_id, owner_account, created_at_ms) VALUES(?1, 'owner1', ?2)",
                params![gid_hex, stale_ts as i64],
            )
            .unwrap();
            // Active unexpired handle decision referencing this group MUST block reclamation!
            db.execute(
                "INSERT INTO handle_requests(target_account, handle, sender_account, sender_display_name, intro_text, intro_proof_json, status, decision_payload, decision_expires_at_ms, client_request_id, created_at_ms)
                 VALUES('owner1', 'alice', 'joiner1', 'Bob', 'hi', '{}', 'accepted', ?1, ?2, ?3, ?4)",
                params![
                    format!("{{\"groupIdHex\":\"{gid_hex}\"}}"),
                    (now + 60_000) as i64,
                    "bb".repeat(32),
                    stale_ts as i64
                ],
            )
            .unwrap();
        }
        state.run_maintenance();
        {
            let db = state.db.lock().unwrap();
            let count: i64 = db
                .query_row(
                    "SELECT COUNT(*) FROM group_owners WHERE group_id = ?1",
                    params![gid_hex],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(count, 1, "group with active decision must NOT be reclaimed");
            // Expire the handle decision
            db.execute(
                "UPDATE handle_requests SET decision_expires_at_ms = ?1",
                params![(now - 1_000) as i64],
            )
            .unwrap();
        }
        state.run_maintenance();
        {
            let db = state.db.lock().unwrap();
            let count: i64 = db
                .query_row(
                    "SELECT COUNT(*) FROM group_owners WHERE group_id = ?1",
                    params![gid_hex],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(count, 0, "abandoned unfinalized group past TTL must be reclaimed");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn accepted_handle_decision_survives_handle_removal_and_reclamation_fails_closed_on_missing_replica_config() {
        let dir = std::env::temp_dir().join(format!(
            "haydn-relay-r12-m01-m05-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let mut cfg = RelayConfig::local_test(dir.clone(), "test-op");
        cfg.public_origin = "127.0.0.1:8787".to_string();
        let state = RelayState::open(cfg).expect("open relay state");
        let now = now_ms() as i64;
        let req_id = "cc".repeat(32);
        let orphan_gid = hex::encode([0x99u8; 32]);
        {
            let mut db = state.db.lock().unwrap();
            // 1. Insert accepted handle decision WITHOUT any row in `handles` (simulating handle removal/rename!)
            db.execute(
                "INSERT INTO handle_requests(target_account, handle, sender_account, sender_display_name, intro_text, intro_proof_json, status, decision_payload, decision_expires_at_ms, client_request_id, created_at_ms)
                 VALUES('owner1', 'alice', 'sender1', 'Bob', 'hi', '{}', 'accepted', '{\"group\":\"abc\"}', ?1, ?2, ?3)",
                params![now + 60_000, req_id, now],
            )
            .unwrap();
            let found: Option<String> = db
                .query_row(
                    "SELECT decision_payload FROM handle_requests WHERE handle = 'alice' AND sender_account = 'sender1' AND client_request_id = ?1 AND status = 'accepted' AND COALESCE(decision_expires_at_ms, created_at_ms + ?2) >= ?3",
                    params![req_id, DECISION_TTL_MS as i64, now],
                    |r| r.get(0),
                )
                .optional()
                .unwrap();
            assert_eq!(found.as_deref(), Some("{\"group\":\"abc\"}"));

            // 2. Codex R12-M01: group_owners row whose replica config is missing MUST fail closed (SERVICE_UNAVAILABLE), NOT delete!
            db.execute(
                "INSERT INTO group_owners(group_id, owner_account, created_at_ms) VALUES(?1, 'owner1', 1000)",
                params![orphan_gid],
            )
            .unwrap();
            let err = reclaim_unfinalized_group_if_unused(&mut db, &state.replica, &orphan_gid, now as u64);
            assert_eq!(err, Err(StatusCode::SERVICE_UNAVAILABLE));
            let still_there: i64 = db
                .query_row("SELECT COUNT(*) FROM group_owners WHERE group_id = ?1", params![orphan_gid], |r| r.get(0))
                .unwrap();
            assert_eq!(still_there, 1);
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn one_participant_cannot_fill_a_groups_owner_rpc_queue() {
        fn queue(bridge: &mut OwnerBridge, group: &str, account: &str) -> bool {
            if !bridge.can_enqueue(group, account, 100) {
                return false;
            }
            bridge.next_id += 1;
            bridge.total_bytes += 100;
            let id = bridge.next_id;
            bridge.pending.entry(group.to_string()).or_default().push(PendingOwnerRpc {
                id,
                account_id: account.to_string(),
                request_b64: String::new(),
                byte_weight: 100,
                responder: None,
            });
            true
        }
        let mut bridge = OwnerBridge::default();
        for _ in 0..MAX_OWNER_PENDING_PER_GROUP_ACCOUNT {
            assert!(queue(&mut bridge, "g1", "mallory"));
        }
        assert!(!queue(&mut bridge, "g1", "mallory"), "one account is held to half the queue");
        for _ in 0..MAX_OWNER_PENDING_PER_GROUP_ACCOUNT {
            assert!(queue(&mut bridge, "g1", "alice"), "another participant still gets through");
        }
        assert!(!queue(&mut bridge, "g1", "carol"), "the whole queue stays capped");
        assert!(queue(&mut bridge, "g2", "mallory"), "other groups are unaffected");
        // Removing an entry frees that account's share again.
        let first = bridge.pending["g1"][0].id;
        assert!(bridge.remove_entry("g1", first).is_some());
        assert!(queue(&mut bridge, "g1", "mallory"));
        // The global byte ceiling still applies.
        assert!(!bridge.can_enqueue("g3", "alice", MAX_OWNER_BRIDGE_TOTAL_BYTES));
    }

    // --- Round 1 regression tests: memory admission follows real bytes (R1-H2 / R1-H3) ---

    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, TcpSocket, TcpStream};

    const MIB: usize = 1024 * 1024;

    async fn start_guarded_relay(
        dir: &std::path::Path,
        limits: TransferLimits,
    ) -> (Arc<RelayState>, std::net::SocketAddr, tokio::task::JoinHandle<()>) {
        let config =
            RelayConfig::local_test(dir.to_path_buf(), "haydn-op").with_transfer_limits(limits);
        let state = RelayState::open(config).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let serving = state.clone();
        let server = tokio::spawn(async move {
            let _ = serve(listener, serving).await;
        });
        (state, addr, server)
    }

    fn limits_ms(idle_or_stall: u64, deadline: u64) -> TransferLimits {
        TransferLimits {
            request_body_idle: Duration::from_millis(idle_or_stall),
            request_body_grace: Duration::from_millis(deadline),
            response_write_stall: Duration::from_millis(idle_or_stall),
            response_drain_grace: Duration::from_millis(deadline),
            min_bytes_per_sec: 0,
        }
    }

    async fn status_line(stream: &mut TcpStream) -> String {
        let mut line = Vec::new();
        let mut byte = [0u8; 1];
        while !line.ends_with(b"\r\n") {
            match stream.read(&mut byte).await {
                Ok(1) => line.push(byte[0]),
                _ => break,
            }
        }
        String::from_utf8_lossy(&line).trim_end().to_string()
    }

    async fn eventually(check: impl Fn() -> bool) -> bool {
        for _ in 0..1000 {
            if check() {
                return true;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        check()
    }

    fn free_mib(state: &RelayState) -> usize {
        state.memory_budget_mib.available_permits()
    }

    /// R1-H2: a connection that announces a large body and sends nothing used to reserve up to
    /// 24 of the 96 MiB before one byte arrived and to keep it for as long as it stayed open, so
    /// a handful of idle connections made every route, `/v1/health` included, answer 503.
    #[tokio::test]
    async fn announced_but_unsent_request_bodies_reserve_nothing_and_time_out() {
        let dir = tempfile::tempdir().unwrap();
        let (state, addr, server) = start_guarded_relay(dir.path(), limits_ms(600, 10_000)).await;

        let mut idle = Vec::new();
        for _ in 0..16 {
            let mut stream = TcpStream::connect(addr).await.unwrap();
            stream
                .write_all(
                    b"POST /v1/delivery HTTP/1.1\r\nHost: relay\r\nContent-Length: 8388608\r\n\r\n",
                )
                .await
                .unwrap();
            idle.push(stream);
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert_eq!(free_mib(&state), MEMORY_BUDGET_MIB, "idle announced bodies must hold no budget");

        let mut health = TcpStream::connect(addr).await.unwrap();
        health
            .write_all(b"GET /v1/health HTTP/1.1\r\nHost: relay\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        assert_eq!(status_line(&mut health).await, "HTTP/1.1 200 OK");

        for stream in idle.iter_mut() {
            assert_eq!(status_line(stream).await, "HTTP/1.1 408 Request Timeout");
        }
        assert_eq!(free_mib(&state), MEMORY_BUDGET_MIB);
        server.abort();
    }

    /// R1-H2: the request share of the budget follows the bytes that actually arrived and is
    /// released when the sender stalls.
    #[tokio::test]
    async fn partial_request_body_reservation_follows_received_bytes_and_ends_on_stall() {
        let dir = tempfile::tempdir().unwrap();
        let (state, addr, server) = start_guarded_relay(dir.path(), limits_ms(2_000, 10_000)).await;

        let mut stream = TcpStream::connect(addr).await.unwrap();
        stream
            .write_all(b"POST /v1/delivery HTTP/1.1\r\nHost: relay\r\nContent-Length: 4194304\r\n\r\n")
            .await
            .unwrap();
        stream.write_all(&vec![0u8; MIB]).await.unwrap();
        // 1 MiB received is charged 2 MiB; the 3 MiB that never arrive are charged nothing.
        assert!(eventually(|| free_mib(&state) == MEMORY_BUDGET_MIB - 2).await, "{}", free_mib(&state));
        assert_eq!(status_line(&mut stream).await, "HTTP/1.1 408 Request Timeout");
        assert!(eventually(|| free_mib(&state) == MEMORY_BUDGET_MIB).await);

        // An over-announced body is refused before anything is read or reserved.
        let mut big = TcpStream::connect(addr).await.unwrap();
        big.write_all(b"POST /v1/delivery HTTP/1.1\r\nHost: relay\r\nContent-Length: 8388609\r\n\r\n")
            .await
            .unwrap();
        assert_eq!(status_line(&mut big).await, "HTTP/1.1 413 Payload Too Large");
        server.abort();
    }

    /// R1-H3: an 8 MiB response handed to a peer that does not read used to drop its reservation
    /// at once while the bytes stayed queued, so stalled readers could exhaust process memory.
    /// The reservation now stays with the unsent bytes, and the stalled peer is disconnected.
    #[tokio::test]
    async fn unread_response_stays_reserved_until_the_stalled_peer_is_cut_off() {
        let dir = tempfile::tempdir().unwrap();
        let (state, addr, server) = start_guarded_relay(dir.path(), limits_ms(1_500, 10_000)).await;
        let object_id = "ab".repeat(32);
        let blob: Vec<u8> = (0..8 * MIB).map(|i| (i % 251) as u8).collect();
        state
            .db
            .lock()
            .unwrap()
            .execute(
                "INSERT INTO blobs(object_id, owner_account, data, expires_at_ms) VALUES(?1, 'owner', ?2, ?3)",
                params![object_id, blob, (now_ms() + 600_000) as i64],
            )
            .unwrap();
        let request = format!("GET /v1/blobs/{object_id} HTTP/1.1\r\nHost: relay\r\nConnection: close\r\n\r\n");

        // A peer that reads gets the whole blob, and the reservation ends with the transfer.
        let mut reader = TcpStream::connect(addr).await.unwrap();
        reader.write_all(request.as_bytes()).await.unwrap();
        let mut received = Vec::new();
        reader.read_to_end(&mut received).await.unwrap();
        let split = received.windows(4).position(|w| w == b"\r\n\r\n").unwrap() + 4;
        let head = String::from_utf8_lossy(&received[..split]).to_ascii_lowercase();
        assert!(head.starts_with("http/1.1 200 ok"), "{head}");
        assert!(head.contains(&format!("content-length: {}", blob.len())), "{head}");
        assert!(received[split..] == blob[..]);
        assert!(eventually(|| free_mib(&state) == MEMORY_BUDGET_MIB).await);

        // A peer that never reads: the 8 MiB of response bytes stay reserved while unsent...
        let socket = TcpSocket::new_v4().unwrap();
        socket.set_recv_buffer_size(4096).unwrap();
        let mut stalled = socket.connect(addr).await.unwrap();
        stalled.write_all(request.as_bytes()).await.unwrap();
        assert!(eventually(|| free_mib(&state) == MEMORY_BUDGET_MIB - 8).await, "{}", free_mib(&state));
        tokio::time::sleep(Duration::from_millis(400)).await;
        assert_eq!(
            free_mib(&state),
            MEMORY_BUDGET_MIB - 8,
            "unsent response bytes must stay accounted while the peer is not reading"
        );
        assert_eq!(
            state.blob_read_semaphore.available_permits(),
            MAX_CONCURRENT_BLOB_READS - 1,
            "an unfinished blob download must keep its read slot"
        );
        // ...and are released when the write-stall guard disconnects the peer.
        assert!(eventually(|| free_mib(&state) == MEMORY_BUDGET_MIB).await);
        assert_eq!(state.blob_read_semaphore.available_permits(), MAX_CONCURRENT_BLOB_READS);
        let mut drained = Vec::new();
        let _ = stalled.read_to_end(&mut drained).await;
        assert!(drained.len() < blob.len(), "the stalled transfer must have been cut short");
        server.abort();
    }
}
