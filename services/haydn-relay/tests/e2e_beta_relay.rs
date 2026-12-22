//! End-to-end HTTP integration test for `services/haydn-relay`:
//! Proves two independent Coppice clients (Alice & Bob) execute the full Haydn Beta
//! onboarding, single-use invitation, signed account statement verification,
//! real PQ-encrypted DM messaging over HTTP `/v1/delivery`, encrypted media blob upload,
//! and full SQLite persistence across relay restart!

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
use haydn_core::event::{EventKind, HaydnEvent};
use haydn_relay::{origin_scoped_target, router, RelayConfig, RelayState};
use sha2::{Digest, Sha256};
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

const OP_NAME: &str = "haydn-test-op-1";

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

fn proof_hdr(
    dev: &DeviceIdentity,
    stmt: &AccountStatement,
    method: &str,
    target: &str,
    body: &[u8],
) -> String {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let scoped = origin_scoped_target(OP_NAME, target);
    let p = dev.request(stmt, method, &scoped, body, now).unwrap();
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&p).unwrap())
}

fn owner_binding_hdr(
    dev: &DeviceIdentity,
    stmt: &AccountStatement,
    config: &GroupConfig,
    svc_bytes: &[u8],
) -> String {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let scope_hash = Sha256::digest(svc_bytes);
    let dc = config.delivery_config();
    let b = dev
        .bind_owner(
            stmt,
            &OwnerAnchorContext {
                group: dc.group,
                owner_public_key: &dc.authority_key,
                scope: scope_hash.as_slice(),
                expires: now + 3600,
            },
        )
        .unwrap();
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&b).unwrap())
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

async fn spawn_relay(data_dir: std::path::PathBuf) -> (SocketAddr, tokio::task::JoinHandle<()>) {
    let state = RelayState::open(RelayConfig::beta(data_dir, "haydn-test-op-1")).unwrap();
    let app = router(state);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    (addr, handle)
}

