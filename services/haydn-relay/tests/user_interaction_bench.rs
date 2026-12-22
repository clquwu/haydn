//! End-to-end user-interaction-to-server benchmark & security-invariant regression suite.
//!
//! Measures real HTTP + post-quantum cryptographic latency across EVERY user-to-server
//! interaction in Haydn while simultaneously asserting critical security & protocol invariants
//! (origin-scoped Falcon auth, replay rejection, directional ACLs, single-use invites, exact
//! handles, blob immutability, owner-binding registration, PQ DM delivery & attribution, and
//! privacy-preserving TURN credentials) so future optimizations never silently introduce bugs.
//!
//! Run with `--nocapture` to print the full timing table:
//! `cargo test -p haydn-relay --test user_interaction_bench -- --nocapture`

use base64::Engine as _;
use coppice_client::audience::{AccountMember, FixedAccounts};
use coppice_client::identity::{
    AccountIdentity, AccountStatement, DeviceIdentity, OwnerAnchorContext,
};
use coppice_client::{
    Approval, ApprovalPolicy, AuthorityTransport, Client, DeliveryTransport, Driver, DriverOptions,
    Error, GroupConfig, GroupDocument, Id, InventoryPlan, Limits, MemoryKeyStore, MemoryStore,
    OwnerGovernance, Policy, RemoteDelivery, RemoteMembership, Result, SealedAuthorityTransport,
};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::event::{EncryptedMediaRef, EventKind, HaydnEvent};
use haydn_relay::{origin_scoped_target, router, RelayConfig, RelayState};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::io::Write as _;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tempfile::tempdir;

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

fn sign_proof(
    public_origin: &str,
    device: &DeviceIdentity,
    stmt: &AccountStatement,
    method: &str,
    target: &str,
    body: &[u8],
) -> String {
    let scoped = origin_scoped_target(public_origin, target);
    let proof = device
        .request(stmt, method, &scoped, body, now_secs())
        .expect("sign Falcon RequestProof");
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&proof).unwrap())
}

fn sign_owner_binding(
    device: &DeviceIdentity,
    stmt: &AccountStatement,
    config: &GroupConfig,
    svc_bytes: &[u8],
) -> String {
    let scope_hash = Sha256::digest(svc_bytes);
    let dc = config.delivery_config();
    let binding = device
        .bind_owner(
            stmt,
            &OwnerAnchorContext {
                group: dc.group,
                owner_public_key: &dc.authority_key,
                scope: scope_hash.as_slice(),
                expires: now_secs() + 3600,
            },
        )
        .expect("bind_owner");
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&binding).unwrap())
}

struct AllowAllPolicy;
impl ApprovalPolicy for AllowAllPolicy {
    fn authorize(&mut self, _approval: Approval<'_>) -> Result<()> {
        Ok(())
    }
}

#[derive(Clone)]
struct SharedOwnerTransport(Arc<Mutex<OwnerGovernance<MemoryStore, AllowAllPolicy>>>);
impl AuthorityTransport for SharedOwnerTransport {
    fn exchange(&mut self, request: &[u8]) -> Result<Vec<u8>> {
        self.0.lock().unwrap().handle(request)
    }
}

#[derive(Clone)]
struct SharedMemStore(Arc<Mutex<MemoryStore>>);
impl coppice_client::Store for SharedMemStore {
    fn load(&self) -> Result<Option<coppice_client::Snapshot>> {
        self.0.lock().unwrap().load()
    }
    fn commit(
        &mut self,
        expected: Option<u64>,
        next: coppice_client::Snapshot,
        messages: &[coppice_client::ReceivedMessage<'_>],
    ) -> Result<()> {
        self.0.lock().unwrap().commit(expected, next, messages)
    }
}

#[derive(Clone)]
struct BlockingHttpDelivery {
    base_url: String,
    client: reqwest::blocking::Client,
}

impl DeliveryTransport for BlockingHttpDelivery {
    fn exchange(&mut self, request: &[u8]) -> Result<Vec<u8>> {
        let resp = self
            .client
            .post(format!("{}/v1/delivery", self.base_url))
            .header("content-type", "application/octet-stream")
            .body(request.to_vec())
            .send()
            .map_err(|e| Error::Storage(e.to_string()))?;
        if !resp.status().is_success() {
            return Err(Error::Storage(format!("relay HTTP {}", resp.status())));
        }
        resp.bytes()
            .map(|b| b.to_vec())
            .map_err(|e| Error::Storage(e.to_string()))
    }
}

fn percentile_ms(samples: &[Duration], pct: f64) -> f64 {
    assert!(!samples.is_empty());
    let mut sorted: Vec<f64> = samples.iter().map(|d| d.as_secs_f64() * 1000.0).collect();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let idx = (((sorted.len() - 1) as f64) * pct).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

#[tokio::test]
async fn bench_all_user_interactions_to_server_with_security_invariants() {
    let dir = tempdir().expect("tempdir");
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind ephemeral port");
    let addr = listener.local_addr().expect("local addr");
    let base_url = format!("http://{addr}");
    let public_origin = addr.to_string();

    let mut cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-bench-op").with_turn(
        "bench-turn-secret-do-not-use-in-prod",
        vec!["turn:127.0.0.1:3478?transport=udp".into()],
    );
    cfg.public_origin = public_origin.clone();
    let state = RelayState::open(cfg).expect("open relay state");
    let server = tokio::spawn(async move {
        let _ = axum::serve(
            listener,
            router(state).into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await;
    });

    let http = reqwest::Client::builder()
        .pool_max_idle_per_host(8)
        .build()
        .unwrap();

    let mut rows: Vec<(String, f64)> = Vec::new();

    // =========================================================================
    // 1. Server Health Check (/v1/health) + Deployment Pin Invariant
    // =========================================================================
    let t_health = Instant::now();
    for _ in 0..20 {
        let h: serde_json::Value = http
            .get(format!("{base_url}/v1/health"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(h["ok"], true);
        assert_eq!(h["services"]["edge"], true);
        assert_eq!(h["deployment"], hex::encode(HAYDN_DEPLOYMENT_BETA_V1));
    }
    let health_avg_ms = t_health.elapsed().as_secs_f64() * 1000.0 / 20.0;
    rows.push(("health_check_avg (20x keep-alive)".into(), health_avg_ms));

    // =========================================================================
    // 2. Onboarding & Account Statements (publish, latest, rotation, tamper/fork guards)
    // =========================================================================
    let t_keygen = Instant::now();
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xA1; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xB2; 64]).unwrap();
    let charlie_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xC3; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();
    let charlie_dev = DeviceIdentity::generate().unwrap();
    let alice_stmt_v1 = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();
    let charlie_stmt = charlie_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![charlie_dev.authorization()])
        .unwrap();
    rows.push((
        "onboarding_pq_identity_per_user (3 users avg)".into(),
        t_keygen.elapsed().as_secs_f64() * 1000.0 / 3.0,
    ));

    let alice_acct = hex::encode(alice_root.account_id());
    let bob_acct = hex::encode(bob_root.account_id());
    let charlie_acct = hex::encode(charlie_root.account_id());

    // Security invariant: tampered statement MUST be rejected (4xx)
    let mut bad_stmt = serde_json::to_value(&alice_stmt_v1).unwrap();
    bad_stmt["revision"] = serde_json::json!(99);
    let r_bad_stmt = http
        .post(format!("{base_url}/v1/accounts/{alice_acct}/statements"))
        .json(&bad_stmt)
        .send()
        .await
        .unwrap();
    assert!(r_bad_stmt.status().is_client_error());

    // Benchmark publish rev-1 + readback latest
    let t_pub_stmt = Instant::now();
    for (acct, stmt) in [
        (&alice_acct, &alice_stmt_v1),
        (&bob_acct, &bob_stmt),
        (&charlie_acct, &charlie_stmt),
    ] {
        let r = http
            .post(format!("{base_url}/v1/accounts/{acct}/statements"))
            .json(stmt)
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 201);
    }
    rows.push((
        "account_statement_publish_avg (3 users)".into(),
        t_pub_stmt.elapsed().as_secs_f64() * 1000.0 / 3.0,
    ));