#[tokio::test]
async fn e2e_beta_relay_invites_statements_pq_dm_and_restart_persistence() {
    let dir = tempfile::tempdir().unwrap();
    let (addr, server_task) = spawn_relay(dir.path().to_path_buf()).await;
    let base_url = format!("http://{addr}");
    let http = reqwest::Client::new();

    // 1. Health check
    let health: serde_json::Value = http
        .get(format!("{base_url}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(health["ok"], true);
    assert_eq!(health["deployment"], hex::encode(HAYDN_DEPLOYMENT_BETA_V1));

    // 2. Create real Falcon root identities & publish signed AccountStatements
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xA1; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xB2; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();

    let alice_stmt = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();

    let alice_acct_hex = hex::encode(alice_root.account_id());
    let bob_acct_hex = hex::encode(bob_root.account_id());

    let r1 = http
        .post(format!("{base_url}/v1/accounts/{alice_acct_hex}/statements"))
        .json(&alice_stmt)
        .send()
        .await
        .unwrap();
    assert_eq!(r1.status(), 201);

    let r2 = http
        .post(format!("{base_url}/v1/accounts/{bob_acct_hex}/statements"))
        .json(&bob_stmt)
        .send()
        .await
        .unwrap();
    assert_eq!(r2.status(), 201);

    // Fetch Bob's statement back & verify independently
    let fetched_bob: coppice_client::identity::AccountStatement = http
        .get(format!(
            "{base_url}/v1/accounts/{bob_acct_hex}/statements/latest"
        ))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    fetched_bob
        .verify(HAYDN_IDENTITY_NAMESPACE, &HAYDN_DEPLOYMENT_BETA_V1)
        .unwrap();

    // 3. Single-use NTRU-sealed invitation flow (Falcon RequestProof authenticated; zero plaintext intros!)
    let token = "11223344556677889900aabbccddeeff";
    let create_body = serde_json::to_vec(&serde_json::json!({
        "token": token,
        "creator_account": alice_acct_hex,
        "creator_display_name": "Alice",
        "creator_offer_json": "{\"slot\":0,\"offer\":\"opaque-ntru-offer-json\"}"
    }))
    .unwrap();
    // Unauthenticated invite creation MUST fail with 401 (Audit C-01)
    assert_eq!(
        http.post(format!("{base_url}/v1/invites"))
            .header("content-type", "application/json")
            .body(create_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    let create_inv = http
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/invites", &create_body),
        )
        .body(create_body)
        .send()
        .await
        .unwrap();
    assert_eq!(create_inv.status(), 201);

    // Static landing page GET does not consume and does NOT strip fragment via token-only haydn:// link!
    let html = http
        .get(format!("{base_url}/i/{token}"))
        .send()
        .await
        .unwrap()
        .text()
        .await
        .unwrap();
    assert!(html.contains("Chat with Alice"));
    assert!(!html.contains(&format!("haydn://invite/{token}")));

    let preview: serde_json::Value = http
        .get(format!("{base_url}/v1/invites/{token}"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(preview["status"], "available");
    assert!(preview.get("decision_payload").is_none());

    // Plaintext intro reservation MUST be rejected with 400 Bad Request (Audit R2-C01)!
    let reserve_target = format!("/v1/invites/{token}/reserve");
    let plain_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": bob_acct_hex,
        "joiner_display_name": "Bob",
        "intro_text": "Plaintext forbidden!",
        "sealed_intro_json": "{\"envelope\":\"ntru\"}"
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{reserve_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "POST", &reserve_target, &plain_body),
            )
            .body(plain_body)
            .send()
            .await
            .unwrap()
            .status(),
        400
    );

    // Bob atomically reserves the invite with NTRU-sealed intro + Falcon RequestProof
    let reserve_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": bob_acct_hex,
        "joiner_display_name": "Bob",
        "sealed_intro_json": "{\"sealed_envelope\":\"ntru-ciphertext-v1\"}"
    }))
    .unwrap();
    let reserve_ok = http
        .post(format!("{base_url}{reserve_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            proof_hdr(&bob_dev, &bob_stmt, "POST", &reserve_target, &reserve_body),
        )
        .body(reserve_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(reserve_ok.status(), 200);

    // Bob attempting to decide Alice's invite MUST be rejected with 403 Forbidden (Audit C-01)
    let dec_target = format!("/v1/invites/{token}/decision");
    let dec_body = br#"{"accept":true,"decision_payload":"spoof"}"#.to_vec();
    assert_eq!(
        http.post(format!("{base_url}{dec_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "POST", &dec_target, &dec_body),
            )
            .body(dec_body)
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Audit R7-H05: exact idempotent retry by same joiner + byte-identical sealed intro returns 200 OK;
    // any DIFFERENT intro or second account MUST still fail with 410 Gone (single-use enforced!)
    let reserve_idempotent = http
        .post(format!("{base_url}{reserve_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            proof_hdr(&bob_dev, &bob_stmt, "POST", &reserve_target, &reserve_body),
        )
        .body(reserve_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(reserve_idempotent.status(), 200);

    let reserve_other_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": alice_acct_hex,
        "joiner_display_name": "Alice",
        "sealed_intro_json": "{\"different\":true}"
    }))
    .unwrap();
    let reserve_dup = http
        .post(format!("{base_url}{reserve_target}"))
        .header("content-type", "application/json")
        .header(
            "x-haydn-proof",
            proof_hdr(&alice_dev, &alice_stmt, "POST", &reserve_target, &reserve_other_body),
        )
        .body(reserve_other_body)
        .send()
        .await
        .unwrap();
    assert_eq!(reserve_dup.status(), 410);

    // 4. Provision Coppice group on relay with X-Haydn-Owner-Binding + X-Haydn-Owner-Group-Sig!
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
    let reg_scope: [u8; 32] =
        Sha256::digest(format!("haydn.register.v1|{OP_NAME}|{alice_acct_hex}").as_bytes()).into();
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

    // Missing X-Haydn-Owner-Binding or X-Haydn-Owner-Group-Sig MUST fail with 401 (Audit R2-M05 / M-12)
    assert_eq!(
        http.post(format!("{base_url}/v1/delivery/groups"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/delivery/groups", &svc_bytes),
            )
            .body(svc_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        http.post(format!("{base_url}/v1/delivery/groups"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/delivery/groups", &svc_bytes),
            )
            .header(
                "x-haydn-owner-binding",
                owner_binding_hdr(&alice_dev, &alice_stmt, &config, &svc_bytes),
            )
            .body(svc_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    let reg_resp = http
        .post(format!("{base_url}/v1/delivery/groups"))
        .header(
            "x-haydn-proof",
            proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/delivery/groups", &svc_bytes),
        )
        .header(
            "x-haydn-owner-binding",
            owner_binding_hdr(&alice_dev, &alice_stmt, &config, &svc_bytes),
        )
        .header("x-haydn-owner-group-sig", &owner_group_sig_hex)
        .body(svc_bytes)
        .send()
        .await
        .unwrap();
    assert_eq!(reg_resp.status(), 204);

    // Unauthenticated POST /v1/owner/{group}/rpc MUST fail with 401 (Audit Neon H-02 / Codex R2-H08)
    let grp_hex = hex::encode(config.group_id());
    assert_eq!(
        http.post(format!("{base_url}/v1/owner/{grp_hex}/rpc"))
            .body(b"sealed-rpc".to_vec())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    // Bob (not yet a participant) attempting to forward owner RPC or poll owner pending MUST get 403!
    let rpc_target = format!("/v1/owner/{grp_hex}/rpc");
    assert_eq!(
        http.post(format!("{base_url}{rpc_target}"))
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "POST", &rpc_target, b"sealed-rpc"),
            )
            .body(b"sealed-rpc".to_vec())
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Bob trying to poll Alice's owner RPC bridge MUST get 403 Forbidden (Audit H-10)
    let pending_target = format!("/v1/owner/{grp_hex}/pending");
    assert_eq!(
        http.get(format!("{base_url}{pending_target}"))
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "GET", &pending_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    assert_eq!(
        http.get(format!("{base_url}{pending_target}"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "GET", &pending_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Alice accepts Bob's invite -> Bob can fetch decision via authenticated GET /v1/invites/{token}/decision!
    let accept_body = serde_json::to_vec(&serde_json::json!({
        "accept": true,
        "decision_payload": serde_json::json!({"group": grp_hex}).to_string()
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{dec_target}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "POST", &dec_target, &accept_body),
            )
            .body(accept_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    // Alice (not joiner) cannot read joiner's decision endpoint (403); Bob can (200)!
    assert_eq!(
        http.get(format!("{base_url}{dec_target}"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "GET", &dec_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    let bob_dec: serde_json::Value = http
        .get(format!("{base_url}{dec_target}"))
        .header(
            "x-haydn-proof",
            proof_hdr(&bob_dev, &bob_stmt, "GET", &dec_target, &[]),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(bob_dec["status"], "accepted");
    assert!(bob_dec["decision_payload"].as_str().unwrap().contains(&grp_hex));

    // Audit M-07: verify directional enrollment mailbox ACLs!
    let to_owner_chan = format!("enroll-{grp_hex}-to-owner");
    let to_joiner_chan = format!("enroll-{grp_hex}-to-joiner");
    let mb_body = serde_json::to_vec(&serde_json::json!({ "payload_b64": "aGVsbG8=" })).unwrap();
    assert_eq!(
        http.post(format!("{base_url}/v1/mailbox/{to_joiner_chan}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "POST", &format!("/v1/mailbox/{to_joiner_chan}"), &mb_body),
            )
            .body(mb_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    assert_eq!(
        http.post(format!("{base_url}/v1/mailbox/{to_owner_chan}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&bob_dev, &bob_stmt, "POST", &format!("/v1/mailbox/{to_owner_chan}"), &mb_body),
            )
            .body(mb_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    assert_eq!(
        http.post(format!("{base_url}/v1/mailbox/{to_owner_chan}"))
            .header("content-type", "application/json")
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "POST", &format!("/v1/mailbox/{to_owner_chan}"), &mb_body),
            )
            .body(mb_body)
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    assert_eq!(
        http.get(format!("{base_url}/v1/mailbox/{to_owner_chan}?after=0"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "GET", &format!("/v1/mailbox/{to_owner_chan}?after=0"), &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Audit M-05: Bob obtains a short-lived group-scoped Owner RPC session token (zero mobile FFI reentry)!
    let sess_target = format!("/v1/owner/{grp_hex}/session");
    let sess_resp: serde_json::Value = http
        .post(format!("{base_url}{sess_target}"))
        .header(
            "x-haydn-proof",
            proof_hdr(&bob_dev, &bob_stmt, "POST", &sess_target, &[]),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(sess_resp["session_token"].as_str().unwrap().len(), 64);

    // Upload an encrypted media blob (authenticated — Audit M-04)
    let blob_id = "aa".repeat(32);
    let blob_target = format!("/v1/blobs/{blob_id}");
    let blob_ciphertext = b"encrypted-opus-voice-note-ciphertext-v1".to_vec();
    assert_eq!(
        http.put(format!("{base_url}{blob_target}"))
            .body(blob_ciphertext.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    let put_blob = http
        .put(format!("{base_url}{blob_target}"))
        .header(
            "x-haydn-proof",
            proof_hdr(&alice_dev, &alice_stmt, "PUT", &blob_target, &blob_ciphertext),
        )
        .body(blob_ciphertext.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(put_blob.status(), 201);

    // Run blocking Coppice drivers on spawn_blocking against the live HTTP relay
    let base_url_clone = base_url.clone();
    let alice_stmt_c = alice_stmt.clone();
    let bob_stmt_c = bob_stmt.clone();
    let alice_id = alice_root.account_id();
    let bob_id = bob_root.account_id();

    let bob_store = Arc::new(Mutex::new(MemoryStore::default()));
    let bob_store_clone = bob_store.clone();
    let owner_clone = owner.clone();
    let owner_contact_c = owner_contact.clone();
    let owner_pk_c = owner_pk.clone();
    let config_clone = config.clone();

    #[derive(Clone)]
    struct SharedMem(Arc<Mutex<MemoryStore>>);
    impl coppice_client::Store for SharedMem {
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

    let (alice_store, bob_driver_state) = tokio::task::spawn_blocking(move || {
        let http_transport = BlockingHttpDelivery {
            base_url: base_url_clone,
            client: reqwest::blocking::Client::new(),
        };
        let alice_store = Arc::new(Mutex::new(MemoryStore::default()));
        let make_auth = || {
            RemoteMembership::new(
                SealedAuthorityTransport::new(
                    owner_clone.clone(),
                    owner_contact_c.clone(),
                    &owner_pk_c,
                )
                .unwrap(),
            )
        };
        let mut drivers = vec![
            Driver::new(
                Client::create(SharedMem(alice_store.clone()), config_clone.clone()).unwrap(),
                RemoteDelivery::new(http_transport.clone()),
                make_auth(),
                DriverOptions::default(),
            )
            .unwrap(),
            Driver::new(
                Client::create(SharedMem(bob_store_clone), config_clone.clone()).unwrap(),
                RemoteDelivery::new(http_transport),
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
        // Audit Codex R9-C01 & R10-L04 regression guard: before first change_members, current_era() is None
        // and current_membership() fails; after change_members, exact installed device IDs match expected roster!
        assert!(drivers[0].client().current_era().unwrap().is_none());
        assert!(drivers[0].current_membership().is_err());
        drivers[0].change_members(&ids, Policy::None).unwrap();
        assert!(drivers[0].client().current_era().unwrap().is_some());
        let (installed_members, _) = drivers[0].current_membership().unwrap();
        let installed_set: std::collections::BTreeSet<Id> = installed_members.into_iter().collect();
        let expected_set: std::collections::BTreeSet<Id> = ids.iter().copied().collect();
        assert_eq!(installed_set, expected_set);
        drivers[1].sync().unwrap();

        let alice_offer = drivers[0].join_request().unwrap();
        let bob_offer = drivers[1].join_request().unwrap();
        let members = vec![
            AccountMember {
                binding: alice_dev
                    .bind_group(
                        &alice_stmt_c,
                        config_clone.group_id(),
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
                        config_clone.group_id(),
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
            config_clone.group_id(),
            [alice_id, bob_id],
        )
        .unwrap();

        let ev = HaydnEvent::text(
            [0x77; 16],
            1_765_950_000_000,
            "Hello Bob over real PQ HTTP relay!",
        );
        let attempt = direct
            .send(
                &mut drivers[0],
                1,
                &ev.encode().unwrap(),
                &[alice_stmt_c, bob_stmt_c],
                &members,
            )
            .unwrap();
        assert!(attempt.upload.is_ok());

        // Notice: Bob has NOT polled yet! We will restart the relay first!
        (alice_store, drivers.pop().unwrap())
    })
    .await
    .unwrap();

    // 5. Shut down cleanly & RESTART the relay from SQLite!
    server_task.abort();
    let _ = server_task.await;
    let (addr2, server_task2) = spawn_relay(dir.path().to_path_buf()).await;
    let base_url2 = format!("http://{addr2}");

    // Verify encrypted media blob survived relay restart
    let got_blob = http
        .get(format!("{base_url2}/v1/blobs/{blob_id}"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(got_blob.as_ref(), blob_ciphertext.as_slice());

    // Now Bob polls from the RESTARTED relay and decrypts Alice's PQ message!
    let bob_store_after = bob_store.clone();
    tokio::task::spawn_blocking(move || {
        let (bob_client, _, _) = bob_driver_state.into_parts();
        let mut bob_reconnected = Driver::new(
            Client::open(bob_client.into_store()).unwrap(),
            RemoteDelivery::new(BlockingHttpDelivery {
                base_url: base_url2,
                client: reqwest::blocking::Client::new(),
            }),
            RemoteMembership::new(
                SealedAuthorityTransport::new(owner, owner_contact, &owner_pk).unwrap(),
            ),
            DriverOptions::default(),
        )
        .unwrap();
        bob_reconnected.poll().unwrap();
    })
    .await
    .unwrap();

    let bob_msgs = bob_store_after.lock().unwrap();
    assert_eq!(bob_msgs.messages().len(), 1);
    let decoded = HaydnEvent::decode(&bob_msgs.messages()[0].plaintext).unwrap();
    assert_eq!(
        decoded.kind,
        EventKind::Text {
            body: "Hello Bob over real PQ HTTP relay!".into(),
            reply_to: None
        }
    );
    assert_eq!(alice_store.lock().unwrap().messages().len(), 1);

    server_task2.abort();
}

#[test]
fn sqlite_replica_collect_retains_unread_live_objects_past_8_day_offline_window() {
    // Audit Codex R13-H05: prove real production SqliteReplicaStore + ReplicaServer::tick + collect
    // with RELAY_OBJECT_MIN_AGE_SECS retains unread encrypted live messages across an 8-day offline
    // return (P0.3 requirement) while still allowing bounded collection past 14 days!
    use coppice_client::{
        Fetch, FetchKind, QuotaAdmission, ReplicaLimits, ReplicaServer, SqliteReplicaStore,
        Transport,
    };

    #[derive(Clone)]
    struct SharedSqliteReplica(Arc<Mutex<ReplicaServer<SqliteReplicaStore, QuotaAdmission>>>);
    impl DeliveryTransport for SharedSqliteReplica {
        fn exchange(&mut self, request: &[u8]) -> Result<Vec<u8>> {
            self.0.lock().unwrap().handle(request)
        }
    }

    #[derive(Clone)]
    struct SharedMem(Arc<Mutex<MemoryStore>>);
    impl coppice_client::Store for SharedMem {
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

    let dir = tempfile::tempdir().unwrap();
    let day0 = 1_700_000_000u64;
    let store = SqliteReplicaStore::open(dir.path().join("replica.sqlite")).unwrap();
    let mut replica_inner = ReplicaServer::new(store, QuotaAdmission, ReplicaLimits::default());
    replica_inner.tick(day0).unwrap();

    let mut owner_ks = MemoryKeyStore::default();
    let owner_gov =
        OwnerGovernance::create(MemoryStore::default(), &mut owner_ks, "owner-kem", AllowAllPolicy)
            .unwrap();
    let owner = SharedOwnerTransport(Arc::new(Mutex::new(owner_gov)));
    let owner_contact = owner.0.lock().unwrap().contact();
    let owner_pk = owner.0.lock().unwrap().public_key().to_vec();
    let config = GroupConfig::new(&owner_pk, Limits::default()).unwrap();
    let gid = config.group_id();
    let dc = config.delivery_config();
    replica_inner.configure(&dc).unwrap();

    let replica = SharedSqliteReplica(Arc::new(Mutex::new(replica_inner)));
    let make_auth = || {
        RemoteMembership::new(
            SealedAuthorityTransport::new(owner.clone(), owner_contact.clone(), &owner_pk).unwrap(),
        )
    };

    let alice_store = Arc::new(Mutex::new(MemoryStore::default()));
    let bob_store = Arc::new(Mutex::new(MemoryStore::default()));
    let mut drivers = vec![
        Driver::new(
            Client::create(SharedMem(alice_store.clone()), config.clone()).unwrap(),
            RemoteDelivery::new(replica.clone()),
            make_auth(),
            DriverOptions::default(),
        )
        .unwrap(),
        Driver::new(
            Client::create(SharedMem(bob_store.clone()), config.clone()).unwrap(),
            RemoteDelivery::new(replica.clone()),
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
    drivers[1].sync().unwrap();

    // Alice sends a real encrypted live message on Day 0 while Bob goes offline for 8 full days!
    let ev = HaydnEvent::text(
        [0x88; 16],
        1_700_000_000_000,
        "day-0 unread text before 8-day offline",
    );
    let (_sent_id, _report) = drivers[0].send(&ev.encode().unwrap()).unwrap();

    // Advance relay clock by 8 days + 1 hour and run production replica.collect(gid, &roots, RELAY_OBJECT_MIN_AGE_SECS)
    let extract_roots = |r: &mut ReplicaServer<SqliteReplicaStore, QuotaAdmission>| -> Vec<[u8; 32]> {
        let cert = r
            .published_head(&Fetch {
                kind: FetchKind::Object,
                selector: gid,
                authorization: dc.control_capability,
            })
            .unwrap()
            .expect("published head must exist after change_members");
        let val = serde_json::to_value(&cert).unwrap();
        let mut roots = Vec::new();
        if let Some(cp) = val
            .get("checkpoint")
            .and_then(|v| serde_json::from_value::<[u8; 32]>(v.clone()).ok())
        {
            if cp != [0u8; 32] {
                roots.push(cp);
            }
        }
        if let Some(deliv) = val
            .get("delivery_commit")
            .and_then(|v| serde_json::from_value::<[u8; 32]>(v.clone()).ok())
        {
            if deliv != [0u8; 32] && !roots.contains(&deliv) {
                roots.push(deliv);
            }
        }
        assert!(!roots.is_empty());
        roots
    };

    {
        let mut r = replica.0.lock().unwrap();
        let day8 = day0 + 8 * 24 * 3600 + 3600;
        r.tick(day8).unwrap();
        let roots = extract_roots(&mut r);
        r.collect(gid, &roots, haydn_relay::RELAY_OBJECT_MIN_AGE_SECS)
            .unwrap();
    }

    // Bob returns after 8 full days offline and polls -> MUST decrypt Alice's Day-0 live message!
    drivers[1].poll().unwrap();
    {
        let bob_msgs = bob_store.lock().unwrap();
        assert_eq!(bob_msgs.messages().len(), 1);
        let decoded = HaydnEvent::decode(&bob_msgs.messages()[0].plaintext).unwrap();
        assert_eq!(
            decoded.kind,
            EventKind::Text {
                body: "day-0 unread text before 8-day offline".into(),
                reply_to: None
            }
        );
    }

    // Advance past 14 days (Day 15) and verify production collect runs cleanly and reclaims old unreferenced objects
    {
        let mut r = replica.0.lock().unwrap();
        let day15 = day0 + 15 * 24 * 3600;
        r.tick(day15).unwrap();
        let roots = extract_roots(&mut r);
        let retired = r
            .collect(gid, &roots, haydn_relay::RELAY_OBJECT_MIN_AGE_SECS)
            .unwrap();
        assert!(
            retired > 0,
            "Unreferenced live objects past RELAY_OBJECT_MIN_AGE_SECS (14d) must be reclaimed (retired={retired})"
        );
    }
}

#[tokio::test]
async fn mailbox_replace_key_coalesces_72_hour_bootstrap_renewals_without_exhausting_channel() {
    // Audit Codex R14-H03: prove 75 hourly joiner bootstrap renewals (> 64-row channel cap!)
    // coalesce atomically by (channel_id, sender_account, replace_key) without ever returning 507,
    // preserve strictly-increasing seq numbers so an owner returning on Day 3 immediately reads
    // the fresh request, preserve distinct enrollment stages alongside it, and reject invalid keys!
    let dir = tempfile::tempdir().unwrap();
    let (addr, server_task) = spawn_relay(dir.path().to_path_buf()).await;
    let base_url = format!("http://{addr}");
    let http = reqwest::Client::new();

    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xC1; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xD2; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();
    let alice_stmt = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();
    let alice_acct_hex = hex::encode(alice_root.account_id());
    let bob_acct_hex = hex::encode(bob_root.account_id());

    assert_eq!(
        http.post(format!("{base_url}/v1/accounts/{alice_acct_hex}/statements"))
            .json(&alice_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    assert_eq!(
        http.post(format!("{base_url}/v1/accounts/{bob_acct_hex}/statements"))
            .json(&bob_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );

    // Register group + accept invite so Bob is authorized 'joiner' on enroll-{grp}-to-owner
    let mut owner_ks = MemoryKeyStore::default();
    let owner_gov =
        OwnerGovernance::create(MemoryStore::default(), &mut owner_ks, "owner-kem", AllowAllPolicy)
            .unwrap();
    let owner_pk = owner_gov.public_key().to_vec();
    let config = GroupConfig::new(&owner_pk, Limits::default()).unwrap();
    let svc_bytes = config.delivery_config().to_service_bytes();
    let scope_hash: [u8; 32] = Sha256::digest(&svc_bytes).into();
    let reg_scope: [u8; 32] =
        Sha256::digest(format!("haydn.register.v1|{OP_NAME}|{alice_acct_hex}").as_bytes()).into();
    let owner_doc = GroupDocument {
        group: config.group_id(),
        scope: reg_scope,
        revision: 1,
        digest: scope_hash,
    };
    let owner_group_sig_hex =
        hex::encode(owner_gov.sign_group_document(&config, &owner_doc).unwrap());
    assert_eq!(
        http.post(format!("{base_url}/v1/delivery/groups"))
            .header(
                "x-haydn-proof",
                proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/delivery/groups", &svc_bytes),
            )
            .header(
                "x-haydn-owner-binding",
                owner_binding_hdr(&alice_dev, &alice_stmt, &config, &svc_bytes),
            )
            .header("x-haydn-owner-group-sig", &owner_group_sig_hex)
            .body(svc_bytes)
            .send()
            .await
            .unwrap()
            .status(),
        204
    );

    let grp_hex = hex::encode(config.group_id());
    let token = "99887766554433221100ffeeddccbbaa";
    let inv_body = serde_json::to_vec(&serde_json::json!({
        "token": token,
        "creator_account": alice_acct_hex,
        "creator_display_name": "Alice",
        "creator_offer_json": "{\"slot\":0,\"offer\":\"opaque\"}"
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}/v1/invites"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&alice_dev, &alice_stmt, "POST", "/v1/invites", &inv_body))
            .body(inv_body)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let res_target = format!("/v1/invites/{token}/reserve");
    let res_body = serde_json::to_vec(&serde_json::json!({
        "joiner_account": bob_acct_hex,
        "joiner_display_name": "Bob",
        "sealed_intro_json": "{\"envelope\":\"ntru\"}"
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{res_target}"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&bob_dev, &bob_stmt, "POST", &res_target, &res_body))
            .body(res_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    let dec_target = format!("/v1/invites/{token}/decision");
    let dec_body = serde_json::to_vec(&serde_json::json!({
        "accept": true,
        "decision_payload": serde_json::json!({"group": grp_hex}).to_string()
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{dec_target}"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&alice_dev, &alice_stmt, "POST", &dec_target, &dec_body))
            .body(dec_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    let to_owner = format!("/v1/mailbox/enroll-{grp_hex}-to-owner");

    // Invalid replace_key MUST fail with 400 Bad Request
    let bad_key_body = serde_json::to_vec(&serde_json::json!({
        "payload_b64": base64::engine::general_purpose::STANDARD.encode(b"bad"),
        "replace_key": "bad key with spaces!"
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{to_owner}"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&bob_dev, &bob_stmt, "POST", &to_owner, &bad_key_body))
            .body(bad_key_body)
            .send()
            .await
            .unwrap()
            .status(),
        400
    );

    // Post 75 hourly renewals (> 64-row cap!) with replace_key = "bootstrap_request"
    let mut prev_seq = 0u64;
    for hour in 1..=75u32 {
        let payload = format!(r#"{{"step":"bootstrap_request","hour":{hour}}}"#);
        let body = serde_json::to_vec(&serde_json::json!({
            "payload_b64": base64::engine::general_purpose::STANDARD.encode(payload.as_bytes()),
            "replace_key": "bootstrap_request"
        }))
        .unwrap();
        let resp = http
            .post(format!("{base_url}{to_owner}"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&bob_dev, &bob_stmt, "POST", &to_owner, &body))
            .body(body)
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), 200, "hour {hour} renewal must never hit 507");
        let v: serde_json::Value = resp.json().await.unwrap();
        let seq = v["seq"].as_u64().unwrap();
        assert!(seq > prev_seq, "seq must strictly advance on coalesced renewal");
        prev_seq = seq;
    }

    // Post a distinct stage alongside it (replace_key = "joiner_offer") — MUST NOT clobber bootstrap_request
    let offer_body = serde_json::to_vec(&serde_json::json!({
        "payload_b64": base64::engine::general_purpose::STANDARD.encode(br#"{"step":"joiner_offer"}"#),
        "replace_key": "joiner_offer"
    }))
    .unwrap();
    assert_eq!(
        http.post(format!("{base_url}{to_owner}"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_hdr(&bob_dev, &bob_stmt, "POST", &to_owner, &offer_body))
            .body(offer_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Owner returns on Day 3 and polls ?after=0 -> sees ONLY 2 rows: latest hour=75 bootstrap_request + joiner_offer!
    let poll_target = format!("{to_owner}?after=0");
    let items: Vec<serde_json::Value> = http
        .get(format!("{base_url}{poll_target}"))
        .header("x-haydn-proof", proof_hdr(&alice_dev, &alice_stmt, "GET", &poll_target, &[]))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(items.len(), 2, "75 renewals must coalesce into 1 row + 1 distinct stage row");
    let decoded0 = base64::engine::general_purpose::STANDARD
        .decode(items[0]["payload_b64"].as_str().unwrap())
        .unwrap();
    assert_eq!(
        String::from_utf8(decoded0).unwrap(),
        r#"{"step":"bootstrap_request","hour":75}"#
    );
    let decoded1 = base64::engine::general_purpose::STANDARD
        .decode(items[1]["payload_b64"].as_str().unwrap())
        .unwrap();
    assert_eq!(String::from_utf8(decoded1).unwrap(), r#"{"step":"joiner_offer"}"#);

    server_task.abort();
}