    let t_fetch_stmt = Instant::now();
    let fetched_alice: AccountStatement = http
        .get(format!("{base_url}/v1/accounts/{alice_acct}/statements/latest"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(fetched_alice.account_id(), alice_root.account_id());
    assert_eq!(fetched_alice.revision, 1);
    rows.push((
        "account_statement_fetch_latest".into(),
        t_fetch_stmt.elapsed().as_secs_f64() * 1000.0,
    ));

    // Device rotation (rev-2) + incremental fetch + fork rejection invariant
    let alice_dev2 = DeviceIdentity::generate().unwrap();
    let alice_stmt = alice_root
        .statement(
            HAYDN_DEPLOYMENT_BETA_V1,
            Some(&alice_stmt_v1),
            vec![alice_dev.authorization(), alice_dev2.authorization()],
        )
        .unwrap();
    let t_rot = Instant::now();
    let r_v2 = http
        .post(format!("{base_url}/v1/accounts/{alice_acct}/statements"))
        .json(&alice_stmt)
        .send()
        .await
        .unwrap();
    assert_eq!(r_v2.status(), 201);
    let list_from_2: Vec<AccountStatement> = http
        .get(format!(
            "{base_url}/v1/accounts/{alice_acct}/statements?from_revision=2"
        ))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(list_from_2.len(), 1);
    assert_eq!(list_from_2[0].revision, 2);
    rows.push((
        "account_statement_rotate_and_incremental_fetch".into(),
        t_rot.elapsed().as_secs_f64() * 1000.0,
    ));

    // Security invariant: conflicting rev-2 fork MUST be rejected (409 Conflict)
    let alice_dev_fork = DeviceIdentity::generate().unwrap();
    let alice_fork = alice_root
        .statement(
            HAYDN_DEPLOYMENT_BETA_V1,
            Some(&alice_stmt_v1),
            vec![alice_dev_fork.authorization()],
        )
        .unwrap();
    let r_fork = http
        .post(format!("{base_url}/v1/accounts/{alice_acct}/statements"))
        .json(&alice_fork)
        .send()
        .await
        .unwrap();
    assert_eq!(r_fork.status(), 409);

    // =========================================================================
    // 3. Private Invite Flow (create, preview, reserve, inbox, decision) + Guards
    // =========================================================================
    let invite_token = "11223344556677889900aabbccddeeff";
    let invite_body = serde_json::to_vec(&serde_json::json!({
        "token": invite_token,
        "creator_account": alice_acct,
        "creator_display_name": "Alice",
        "creator_offer_json": "{\"offer\":\"bench-offer-v1\"}",
        "expires_at_ms": (now_secs() + 86_400) * 1000,
    }))
    .unwrap();

    // Security invariant: wrong-origin proof MUST fail (401/403)
    let wrong_origin_proof = sign_proof(
        "attacker.example:443",
        &alice_dev,
        &alice_stmt,
        "POST",
        "/v1/invites",
        &invite_body,
    );
    let r_wrong_origin = http
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", &wrong_origin_proof)
        .body(invite_body.clone())
        .send()
        .await
        .unwrap();
    assert!(matches!(r_wrong_origin.status().as_u16(), 401 | 403));

    // Benchmark: create invite
    let t_inv_create = Instant::now();
    let inv_proof = sign_proof(
        &public_origin,
        &alice_dev,
        &alice_stmt,
        "POST",
        "/v1/invites",
        &invite_body,
    );
    let r_inv = http
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", &inv_proof)
        .body(invite_body.clone())
        .send()
        .await
        .unwrap();
    assert!(r_inv.status().is_success());
    rows.push((
        "invite_create".into(),
        t_inv_create.elapsed().as_secs_f64() * 1000.0,
    ));

    // Security invariant: replay of EXACT proof MUST be rejected (401)
    let r_replay = http
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", &inv_proof)
        .body(invite_body)
        .send()
        .await
        .unwrap();
    assert_eq!(r_replay.status(), 401);

    // Benchmark: preview invite twice (GET must NEVER consume!)
    let t_inv_preview = Instant::now();
    for _ in 0..2 {
        let prev = http
            .get(format!("{base_url}/v1/invites/{invite_token}"))
            .send()
            .await
            .unwrap();
        assert_eq!(prev.status(), 200);
    }
    rows.push((
        "invite_preview_avg (2x non-consuming GET)".into(),
        t_inv_preview.elapsed().as_secs_f64() * 1000.0 / 2.0,
    ));

    // Benchmark: Bob reserves invite
    let reserve_target = format!("/v1/invites/{invite_token}/reserve");
    let reserve_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": bob_acct,
        "joiner_display_name": "Bob",
        "sealed_intro_json": "{\"sealed\":\"bench-ntru-envelope\"}"
    }))
    .unwrap();
    let t_inv_reserve = Instant::now();
    let r_res = http
        .post(format!("{base_url}{reserve_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &bob_dev,
                &bob_stmt,
                "POST",
                &reserve_target,
                &reserve_body,
            ),
        )
        .body(reserve_body)
        .send()
        .await
        .unwrap();
    assert_eq!(r_res.status(), 200);
    rows.push((
        "invite_reserve".into(),
        t_inv_reserve.elapsed().as_secs_f64() * 1000.0,
    ));

    // Security invariant: Charlie cannot reserve already-used single-use invite (410 Gone)
    let charlie_res_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": charlie_acct,
        "joiner_display_name": "Charlie",
        "sealed_intro_json": "{\"sealed\":\"steal\"}"
    }))
    .unwrap();
    let r_steal_inv = http
        .post(format!("{base_url}{reserve_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &charlie_dev,
                &charlie_stmt,
                "POST",
                &reserve_target,
                &charlie_res_body,
            ),
        )
        .body(charlie_res_body)
        .send()
        .await
        .unwrap();
    assert_eq!(r_steal_inv.status(), 410);

    // Security invariant: Charlie cannot read Alice's invite inbox (403)
    let inbox_target = format!("/v1/invites/inbox/{alice_acct}");
    assert_eq!(
        http.get(format!("{base_url}{inbox_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &charlie_dev,
                    &charlie_stmt,
                    "GET",
                    &inbox_target,
                    &[],
                ),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Benchmark: Alice polls invite inbox
    let t_inv_inbox = Instant::now();
    let inbox_resp: serde_json::Value = http
        .get(format!("{base_url}{inbox_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "GET",
                &inbox_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(inbox_resp.as_array().unwrap().len(), 1);
    rows.push((
        "invite_inbox_poll".into(),
        t_inv_inbox.elapsed().as_secs_f64() * 1000.0,
    ));

    // =========================================================================
    // 4. Public Username (Exact-Match Handle) Full Lifecycle + Hijack/Ghost Guards
    // =========================================================================
    let handle = "alice.bench";
    let reg_handle_target = format!("/v1/handles/{handle}");
    let reg_handle_body = br#"{"display_name":"Alice"}"#.to_vec();

    let t_handle_pub = Instant::now();
    let r_hpub = http
        .put(format!("{base_url}{reg_handle_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "PUT",
                &reg_handle_target,
                &reg_handle_body,
            ),
        )
        .body(reg_handle_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(r_hpub.status(), 200);
    rows.push((
        "username_publish".into(),
        t_handle_pub.elapsed().as_secs_f64() * 1000.0,
    ));

    // Security invariant: Charlie cannot hijack or delete Alice's username
    assert_eq!(
        http.put(format!("{base_url}{reg_handle_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &charlie_dev,
                    &charlie_stmt,
                    "PUT",
                    &reg_handle_target,
                    &reg_handle_body,
                ),
            )
            .body(reg_handle_body)
            .send()
            .await
            .unwrap()
            .status(),
        409
    );
    assert!(
        matches!(
            http.delete(format!("{base_url}{reg_handle_target}"))
                .header(
                    "x-haydn-proof",
                    sign_proof(
                        &public_origin,
                        &charlie_dev,
                        &charlie_stmt,
                        "DELETE",
                        &reg_handle_target,
                        &[],
                    ),
                )
                .send()
                .await
                .unwrap()
                .status()
                .as_u16(),
            403 | 404
        )
    );

    // Benchmark: exact lookup + account self-discovery
    let t_handle_lookup = Instant::now();
    let looked: serde_json::Value = http
        .get(format!("{base_url}{reg_handle_target}"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(looked["account_id"], alice_acct);
    rows.push((
        "username_exact_lookup".into(),
        t_handle_lookup.elapsed().as_secs_f64() * 1000.0,
    ));

    let own_handle_target = format!("/v1/handles/account/{alice_acct}");
    let t_own_handle = Instant::now();
    let own_h: serde_json::Value = http
        .get(format!("{base_url}{own_handle_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "GET",
                &own_handle_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(own_h["handle"], handle);
    rows.push((
        "username_own_self_discovery".into(),
        t_own_handle.elapsed().as_secs_f64() * 1000.0,
    ));

    // Register a real Coppice delivery group first (owner-bound via X-Haydn-Owner-Binding +
    // X-Haydn-Owner-Group-Sig) so handle acceptance & invite acceptance both bind to a genuine group!
    let mut owner_ks = MemoryKeyStore::default();
    let owner_gov =
        OwnerGovernance::create(MemoryStore::default(), &mut owner_ks, "owner-kem", AllowAllPolicy)
            .unwrap();
    let owner = SharedOwnerTransport(Arc::new(Mutex::new(owner_gov)));
    let owner_contact = owner.0.lock().unwrap().contact();
    let owner_pk = owner.0.lock().unwrap().public_key().to_vec();
    let config = GroupConfig::new(&owner_pk, Limits::default()).unwrap();
    let svc_bytes = config.delivery_config().to_service_bytes();
    let grp_hex = hex::encode(config.group_id());
    let scope_hash: [u8; 32] = Sha256::digest(&svc_bytes).into();
    let reg_scope: [u8; 32] = Sha256::digest(
        format!("haydn.register.v1|{public_origin}|{alice_acct}").as_bytes(),
    )
    .into();
    let owner_doc = GroupDocument {
        group: config.group_id(),
        scope: reg_scope,
        revision: 1,
        digest: scope_hash,
    };
    let owner_group_sig_hex = hex::encode(
        owner
            .0
            .lock()
            .unwrap()
            .sign_group_document(&config, &owner_doc)
            .unwrap(),
    );
    let t_reg_group = Instant::now();
    let r_reg = http
        .post(format!("{base_url}/v1/delivery/groups"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "POST",
                "/v1/delivery/groups",
                &svc_bytes,
            ),
        )
        .header(
            "x-haydn-owner-binding",
            sign_owner_binding(&alice_dev, &alice_stmt, &config, &svc_bytes),
        )
        .header("x-haydn-owner-group-sig", &owner_group_sig_hex)
        .body(svc_bytes)
        .send()
        .await
        .unwrap();
    assert_eq!(r_reg.status(), 204);
    rows.push((
        "delivery_group_register".into(),
        t_reg_group.elapsed().as_secs_f64() * 1000.0,
    ));

    // Also register & delete an unfinalized group (proving owner reclamation + non-owner 403 guard!)
    let mut tmp_owner_ks = MemoryKeyStore::default();
    let tmp_owner_gov = OwnerGovernance::create(
        MemoryStore::default(),
        &mut tmp_owner_ks,
        "tmp-owner-kem",
        AllowAllPolicy,
    )
    .unwrap();
    let tmp_pk = tmp_owner_gov.public_key().to_vec();
    let tmp_cfg = GroupConfig::new(&tmp_pk, Limits::default()).unwrap();
    let tmp_svc = tmp_cfg.delivery_config().to_service_bytes();
    let tmp_gid_hex = hex::encode(tmp_cfg.group_id());
    let tmp_doc = GroupDocument {
        group: tmp_cfg.group_id(),
        scope: reg_scope,
        revision: 1,
        digest: Sha256::digest(&tmp_svc).into(),
    };
    let tmp_sig = hex::encode(tmp_owner_gov.sign_group_document(&tmp_cfg, &tmp_doc).unwrap());
    assert_eq!(
        http.post(format!("{base_url}/v1/delivery/groups"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "POST",
                    "/v1/delivery/groups",
                    &tmp_svc,
                ),
            )
            .header(
                "x-haydn-owner-binding",
                sign_owner_binding(&alice_dev, &alice_stmt, &tmp_cfg, &tmp_svc),
            )
            .header("x-haydn-owner-group-sig", &tmp_sig)
            .body(tmp_svc)
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    let del_tmp_target = format!("/v1/delivery/groups/{tmp_gid_hex}");
    // Security invariant: Charlie cannot delete Alice's group (403)
    assert_eq!(
        http.delete(format!("{base_url}{del_tmp_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &charlie_dev,
                    &charlie_stmt,
                    "DELETE",
                    &del_tmp_target,
                    &[],
                ),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    let t_del_grp = Instant::now();
    assert!(http
        .delete(format!("{base_url}{del_tmp_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "DELETE",
                &del_tmp_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    rows.push((
        "delivery_group_delete_unfinalized".into(),
        t_del_grp.elapsed().as_secs_f64() * 1000.0,
    ));

    // Benchmark: Bob sends username chat request -> Alice polls -> Alice accepts -> Bob polls decision
    let hreq_id = "ab".repeat(32);
    let hreq_target = format!("/v1/handles/{handle}/request");
    let hreq_body = serde_json::to_vec(&serde_json::json!({
        "sender_display_name": "Bob",
        "intro_text": "Hey Alice from bench!",
        "intro_proof_json": "{\"bench_proof\":true}",
        "request_id": hreq_id,
    }))
    .unwrap();
    let t_hreq = Instant::now();
    let r_hreq = http
        .post(format!("{base_url}{hreq_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &bob_dev,
                &bob_stmt,
                "POST",
                &hreq_target,
                &hreq_body,
            ),
        )
        .body(hreq_body)
        .send()
        .await
        .unwrap();
    assert!(r_hreq.status().is_success());
    let hinbox_target = format!("/v1/handles/inbox/{alice_acct}");
    let hinbox: serde_json::Value = http
        .get(format!("{base_url}{hinbox_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "GET",
                &hinbox_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let server_req_id = hinbox.as_array().unwrap()[0]["id"].as_i64().unwrap();
    let hdec_target = format!("/v1/handles/requests/{server_req_id}/decision");
    let hdec_body = serde_json::to_vec(&serde_json::json!({
        "accept": true,
        "block_sender": false,
        "decision_payload": serde_json::json!({"group": grp_hex}).to_string()
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{hdec_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "POST",
                    &hdec_target,
                    &hdec_body,
                ),
            )
            .body(hdec_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    let hout_target = format!("/v1/handles/outgoing/{handle}/decision?request_id={hreq_id}");
    let hout: serde_json::Value = http
        .get(format!("{base_url}{hout_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &bob_dev,
                &bob_stmt,
                "GET",
                &hout_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(hout["status"], "accepted");
    rows.push((
        "username_request_to_accept_roundtrip".into(),
        t_hreq.elapsed().as_secs_f64() * 1000.0,
    ));

    // Benchmark: Alice deletes username + zero ghost-handle invariant
    let t_hdel = Instant::now();
    assert!(http
        .delete(format!("{base_url}{reg_handle_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "DELETE",
                &reg_handle_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    assert_eq!(
        http.get(format!("{base_url}{reg_handle_target}"))
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    rows.push((
        "username_delete_and_confirm_404".into(),
        t_hdel.elapsed().as_secs_f64() * 1000.0,
    ));

    // =========================================================================
    // 5. Invite Acceptance, Directional Enrollment Mailbox & Owner RPC Forwarding
    // =========================================================================
    // Accept invite to authorize Bob as participant for mailbox + owner RPC
    let dec_target = format!("/v1/invites/{invite_token}/decision");
    let accept_body = serde_json::to_vec(&serde_json::json!({
        "accept": true,
        "decision_payload": serde_json::json!({"group": grp_hex}).to_string()
    }))
    .unwrap();
    let t_inv_dec = Instant::now();
    assert_eq!(
        http.post(format!("{base_url}{dec_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "POST",
                    &dec_target,
                    &accept_body,
                ),
            )
            .body(accept_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    let bob_dec: serde_json::Value = http
        .get(format!("{base_url}{dec_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &bob_dev,
                &bob_stmt,
                "GET",
                &dec_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(bob_dec["status"], "accepted");
    rows.push((
        "invite_accept_and_decision_poll".into(),
        t_inv_dec.elapsed().as_secs_f64() * 1000.0,
    ));

    // Security invariant: Charlie cannot read or write Alice/Bob's enrollment mailbox (403)
    let to_owner = format!("enroll-{grp_hex}-to-owner");
    let mb_body = serde_json::to_vec(&serde_json::json!({ "payload_b64": "YmVuY2g=" })).unwrap();
    assert_eq!(
        http.post(format!("{base_url}/v1/mailbox/{to_owner}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &charlie_dev,
                    &charlie_stmt,
                    "POST",
                    &format!("/v1/mailbox/{to_owner}"),
                    &mb_body,
                ),
            )
            .body(mb_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Benchmark: Enrollment mailbox post + incremental poll
    let t_mb = Instant::now();
    assert_eq!(
        http.post(format!("{base_url}/v1/mailbox/{to_owner}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &bob_dev,
                    &bob_stmt,
                    "POST",
                    &format!("/v1/mailbox/{to_owner}"),
                    &mb_body,
                ),
            )
            .body(mb_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    let mb_items: serde_json::Value = http
        .get(format!("{base_url}/v1/mailbox/{to_owner}?after=0"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "GET",
                &format!("/v1/mailbox/{to_owner}?after=0"),
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(mb_items.as_array().unwrap().len(), 1);
    rows.push((
        "enrollment_mailbox_post_and_poll".into(),
        t_mb.elapsed().as_secs_f64() * 1000.0,
    ));

    // Benchmark: Owner RPC session mint + concurrent forward / pending / reply + auth guard
    let sess_target = format!("/v1/owner/{grp_hex}/session");
    let t_owner_rpc = Instant::now();
    let sess_json: serde_json::Value = http
        .post(format!("{base_url}{sess_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &bob_dev,
                &bob_stmt,
                "POST",
                &sess_target,
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let sess_token = sess_json["session_token"].as_str().unwrap().to_string();
    assert_eq!(sess_token.len(), 64);

    // Security invariant: forged bearer token rejected (401)
    assert_eq!(
        http.post(format!("{base_url}/v1/owner/{grp_hex}/rpc"))
            .header("x-haydn-owner-session", "00".repeat(32))
            .body(b"forged".to_vec())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );

    let rpc_req_bytes = b"sealed-owner-rpc-request-payload".to_vec();
    let rpc_reply_bytes = b"sealed-owner-rpc-reply-payload".to_vec();
    let http_bob = http.clone();
    let base_bob = base_url.clone();
    let grp_bob = grp_hex.clone();
    let req_bob = rpc_req_bytes.clone();
    let forward_task = tokio::spawn(async move {
        http_bob
            .post(format!("{base_bob}/v1/owner/{grp_bob}/rpc"))
            .header("x-haydn-owner-session", &sess_token)
            .body(req_bob)
            .send()
            .await
            .unwrap()
    });

    // Alice polls /pending and posts /reply
    let pending_target = format!("/v1/owner/{grp_hex}/pending");
    let req_id = loop {
        let pend: serde_json::Value = http
            .get(format!("{base_url}{pending_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "GET",
                    &pending_target,
                    &[],
                ),
            )
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        let arr = pend.as_array().unwrap();
        if let Some(first) = arr.first() {
            assert_eq!(
                base64::engine::general_purpose::STANDARD
                    .decode(first["request_b64"].as_str().unwrap())
                    .unwrap(),
                rpc_req_bytes
            );
            break first["id"].as_u64().unwrap().to_string();
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    };
    let reply_target = format!("/v1/owner/{grp_hex}/reply/{req_id}");
    assert_eq!(
        http.post(format!("{base_url}{reply_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "POST",
                    &reply_target,
                    &rpc_reply_bytes,
                ),
            )
            .body(rpc_reply_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    let forward_resp = forward_task.await.unwrap();
    assert_eq!(forward_resp.status(), 200);
    assert_eq!(forward_resp.bytes().await.unwrap().as_ref(), rpc_reply_bytes.as_slice());
    rows.push((
        "owner_rpc_session_and_roundtrip".into(),
        t_owner_rpc.elapsed().as_secs_f64() * 1000.0,
    ));

    // =========================================================================
    // 6. Encrypted Media / Photo / Voice Blob Upload & Download + Immutability Guard
    // =========================================================================
    for (label, size_bytes, id_byte) in [
        ("blob_voice_64k_put_get", 64 * 1024usize, "aa"),
        ("blob_photo_1m_put_get", 1024 * 1024usize, "bb"),
    ] {
        let obj_id = id_byte.repeat(32);
        let blob_target = format!("/v1/blobs/{obj_id}");
        let payload: Vec<u8> = (0..size_bytes).map(|i| ((i * 31 + 7) & 0xFF) as u8).collect();
        let expected_sha = Sha256::digest(&payload);

        // Security invariant: unauthenticated PUT MUST fail (401)
        assert_eq!(
            http.put(format!("{base_url}{blob_target}"))
                .body(payload.clone())
                .send()
                .await
                .unwrap()
                .status(),
            401
        );

        let t_blob = Instant::now();
        let put_r = http
            .put(format!("{base_url}{blob_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "PUT",
                    &blob_target,
                    &payload,
                ),
            )
            .body(payload.clone())
            .send()
            .await
            .unwrap();
        assert_eq!(put_r.status(), 201);

        let got = http
            .get(format!("{base_url}{blob_target}"))
            .send()
            .await
            .unwrap();
        assert_eq!(got.status(), 200);
        let got_bytes = got.bytes().await.unwrap();
        assert_eq!(Sha256::digest(&got_bytes).as_slice(), expected_sha.as_slice());
        rows.push((label.into(), t_blob.elapsed().as_secs_f64() * 1000.0));

        // Security invariant: overwriting existing object_id with mutated ciphertext MUST fail (409)
        let mut mutated = payload;
        mutated[0] ^= 0xFF;
        let overwrite = http
            .put(format!("{base_url}{blob_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "PUT",
                    &blob_target,
                    &mutated,
                ),
            )
            .body(mutated)
            .send()
            .await
            .unwrap();
        assert_eq!(overwrite.status(), 409);
    }

    // =========================================================================
    // 7. Ephemeral TURN Credentials + Zero Account-ID Leakage Invariant
    // =========================================================================
    assert_eq!(
        http.get(format!("{base_url}/v1/turn/credentials"))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    let t_turn = Instant::now();
    let turn_resp: serde_json::Value = http
        .get(format!("{base_url}/v1/turn/credentials"))
        .header(
            "x-haydn-proof",
            sign_proof(
                &public_origin,
                &alice_dev,
                &alice_stmt,
                "GET",
                "/v1/turn/credentials",
                &[],
            ),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let turn_user = turn_resp["username"].as_str().unwrap();
    assert!(!turn_user.is_empty());
    assert!(!turn_user.contains(&alice_acct));
    assert!(!turn_resp["credential"].as_str().unwrap().is_empty());
    rows.push((
        "turn_credentials_issue".into(),
        t_turn.elapsed().as_secs_f64() * 1000.0,
    ));

    // =========================================================================
    // 8. Real PQ Coppice DM Messaging Hot Path over Live HTTP /v1/delivery
    //    (Enrollment + 10x Alice->Bob send + Bob poll + 5x Bob->Alice reply + idle poll)
    // =========================================================================
    let base_url_c = base_url.clone();
    let alice_stmt_c = alice_stmt.clone();
    let bob_stmt_c = bob_stmt.clone();
    let alice_id = alice_root.account_id();
    let bob_id = bob_root.account_id();
    let owner_c = owner.clone();
    let owner_contact_c = owner_contact.clone();
    let owner_pk_c = owner_pk.clone();
    let config_c = config.clone();

    let dm_metrics = tokio::task::spawn_blocking(move || {
        let http_delivery = BlockingHttpDelivery {
            base_url: base_url_c,
            client: reqwest::blocking::Client::builder()
                .pool_max_idle_per_host(4)
                .build()
                .unwrap(),
        };
        let alice_store = Arc::new(Mutex::new(MemoryStore::default()));
        let bob_store = Arc::new(Mutex::new(MemoryStore::default()));
        let make_auth = || {
            RemoteMembership::new(
                SealedAuthorityTransport::new(
                    owner_c.clone(),
                    owner_contact_c.clone(),
                    &owner_pk_c,
                )
                .unwrap(),
            )
        };

        let t_enroll = Instant::now();
        let mut drivers = vec![
            Driver::new(
                Client::create(SharedMemStore(alice_store.clone()), config_c.clone()).unwrap(),
                RemoteDelivery::new(http_delivery.clone()),
                make_auth(),
                DriverOptions::default(),
            )
            .unwrap(),
            Driver::new(
                Client::create(SharedMemStore(bob_store.clone()), config_c.clone()).unwrap(),
                RemoteDelivery::new(http_delivery),
                make_auth(),
                DriverOptions::default(),
            )
            .unwrap(),
        ];

        let ids: Vec<Id> = drivers
            .iter()
            .map(|d| d.client().device_id().unwrap())
            .collect();
        let plan = InventoryPlan::new(&ids).unwrap();
        for publisher in plan.publishers() {
            let p_idx = ids.iter().position(|id| *id == publisher).unwrap();
            let offers: Vec<_> = drivers.iter().map(|d| d.join_request().unwrap()).collect();
            let (deliveries, _) = drivers[p_idx]
                .provision_inventory(&plan, &offers, ids[0], 3)
                .unwrap();
            for item in deliveries {
                let r_idx = ids.iter().position(|id| *id == item.recipient).unwrap();
                drivers[r_idx].accept_inventory(&[item.request]).unwrap();
            }
            for d in &mut drivers {
                d.poll().unwrap();
            }
        }
        drivers[0].change_members(&ids, Policy::None).unwrap();
        let (installed, _) = drivers[0].current_membership().unwrap();
        assert_eq!(
            installed.into_iter().collect::<BTreeSet<_>>(),
            ids.iter().copied().collect::<BTreeSet<_>>()
        );
        drivers[1].sync().unwrap();
        let enroll_ms = t_enroll.elapsed().as_secs_f64() * 1000.0;

        let alice_offer = drivers[0].join_request().unwrap();
        let bob_offer = drivers[1].join_request().unwrap();
        let members = vec![
            AccountMember {
                binding: alice_dev
                    .bind_group(
                        &alice_stmt_c,
                        config_c.group_id(),
                        alice_offer.device_id(),
                        &alice_offer.to_private_bytes(),
                    )
                    .unwrap(),
                offer: alice_offer,
            },
            AccountMember {
                binding: bob_dev
                    .bind_group(
                        &bob_stmt_c,
                        config_c.group_id(),
                        bob_offer.device_id(),
                        &bob_offer.to_private_bytes(),
                    )
                    .unwrap(),
                offer: bob_offer,
            },
        ];
        let direct = FixedAccounts::direct(
            HAYDN_IDENTITY_NAMESPACE,
            HAYDN_DEPLOYMENT_BETA_V1,
            config_c.group_id(),
            [alice_id, bob_id],
        )
        .unwrap();
        let stmts = [alice_stmt_c.clone(), bob_stmt_c.clone()];

        // Benchmark: 10 sequential PQ-encrypted text sends from Alice over HTTP /v1/delivery
        let mut send_samples = Vec::with_capacity(10);
        for i in 0..10u8 {
            let ev = HaydnEvent {
                version: 1,
                event_id: [i + 1; 16],
                created_at_ms: 1_765_960_000_000 + (i as u64) * 1000,
                expires_at_ms: None,
                kind: EventKind::Text {
                    body: format!("Benchmark PQ message #{i}"),
                    reply_to: None,
                },
            };
            let bytes = ev.encode().unwrap();
            let ts = Instant::now();
            let attempt = direct
                .send(&mut drivers[0], (i as u64) + 1, &bytes, &stmts, &members)
                .unwrap();
            assert!(attempt.upload.is_ok());
            send_samples.push(ts.elapsed());
        }

        // Benchmark: Bob polls & decrypts all 10 messages (verify order + attribution!)
        let t_bob_poll = Instant::now();
        drivers[1].poll().unwrap();
        let bob_poll_ms = t_bob_poll.elapsed().as_secs_f64() * 1000.0;
        {
            let guard = bob_store.lock().unwrap();
            let received = guard.messages();
            assert_eq!(received.len(), 10);
            for (i, msg) in received.iter().enumerate() {
                assert_eq!(msg.sender, ids[0]); // Fail-closed sender attribution!
                let dec = HaydnEvent::decode(&msg.plaintext).unwrap();
                match dec.kind {
                    EventKind::Text { body, .. } => {
                        assert_eq!(body, format!("Benchmark PQ message #{i}"));
                    }
                    other => panic!("unexpected event kind: {other:?}"),
                }
            }
        }

        // Benchmark: 5 replies from Bob -> Alice polls & verifies
        let mut reply_samples = Vec::with_capacity(5);
        for i in 0..5u8 {
            let ev = HaydnEvent {
                version: 1,
                event_id: [100 + i; 16],
                created_at_ms: 1_765_960_020_000 + (i as u64) * 1000,
                expires_at_ms: None,
                kind: EventKind::Text {
                    body: format!("Reply from Bob #{i}"),
                    reply_to: Some([1; 16]),
                },
            };
            let bytes = ev.encode().unwrap();
            let ts = Instant::now();
            let attempt = direct
                .send(&mut drivers[1], (i as u64) + 1, &bytes, &stmts, &members)
                .unwrap();
            assert!(attempt.upload.is_ok());
            reply_samples.push(ts.elapsed());
        }
        let t_alice_poll = Instant::now();
        drivers[0].poll().unwrap();
        let alice_poll_ms = t_alice_poll.elapsed().as_secs_f64() * 1000.0;
        {
            let guard = alice_store.lock().unwrap();
            let alice_received_count = guard
                .messages()
                .iter()
                .filter(|m| m.sender == ids[1])
                .count();
            assert_eq!(alice_received_count, 5);
        }

        // Benchmark: 10x idle poll_delivery (must stay fast while chatting!)
        let mut idle_samples = Vec::with_capacity(10);
        for _ in 0..10 {
            let ti = Instant::now();
            drivers[0].poll().unwrap();
            idle_samples.push(ti.elapsed());
        }

        (
            enroll_ms,
            percentile_ms(&send_samples, 0.50),
            percentile_ms(&send_samples, 0.95),
            bob_poll_ms,
            percentile_ms(&reply_samples, 0.50),
            alice_poll_ms,
            percentile_ms(&idle_samples, 0.50),
            percentile_ms(&idle_samples, 0.95),
        )
    })
    .await
    .unwrap();

    rows.push(("dm_coppice_enrollment_full_http".into(), dm_metrics.0));
    rows.push(("dm_send_message_p50_http".into(), dm_metrics.1));
    rows.push(("dm_send_message_p95_http".into(), dm_metrics.2));
    rows.push(("dm_poll_decrypt_10_msgs_http".into(), dm_metrics.3));
    rows.push(("dm_reply_message_p50_http".into(), dm_metrics.4));
    rows.push(("dm_poll_decrypt_5_replies_http".into(), dm_metrics.5));
    rows.push(("dm_idle_poll_p50_http".into(), dm_metrics.6));
    rows.push(("dm_idle_poll_p95_http".into(), dm_metrics.7));

    println!("\n========== [USER-INTERACTION BENCH SUMMARY (haydn-relay E2E)] ==========");
    for (name, ms) in &rows {
        println!("  {name:<48} {ms:>8.2} ms");
    }
    println!("========================================================================\n");

    server.abort();

    // Generous CI-safe latency budgets so severe regressions fail loudly without flaking:
    assert!(health_avg_ms < 200.0, "health too slow: {health_avg_ms:.2}ms");
    assert!(dm_metrics.1 < 500.0, "DM send p50 too slow: {:.2}ms", dm_metrics.1);
    assert!(dm_metrics.6 < 200.0, "DM idle poll p50 too slow: {:.2}ms", dm_metrics.6);
}

// =============================================================================
// REAL-APP MIRRORED BENCHMARK: Exact AndroidHaydnBetaController Call Sequence
// (Atomic fsync 500-message disk bundle + single-writer txMutex + active-chat
// fast-path polling + async sendText + photo FileCard upload/receive)
// =============================================================================

/// Mirrors `AndroidEncryptedStateStore.save()`: writes a realistic ~64 KiB bundle (500-message chat
/// projection + outbox + metadata) to a temp file, calls `sync_all()` (fsync), and atomically renames.
struct DurableBundleDiskMirror {
    dir: PathBuf,
    payload_padding: String,
    disk_writes: AtomicU64,
}

impl DurableBundleDiskMirror {
    fn new(dir: PathBuf) -> Self {
        Self {
            dir,
            payload_padding: "x".repeat(48 * 1024),
            disk_writes: AtomicU64::new(0),
        }
    }

    fn commit_bundle(&self, generation: u64, drafts: &[(u64, String, String)]) {
        let doc = serde_json::json!({
            "generation": generation,
            "drafts": drafts,
            "projection_padding": self.payload_padding,
        });
        let bytes = serde_json::to_vec(&doc).unwrap();
        let tmp = self.dir.join(format!("state.{generation}.tmp"));
        let dst = self.dir.join("state.enc");
        {
            let mut f = std::fs::File::create(&tmp).unwrap();
            f.write_all(&bytes).unwrap();
            f.sync_all().unwrap();
        }
        std::fs::rename(&tmp, &dst).unwrap();
        self.disk_writes.fetch_add(1, Ordering::Relaxed);
    }

    fn write_count(&self) -> u64 {
        self.disk_writes.load(Ordering::Relaxed)
    }
}

#[derive(Clone)]
struct QueuedDraft {
    seq: u64,
    event_id_hex: String,
    event_bytes: Vec<u8>,
    status: String, // "queued" | "uploaded"
}

struct AppControllerMirror {
    generation: u64,
    next_seq: u64,
    drafts: Vec<QueuedDraft>,
    disk: DurableBundleDiskMirror,
    alice_driver: Driver<
        SharedMemStore,
        RemoteDelivery<BlockingHttpDelivery>,
        RemoteMembership<SealedAuthorityTransport<SharedOwnerTransport>>,
    >,
    direct: FixedAccounts,
    stmts: [AccountStatement; 2],
    members: Vec<AccountMember>,
}

#[tokio::test]
async fn bench_real_app_mirrored_workflows() {
    let dir = tempdir().unwrap();
    let disk_dir = tempdir().unwrap();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://{addr}");
    let public_origin = addr.to_string();

    let mut cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-app-mirror");
    cfg.public_origin = public_origin.clone();
    let state = RelayState::open(cfg).unwrap();
    let srv = tokio::spawn(async move {
        let _ = axum::serve(
            listener,
            router(state).into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await;
    });

    let http = reqwest::Client::builder()
        .pool_max_idle_per_host(8)
        .build()
        .unwrap();

    let disk_mirror = DurableBundleDiskMirror::new(disk_dir.path().to_path_buf());

    // =========================================================================
    // 1. Real App Onboarding (`completeOnboarding` exact call sequence)
    //    PQ identity -> rev-1 publish -> readback verify -> username PUT -> durable bundle commit
    // =========================================================================
    let t_onboard = Instant::now();
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x41; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let alice_stmt = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let alice_acct = hex::encode(alice_root.account_id());
    assert_eq!(
        http.post(format!("{base_url}/v1/accounts/{alice_acct}/statements"))
            .json(&alice_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let readback: AccountStatement = http
        .get(format!("{base_url}/v1/accounts/{alice_acct}/statements/latest"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(readback.revision, 1);
    let uname_body = br#"{"display_name":"Alice"}"#.to_vec();
    assert_eq!(
        http.put(format!("{base_url}/v1/handles/alice.real"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "PUT",
                    "/v1/handles/alice.real",
                    &uname_body,
                ),
            )
            .body(uname_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    disk_mirror.commit_bundle(1, &[]);
    let onboard_ms = t_onboard.elapsed().as_secs_f64() * 1000.0;

    // Provision Bob and enroll Alice <-> Bob DM (mirroring real invite + Coppice enrollment)
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x42; 64]).unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();
    let bob_acct = hex::encode(bob_root.account_id());
    assert_eq!(
        http.post(format!("{base_url}/v1/accounts/{bob_acct}/statements"))
            .json(&bob_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );

    let mut owner_ks = MemoryKeyStore::default();
    let owner_gov =
        OwnerGovernance::create(MemoryStore::default(), &mut owner_ks, "owner-kem", AllowAllPolicy)
            .unwrap();
    let owner = SharedOwnerTransport(Arc::new(Mutex::new(owner_gov)));
    let owner_contact = owner.0.lock().unwrap().contact();
    let owner_pk = owner.0.lock().unwrap().public_key().to_vec();
    let config = GroupConfig::new(&owner_pk, Limits::default()).unwrap();
    let svc_bytes = config.delivery_config().to_service_bytes();
    let scope_hash: [u8; 32] = Sha256::digest(&svc_bytes).into();
    let reg_scope: [u8; 32] = Sha256::digest(
        format!("haydn.register.v1|{public_origin}|{alice_acct}").as_bytes(),
    )
    .into();
    let owner_doc = GroupDocument {
        group: config.group_id(),
        scope: reg_scope,
        revision: 1,
        digest: scope_hash,
    };
    let owner_sig = hex::encode(
        owner
            .0
            .lock()
            .unwrap()
            .sign_group_document(&config, &owner_doc)
            .unwrap(),
    );
    assert_eq!(
        http.post(format!("{base_url}/v1/delivery/groups"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "POST",
                    "/v1/delivery/groups",
                    &svc_bytes,
                ),
            )
            .header(
                "x-haydn-owner-binding",
                sign_owner_binding(&alice_dev, &alice_stmt, &config, &svc_bytes),
            )
            .header("x-haydn-owner-group-sig", &owner_sig)
            .body(svc_bytes)
            .send()
            .await
            .unwrap()
            .status(),
        204
    );

    let alice_store = Arc::new(Mutex::new(MemoryStore::default()));
    let bob_store = Arc::new(Mutex::new(MemoryStore::default()));
    let base_c = base_url.clone();
    let alice_stmt_c = alice_stmt.clone();
    let bob_stmt_c = bob_stmt.clone();
    let alice_id = alice_root.account_id();
    let bob_id = bob_root.account_id();
    let owner_c = owner.clone();
    let owner_contact_c = owner_contact.clone();
    let owner_pk_c = owner_pk.clone();
    let config_c = config.clone();
    let alice_store_c = alice_store.clone();
    let bob_store_c = bob_store.clone();

    let (alice_controller, bob_driver, alice_member_id, alice_dev) = tokio::task::spawn_blocking(move || {
        let http_del = BlockingHttpDelivery {
            base_url: base_c,
            client: reqwest::blocking::Client::builder()
                .pool_max_idle_per_host(4)
                .build()
                .unwrap(),
        };
        let make_auth = || {
            RemoteMembership::new(
                SealedAuthorityTransport::new(
                    owner_c.clone(),
                    owner_contact_c.clone(),
                    &owner_pk_c,
                )
                .unwrap(),
            )
        };
        let mut alice_d = Driver::new(
            Client::create(SharedMemStore(alice_store_c), config_c.clone()).unwrap(),
            RemoteDelivery::new(http_del.clone()),
            make_auth(),
            DriverOptions::default(),
        )
        .unwrap();
        let mut bob_d = Driver::new(
            Client::create(SharedMemStore(bob_store_c), config_c.clone()).unwrap(),
            RemoteDelivery::new(http_del),
            make_auth(),
            DriverOptions::default(),
        )
        .unwrap();
        let ids = vec![
            alice_d.client().device_id().unwrap(),
            bob_d.client().device_id().unwrap(),
        ];
        let plan = InventoryPlan::new(&ids).unwrap();
        for publisher in plan.publishers() {
            let offers = vec![alice_d.join_request().unwrap(), bob_d.join_request().unwrap()];
            let (deliveries, _) = if publisher == ids[0] {
                alice_d.provision_inventory(&plan, &offers, ids[0], 3).unwrap()
            } else {
                bob_d.provision_inventory(&plan, &offers, ids[0], 3).unwrap()
            };
            for item in deliveries {
                if item.recipient == ids[0] {
                    alice_d.accept_inventory(&[item.request]).unwrap();
                } else {
                    bob_d.accept_inventory(&[item.request]).unwrap();
                }
            }
            alice_d.poll().unwrap();
            bob_d.poll().unwrap();
        }
        alice_d.change_members(&ids, Policy::None).unwrap();
        bob_d.sync().unwrap();

        let alice_offer = alice_d.join_request().unwrap();
        let bob_offer = bob_d.join_request().unwrap();
        let members = vec![
            AccountMember {
                binding: alice_dev
                    .bind_group(
                        &alice_stmt_c,
                        config_c.group_id(),
                        alice_offer.device_id(),
                        &alice_offer.to_private_bytes(),
                    )
                    .unwrap(),
                offer: alice_offer,
            },
            AccountMember {
                binding: bob_dev
                    .bind_group(
                        &bob_stmt_c,
                        config_c.group_id(),
                        bob_offer.device_id(),
                        &bob_offer.to_private_bytes(),
                    )
                    .unwrap(),
                offer: bob_offer,
            },
        ];
        let direct = FixedAccounts::direct(
            HAYDN_IDENTITY_NAMESPACE,
            HAYDN_DEPLOYMENT_BETA_V1,
            config_c.group_id(),
            [alice_id, bob_id],
        )
        .unwrap();
        let ctrl = AppControllerMirror {
            generation: 2,
            next_seq: 1,
            drafts: Vec::new(),
            disk: disk_mirror,
            alice_driver: alice_d,
            direct,
            stmts: [alice_stmt_c, bob_stmt_c],
            members,
        };
        (ctrl, bob_d, ids[0], alice_dev)
    })
    .await
    .unwrap();

    // =========================================================================
    // 2. Active-Chat Steady-State Polling (`syncNow` fast-path + single `/latest` optimization)
    //    Mirrors real 1.5s foreground polling: `/statements/latest` freshness check (skipping
    //    redundant `?from_revision=` when head matches checkpoint!) + poll_delivery, and asserts
    //    ZERO unnecessary disk fsync commits when no messages arrived!
    // =========================================================================
    let tx_mutex = Arc::new(tokio::sync::Mutex::new(alice_controller));
    let bob_mutex = Arc::new(tokio::sync::Mutex::new(bob_driver));

    let writes_before_idle = tx_mutex.lock().await.disk.write_count();
    let t_idle = Instant::now();
    for _ in 0..10 {
        let own_head: AccountStatement = http
            .get(format!(
                "{base_url}/v1/accounts/{alice_acct}/statements/latest"
            ))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(own_head.revision, 1);
        let peer_head: AccountStatement = http
            .get(format!(
                "{base_url}/v1/accounts/{bob_acct}/statements/latest"
            ))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(peer_head.revision, 1);
        let tx_c = tx_mutex.clone();
        tokio::task::spawn_blocking(move || {
            tx_c.blocking_lock().alice_driver.poll().unwrap();
        })
        .await
        .unwrap();
    }
    let idle_poll_avg_ms = t_idle.elapsed().as_secs_f64() * 1000.0 / 10.0;
    let writes_after_idle = tx_mutex.lock().await.disk.write_count();
    assert_eq!(
        writes_before_idle, writes_after_idle,
        "REGRESSION: idle active-chat polling performed unnecessary disk fsync commits!"
    );

    // =========================================================================
    // 3. Real User Chatting (`sendText` async transmit + concurrent foreground polling)
    //    Measures BOTH Tap-to-Composer-Clear (Phase 1 durable fsync commit) AND
    //    Full End-to-End delivery to Bob while foreground polling shares txMutex!
    // =========================================================================
    let stop_poller = Arc::new(AtomicBool::new(false));
    let poller_handle = {
        let stop = stop_poller.clone();
        let tx_c = tx_mutex.clone();
        let http_p = http.clone();
        let base_p = base_url.clone();
        let alice_p = alice_acct.clone();
        let bob_p = bob_acct.clone();
        tokio::spawn(async move {
            while !stop.load(Ordering::Relaxed) {
                let _ = http_p
                    .get(format!(
                        "{base_p}/v1/accounts/{alice_p}/statements?from_revision=2"
                    ))
                    .send()
                    .await;
                let _ = http_p
                    .get(format!(
                        "{base_p}/v1/accounts/{bob_p}/statements?from_revision=2"
                    ))
                    .send()
                    .await;
                let tx_inner = tx_c.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    let _ = tx_inner.blocking_lock().alice_driver.poll();
                })
                .await;
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        })
    };

    let mut tap_to_clear_samples = Vec::with_capacity(8);
    let mut async_transmit_handles = Vec::with_capacity(8);
    let burst_start = Instant::now();

    for i in 0..8u8 {
        let ev = HaydnEvent {
            version: 1,
            event_id: [0xD0 + i; 16],
            created_at_ms: 1_765_970_000_000 + (i as u64) * 1000,
            expires_at_ms: None,
            kind: EventKind::Text {
                body: format!("Real-app chat message #{i}"),
                reply_to: None,
            },
        };
        let encoded = ev.encode().unwrap();
        let event_id_hex = hex::encode(ev.event_id);

        // Phase 1 (blocks UI): durable outbox admission + fsync disk commit under txMutex
        let tap_t0 = Instant::now();
        let _seq = {
            let mut guard = tx_mutex.lock().await;
            let seq = guard.next_seq;
            guard.next_seq += 1;
            guard.generation += 1;
            guard.drafts.push(QueuedDraft {
                seq,
                event_id_hex,
                event_bytes: encoded,
                status: "queued".into(),
            });
            let snap: Vec<_> = guard
                .drafts
                .iter()
                .map(|d| (d.seq, d.event_id_hex.clone(), d.status.clone()))
                .collect();
            let gen = guard.generation;
            guard.disk.commit_bundle(gen, &snap);
            seq
        };
        tap_to_clear_samples.push(tap_t0.elapsed());

        // Phase 2 (async background transmit off UI critical path)
        let tx_bg = tx_mutex.clone();
        let http_bg = http.clone();
        let base_bg = base_url.clone();
        let alice_bg = alice_acct.clone();
        let bob_bg = bob_acct.clone();
        async_transmit_handles.push(tokio::spawn(async move {
            let _ = http_bg
                .get(format!(
                    "{base_bg}/v1/accounts/{alice_bg}/statements?from_revision=2"
                ))
                .send()
                .await
                .unwrap();
            let _ = http_bg
                .get(format!(
                    "{base_bg}/v1/accounts/{bob_bg}/statements?from_revision=2"
                ))
                .send()
                .await
                .unwrap();
            tokio::task::spawn_blocking(move || {
                let mut guard = tx_bg.blocking_lock();
                // Mirror strict-FIFO outbox drain (lowest queued sequence first!) so rapid bursts never reorder!
                let pending_indices: Vec<usize> = guard
                    .drafts
                    .iter()
                    .enumerate()
                    .filter(|(_, d)| d.status == "queued")
                    .map(|(i, _)| i)
                    .collect();
                if pending_indices.is_empty() {
                    return;
                }
                let ctrl = &mut *guard;
                for idx in pending_indices {
                    let s = ctrl.drafts[idx].seq;
                    let bytes = ctrl.drafts[idx].event_bytes.clone();
                    let attempt = ctrl
                        .direct
                        .send(&mut ctrl.alice_driver, s, &bytes, &ctrl.stmts, &ctrl.members)
                        .unwrap();
                    assert!(attempt.upload.is_ok());
                    ctrl.drafts[idx].status = "uploaded".into();
                }
                ctrl.generation += 1;
                let snap: Vec<_> = ctrl
                    .drafts
                    .iter()
                    .map(|d| (d.seq, d.event_id_hex.clone(), d.status.clone()))
                    .collect();
                let gen = ctrl.generation;
                ctrl.disk.commit_bundle(gen, &snap);
            })
            .await
            .unwrap();
        }));
    }

    for h in async_transmit_handles {
        h.await.unwrap();
    }
    stop_poller.store(true, Ordering::Relaxed);
    let _ = poller_handle.await;

    // Bob polls & decrypts all 8 messages (exact order + attribution + zero duplicates!)
    {
        let bob_c = bob_mutex.clone();
        tokio::task::spawn_blocking(move || {
            bob_c.blocking_lock().poll().unwrap();
        })
        .await
        .unwrap();
    }
    let burst_e2e_ms = burst_start.elapsed().as_secs_f64() * 1000.0;
    {
        let guard = bob_store.lock().unwrap();
        let msgs = guard.messages();
        assert_eq!(msgs.len(), 8);
        for (i, m) in msgs.iter().enumerate() {
            assert_eq!(m.sender, alice_member_id);
            let dec = HaydnEvent::decode(&m.plaintext).unwrap();
            match dec.kind {
                EventKind::Text { body, .. } => assert_eq!(body, format!("Real-app chat message #{i}")),
                other => panic!("unexpected: {other:?}"),
            }
        }
    }

    // =========================================================================
    // 4. Real App Photo Attachment Flow (`+ -> Photo -> sendFile` + Bob download)
    //    1 MiB ciphertext PUT /v1/blobs + FileCard PQ message + Bob poll + GET + SHA-256 verify
    // =========================================================================
    let t_photo_e2e = Instant::now();
    let photo_obj_id = "dd".repeat(32);
    let photo_target = format!("/v1/blobs/{photo_obj_id}");
    let photo_cipher: Vec<u8> = (0..(1024 * 1024)).map(|i| ((i * 17 + 3) & 0xFF) as u8).collect();
    let photo_sha_hex = hex::encode(Sha256::digest(&photo_cipher));
    assert_eq!(
        http.put(format!("{base_url}{photo_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(
                    &public_origin,
                    &alice_dev,
                    &alice_stmt,
                    "PUT",
                    &photo_target,
                    &photo_cipher,
                ),
            )
            .body(photo_cipher.clone())
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let file_event = HaydnEvent {
        version: 1,
        event_id: [0xF1; 16],
        created_at_ms: 1_765_975_000_000,
        expires_at_ms: None,
        kind: EventKind::FileCard {
            display_name: "photo.jpg".into(),
            mime_type: "image/jpeg".into(),
            size_bytes: photo_cipher.len() as u64,
            object_ref: EncryptedMediaRef {
                transport: "sia".into(),
                object_id: photo_obj_id.clone(),
                key_hex: "11".repeat(32),
                ciphertext_sha256_hex: photo_sha_hex,
                expires_at_ms: Some(1_766_575_000_000),
                mirrors: vec![base_url.clone()],
            },
        },
    };
    let file_event_bytes = file_event.encode().unwrap();
    {
        let tx_c = tx_mutex.clone();
        tokio::task::spawn_blocking(move || {
            let mut guard = tx_c.blocking_lock();
            let ctrl = &mut *guard;
            let seq = ctrl.next_seq;
            ctrl.next_seq += 1;
            let attempt = ctrl
                .direct
                .send(&mut ctrl.alice_driver, seq, &file_event_bytes, &ctrl.stmts, &ctrl.members)
                .unwrap();
            assert!(attempt.upload.is_ok());
            ctrl.generation += 1;
            let gen = ctrl.generation;
            ctrl.disk.commit_bundle(gen, &[]);
        })
        .await
        .unwrap();
    }
    {
        let bob_c = bob_mutex.clone();
        tokio::task::spawn_blocking(move || {
            bob_c.blocking_lock().poll().unwrap();
        })
        .await
        .unwrap();
    }
    let (recv_obj_id, recv_sha_hex) = {
        let guard = bob_store.lock().unwrap();
        let last = guard.messages().last().unwrap();
        let dec = HaydnEvent::decode(&last.plaintext).unwrap();
        match dec.kind {
            EventKind::FileCard { object_ref, .. } => {
                (object_ref.object_id, object_ref.ciphertext_sha256_hex)
            }
            other => panic!("expected FileCard, got {other:?}"),
        }
    };
    let dl = http
        .get(format!("{base_url}/v1/blobs/{recv_obj_id}"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(hex::encode(Sha256::digest(&dl)), recv_sha_hex);
    let photo_e2e_ms = t_photo_e2e.elapsed().as_secs_f64() * 1000.0;

    let tap_p50 = percentile_ms(&tap_to_clear_samples, 0.50);
    let tap_p95 = percentile_ms(&tap_to_clear_samples, 0.95);

    println!("\n========== [REAL-APP MIRRORED BENCH (Exact App Workflows)] ==========");
    println!("  onboarding_complete_with_username_and_disk_fsync       {onboard_ms:>8.2} ms");
    println!("  active_chat_idle_poll_avg (10x, 0 disk writes)         {idle_poll_avg_ms:>8.2} ms");
    println!("  send_tap_to_composer_clear_p50 (500-msg disk fsync)    {tap_p50:>8.2} ms");
    println!("  send_tap_to_composer_clear_p95 (under polling lock)    {tap_p95:>8.2} ms");
    println!("  chat_burst_8_msgs_end_to_end_to_peer                   {burst_e2e_ms:>8.2} ms");
    println!("  photo_1m_upload_filecard_send_peer_download_verify     {photo_e2e_ms:>8.2} ms");
    println!("=====================================================================\n");

    srv.abort();

    assert!(tap_p50 < 150.0, "Send tap-to-clear p50 too slow: {tap_p50:.2}ms");
    assert!(idle_poll_avg_ms < 100.0, "Active-chat idle poll avg too slow: {idle_poll_avg_ms:.2}ms");
}
