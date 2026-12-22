//! Unit & E2E HTTP integration tests for:
//! 1. Optional exact-match public handles (`PUT/GET/DELETE /v1/handles/{handle}`,
//!    Falcon `RequestProof` + durable nonce replay rejection, bounded 16 pending slots,
//!    quiet decline & sender blocking, zero prefix/suggestion search).
//! 2. Ephemeral RFC 8489 / coturn TURN credentials (`GET /v1/turn/credentials`).
//! 3. Encrypted WebRTC call signaling events (`CallOffer`, `CallAnswer`, `CallIce`, `CallEnd`).

use base64::Engine as _;
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::event::{EventKind, HaydnEvent};
use haydn_relay::{normalize_exact_handle, operator_scoped_target, router, RelayConfig, RelayState};
use std::time::{SystemTime, UNIX_EPOCH};

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

fn proof_header(
    dev: &DeviceIdentity,
    stmt: &AccountStatement,
    method: &str,
    target: &str,
    body: &[u8],
) -> String {
    let scoped = operator_scoped_target("haydn-op", target);
    let proof = dev
        .request(stmt, method, &scoped, body, now_secs())
        .unwrap();
    let json = serde_json::to_vec(&proof).unwrap();
    base64::engine::general_purpose::STANDARD.encode(json)
}

#[test]
fn handle_normalization_enforces_exact_ascii_rules() {
    assert_eq!(normalize_exact_handle("Alice.Chat"), Some("alice.chat".into()));
    assert_eq!(normalize_exact_handle("@bob_99"), Some("bob_99".into()));
    assert_eq!(normalize_exact_handle("ab"), None); // too short
    assert_eq!(normalize_exact_handle(".alice"), None); // leading dot
    assert_eq!(normalize_exact_handle("alice."), None); // trailing dot
    assert_eq!(normalize_exact_handle("alice..bob"), None); // double dot
    assert_eq!(normalize_exact_handle("alice*"), None); // wildcard disallowed
}

#[test]
fn encrypted_call_signaling_events_round_trip() {
    let call_id = [0x42u8; 16];
    let events = vec![
        HaydnEvent {
            version: 1,
            event_id: [1u8; 16],
            created_at_ms: 1_765_960_000_000,
            expires_at_ms: None,
            kind: EventKind::CallOffer {
                call_id,
                video: true,
                relay_only: true,
                sdp: "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n".into(),
            },
        },
        HaydnEvent {
            version: 1,
            event_id: [2u8; 16],
            created_at_ms: 1_765_960_001_000,
            expires_at_ms: None,
            kind: EventKind::CallAnswer {
                call_id,
                video: true,
                relay_only: true,
                sdp: "v=0\r\no=- 456 2 IN IP4 127.0.0.1\r\n".into(),
            },
        },
        HaydnEvent {
            version: 1,
            event_id: [3u8; 16],
            created_at_ms: 1_765_960_002_000,
            expires_at_ms: None,
            kind: EventKind::CallIce {
                call_id,
                sdp_mid: "0".into(),
                sdp_mline_index: 0,
                candidate: "candidate:1 1 udp 1677729535 198.51.100.10 54321 typ relay".into(),
            },
        },
        HaydnEvent {
            version: 1,
            event_id: [4u8; 16],
            created_at_ms: 1_765_960_009_000,
            expires_at_ms: None,
            kind: EventKind::CallEnd {
                call_id,
                reason: "hangup".into(),
            },
        },
    ];

    for ev in events {
        let encoded = ev.encode().unwrap();
        let decoded = HaydnEvent::decode(&encoded).unwrap();
        assert_eq!(ev, decoded);
    }
}

#[tokio::test]
async fn e2e_exact_handles_replay_protection_bounded_slots_block_and_turn_creds() {
    let dir = tempfile::tempdir().unwrap();
    let cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-op").with_turn(
        "provisioned-test-turn-secret-99",
        vec!["turn:127.0.0.1:3478?transport=udp".into()],
    );
    let state = RelayState::open(cfg).unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let _ = axum::serve(listener, router(state)).await;
    });
    let base = format!("http://{addr}");
    let http = reqwest::Client::new();

    // 1. Publish Alice & Bob Falcon AccountStatements
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x11; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x22; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();
    let alice_stmt = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();
    let alice_acct = hex::encode(alice_root.account_id());
    let bob_acct = hex::encode(bob_root.account_id());

    assert_eq!(
        http.post(format!("{base}/v1/accounts/{alice_acct}/statements"))
            .json(&alice_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    assert_eq!(
        http.post(format!("{base}/v1/accounts/{bob_acct}/statements"))
            .json(&bob_stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );

    // 2. Register exact handle `alice.haydn` with Falcon RequestProof
    let reg_body = br#"{"display_name":"Alice"}"#.to_vec();
    let alice_proof = proof_header(&alice_dev, &alice_stmt, "PUT", "/v1/handles/alice.haydn", &reg_body);
    let r = http
        .put(format!("{base}/v1/handles/alice.haydn"))
        .header("x-haydn-proof", &alice_proof)
        .header("content-type", "application/json")
        .body(reg_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(r.status(), 200);

    // Replay of the EXACT SAME proof MUST be rejected (401)
    let replay = http
        .put(format!("{base}/v1/handles/alice.haydn"))
        .header("x-haydn-proof", &alice_proof)
        .header("content-type", "application/json")
        .body(reg_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(replay.status(), 401);

    // Bob trying to hijack Alice's handle MUST get 409 Conflict
    let bob_hijack = proof_header(&bob_dev, &bob_stmt, "PUT", "/v1/handles/alice.haydn", &reg_body);
    assert_eq!(
        http.put(format!("{base}/v1/handles/alice.haydn"))
            .header("x-haydn-proof", &bob_hijack)
            .header("content-type", "application/json")
            .body(reg_body)
            .send()
            .await
            .unwrap()
            .status(),
        409
    );

    // 3. Exact-match lookup ONLY: prefix returns 404, exact returns 200
    assert_eq!(
        http.get(format!("{base}/v1/handles/alice"))
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    let found: serde_json::Value = http
        .get(format!("{base}/v1/handles/alice.haydn"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(found["account_id"], alice_acct);

    // 3b. Authenticated self-discovery (Audit Neon R13-H02 / Codex R13-H04):
    // Alice discovers her own custom handle by account ID; Bob trying to query Alice's account MUST get 403!
    let self_target = format!("/v1/handles/account/{alice_acct}");
    let alice_self_proof = proof_header(&alice_dev, &alice_stmt, "GET", &self_target, &[]);
    let self_found: serde_json::Value = http
        .get(format!("{base}{self_target}"))
        .header("x-haydn-proof", &alice_self_proof)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(self_found["handle"], "alice.haydn");
    assert_eq!(self_found["account_id"], alice_acct);

    let bob_snoop_proof = proof_header(&bob_dev, &bob_stmt, "GET", &self_target, &[]);
    assert_eq!(
        http.get(format!("{base}{self_target}"))
            .header("x-haydn-proof", &bob_snoop_proof)
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // 4. Bob sends a handle request; Alice inspects inbox, quietly declines & blocks Bob
    let req_body = br#"{"sender_display_name":"Bob","intro_text":"Hey Alice from handle!"}"#.to_vec();
    let bob_req_proof = proof_header(&bob_dev, &bob_stmt, "POST", "/v1/handles/alice.haydn/request", &req_body);
    let req_resp = http
        .post(format!("{base}/v1/handles/alice.haydn/request"))
        .header("x-haydn-proof", &bob_req_proof)
        .header("content-type", "application/json")
        .body(req_body.clone())
        .send()
        .await
        .unwrap();
    // Uniform 202 Accepted for both normal and blocked senders (zero block oracle — Audit M-08)
    assert_eq!(req_resp.status(), 202);

    let inbox_target = format!("/v1/handles/inbox/{alice_acct}");
    let inbox_proof = proof_header(&alice_dev, &alice_stmt, "GET", &inbox_target, &[]);
    let inbox: Vec<serde_json::Value> = http
        .get(format!("{base}{inbox_target}"))
        .header("x-haydn-proof", &inbox_proof)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(inbox.len(), 1);
    assert_eq!(inbox[0]["sender_account"], bob_acct);
    let req_id = inbox[0]["id"].as_u64().unwrap();

    // Alice declines + blocks Bob
    let dec_target = format!("/v1/handles/requests/{req_id}/decision");
    let dec_body = br#"{"accept":false,"block_sender":true}"#.to_vec();
    let dec_proof = proof_header(&alice_dev, &alice_stmt, "POST", &dec_target, &dec_body);
    assert_eq!(
        http.post(format!("{base}{dec_target}"))
            .header("x-haydn-proof", &dec_proof)
            .header("content-type", "application/json")
            .body(dec_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Blocked Bob's next request is quietly absorbed (202 Accepted) and NEVER reaches Alice's inbox
    let bob_req2 = proof_header(&bob_dev, &bob_stmt, "POST", "/v1/handles/alice.haydn/request", &req_body);
    assert_eq!(
        http.post(format!("{base}/v1/handles/alice.haydn/request"))
            .header("x-haydn-proof", &bob_req2)
            .header("content-type", "application/json")
            .body(req_body)
            .send()
            .await
            .unwrap()
            .status(),
        202
    );
    let inbox_proof2 = proof_header(&alice_dev, &alice_stmt, "GET", &inbox_target, &[]);
    let inbox2: Vec<serde_json::Value> = http
        .get(format!("{base}{inbox_target}"))
        .header("x-haydn-proof", &inbox_proof2)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(inbox2.len(), 0);

    // 5. Alice deletes her handle cleanly
    let del_proof = proof_header(&alice_dev, &alice_stmt, "DELETE", "/v1/handles/alice.haydn", &[]);
    assert_eq!(
        http.delete(format!("{base}/v1/handles/alice.haydn"))
            .header("x-haydn-proof", &del_proof)
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    assert_eq!(
        http.get(format!("{base}/v1/handles/alice.haydn"))
            .send()
            .await
            .unwrap()
            .status(),
        404
    );

    // 5b. Audit Codex R14-H01 / R14-I02: verify 404 on absent account-scoped self-discovery,
    // and verify two-device rename (@alice.first -> @alice.second) where stale DELETE /alice.first
    // returns 404 while GET /v1/handles/account/{alice} STILL exposes @alice.second until removed!
    let self_absent_proof = proof_header(&alice_dev, &alice_stmt, "GET", &self_target, &[]);
    assert_eq!(
        http.get(format!("{base}{self_target}"))
            .header("x-haydn-proof", &self_absent_proof)
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    let alice_dev2 = DeviceIdentity::generate().unwrap();
    let alice_stmt_r2 = alice_root
        .statement(
            HAYDN_DEPLOYMENT_BETA_V1,
            Some(&alice_stmt),
            vec![alice_dev.authorization(), alice_dev2.authorization()],
        )
        .unwrap();
    assert_eq!(
        http.post(format!("{base}/v1/accounts/{alice_acct}/statements"))
            .json(&alice_stmt_r2)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let put_body = br#"{"display_name":"Alice"}"#.to_vec();
    // Device A publishes alice.first
    let p_first = proof_header(&alice_dev, &alice_stmt_r2, "PUT", "/v1/handles/alice.first", &put_body);
    assert_eq!(
        http.put(format!("{base}/v1/handles/alice.first"))
            .header("x-haydn-proof", &p_first)
            .header("content-type", "application/json")
            .body(put_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    // Device B renames to alice.second
    let p_second = proof_header(&alice_dev2, &alice_stmt_r2, "PUT", "/v1/handles/alice.second", &put_body);
    assert_eq!(
        http.put(format!("{base}/v1/handles/alice.second"))
            .header("x-haydn-proof", &p_second)
            .header("content-type", "application/json")
            .body(put_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    // Stale DELETE /alice.first from Device A returns 404, leaving alice.second live
    let del_stale = proof_header(&alice_dev, &alice_stmt_r2, "DELETE", "/v1/handles/alice.first", &[]);
    assert_eq!(
        http.delete(format!("{base}/v1/handles/alice.first"))
            .header("x-haydn-proof", &del_stale)
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    let rediscovered: serde_json::Value = http
        .get(format!("{base}{self_target}"))
        .header(
            "x-haydn-proof",
            proof_header(&alice_dev, &alice_stmt_r2, "GET", &self_target, &[]),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(rediscovered["handle"], "alice.second");
    // Device A deletes rediscovered alice.second -> BOTH exact lookup and account-scoped lookup return 404!
    let del_actual = proof_header(&alice_dev, &alice_stmt_r2, "DELETE", "/v1/handles/alice.second", &[]);
    assert_eq!(
        http.delete(format!("{base}/v1/handles/alice.second"))
            .header("x-haydn-proof", &del_actual)
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    assert_eq!(
        http.get(format!("{base}/v1/handles/alice.second"))
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    assert_eq!(
        http.get(format!("{base}{self_target}"))
            .header(
                "x-haydn-proof",
                proof_header(&alice_dev, &alice_stmt_r2, "GET", &self_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        404
    );
    // Keep alice_stmt updated for TURN check below
    let alice_stmt = alice_stmt_r2;

    // 6. Ephemeral TURN REST credentials (Falcon RequestProof authenticated — Audit M-09)
    assert_eq!(
        http.get(format!("{base}/v1/turn/credentials"))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    let turn_proof = proof_header(&alice_dev, &alice_stmt, "GET", "/v1/turn/credentials", &[]);
    let turn: serde_json::Value = http
        .get(format!("{base}/v1/turn/credentials"))
        .header("x-haydn-proof", &turn_proof)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(turn["urls"].as_array().unwrap().len() >= 1);
    assert!(turn["username"].as_str().unwrap().contains(':'));
    assert!(!turn["credential"].as_str().unwrap().is_empty());
    assert_eq!(turn["ttl_seconds"], 600);

    server.abort();
}

struct TestAccount {
    dev: DeviceIdentity,
    stmt: AccountStatement,
    id: String,
}

async fn publish_account(http: &reqwest::Client, base: &str, seed: u8) -> TestAccount {
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[seed; 64]).unwrap();
    let dev = DeviceIdentity::generate().unwrap();
    let stmt = root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![dev.authorization()])
        .unwrap();
    let id = hex::encode(root.account_id());
    assert_eq!(
        http.post(format!("{base}/v1/accounts/{id}/statements"))
            .json(&stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    TestAccount { dev, stmt, id }
}

/// Submit a handle request and return `(status, echoed request_id)`.
async fn submit_request(
    http: &reqwest::Client,
    base: &str,
    sender: &TestAccount,
    handle: &str,
    request_id: &str,
) -> (u16, String) {
    let target = format!("/v1/handles/{handle}/request");
    let body = serde_json::to_vec(&serde_json::json!({
        "sender_display_name": "Sender",
        "intro_text": "hello",
        "request_id": request_id,
    }))
    .unwrap();
    let resp = http
        .post(format!("{base}{target}"))
        .header(
            "x-haydn-proof",
            proof_header(&sender.dev, &sender.stmt, "POST", &target, &body),
        )
        .header("content-type", "application/json")
        .body(body)
        .send()
        .await
        .unwrap();
    let status = resp.status().as_u16();
    let echoed = resp
        .json::<serde_json::Value>()
        .await
        .ok()
        .and_then(|v| v["request_id"].as_str().map(str::to_string))
        .unwrap_or_default();
    (status, echoed)
}

async fn inbox(http: &reqwest::Client, base: &str, owner: &TestAccount) -> Vec<serde_json::Value> {
    let target = format!("/v1/handles/inbox/{}", owner.id);
    http.get(format!("{base}{target}"))
        .header(
            "x-haydn-proof",
            proof_header(&owner.dev, &owner.stmt, "GET", &target, &[]),
        )
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap()
}

async fn decline(
    http: &reqwest::Client,
    base: &str,
    owner: &TestAccount,
    inbox_id: u64,
    block: bool,
) {
    let target = format!("/v1/handles/requests/{inbox_id}/decision");
    let body = serde_json::to_vec(&serde_json::json!({"accept": false, "block_sender": block})).unwrap();
    assert_eq!(
        http.post(format!("{base}{target}"))
            .header(
                "x-haydn-proof",
                proof_header(&owner.dev, &owner.stmt, "POST", &target, &body),
            )
            .header("content-type", "application/json")
            .body(body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
}

/// Round 1 finding R1-H1: a blocked sender must not be able to tell that they are blocked.
/// Before the fix, a blocked sender's second request echoed its own `request_id` (nothing was
/// stored) while an unblocked sender's second request echoed the id of their pending first one,
/// and a blocked sender's retry answered 429 at a full inbox where an unblocked retry answered 202.
#[tokio::test]
async fn blocked_sender_cannot_distinguish_block_from_an_unanswered_request() {
    let dir = tempfile::tempdir().unwrap();
    let state = RelayState::open(RelayConfig::beta(dir.path().to_path_buf(), "haydn-op")).unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let _ = axum::serve(listener, router(state)).await;
    });
    let base = format!("http://{addr}");
    let http = reqwest::Client::new();

    let alice = publish_account(&http, &base, 0x31).await;
    let blocked = publish_account(&http, &base, 0x32).await;
    let ignored = publish_account(&http, &base, 0x33).await;

    let reg_body = br#"{"display_name":"Alice"}"#.to_vec();
    assert_eq!(
        http.put(format!("{base}/v1/handles/alice.oracle"))
            .header(
                "x-haydn-proof",
                proof_header(&alice.dev, &alice.stmt, "PUT", "/v1/handles/alice.oracle", &reg_body),
            )
            .header("content-type", "application/json")
            .body(reg_body)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    let id = |n: u8| hex::encode([n; 32]);

    // Both senders ask once; Alice declines both, but blocks only one of them.
    assert_eq!(submit_request(&http, &base, &blocked, "alice.oracle", &id(0xb1)).await, (202, id(0xb1)));
    assert_eq!(submit_request(&http, &base, &ignored, "alice.oracle", &id(0xc1)).await, (202, id(0xc1)));
    let first = inbox(&http, &base, &alice).await;
    assert_eq!(first.len(), 2);
    for item in &first {
        let is_blocked_sender = item["sender_account"] == blocked.id.as_str();
        decline(&http, &base, &alice, item["id"].as_u64().unwrap(), is_blocked_sender).await;
    }

    // Second request from each: accepted and echoed identically.
    assert_eq!(submit_request(&http, &base, &blocked, "alice.oracle", &id(0xb2)).await, (202, id(0xb2)));
    assert_eq!(submit_request(&http, &base, &ignored, "alice.oracle", &id(0xc2)).await, (202, id(0xc2)));

    // Third request while the second is unanswered: BOTH must echo the second request's id.
    assert_eq!(submit_request(&http, &base, &ignored, "alice.oracle", &id(0xc3)).await, (202, id(0xc2)));
    assert_eq!(
        submit_request(&http, &base, &blocked, "alice.oracle", &id(0xb3)).await,
        (202, id(0xb2)),
        "a blocked sender's follow-up request must echo the earlier id exactly like an unblocked sender's"
    );

    // Alice only ever sees the unblocked sender, and nothing about the blocked one is stored for her.
    let second = inbox(&http, &base, &alice).await;
    assert_eq!(second.len(), 1);
    assert_eq!(second[0]["sender_account"], ignored.id.as_str());
    assert_eq!(second[0]["client_request_id"], id(0xc2).as_str());

    // Fill Alice's inbox to its 16-request cap with other senders.
    for seed in 0x40u8..0x4f {
        let filler = publish_account(&http, &base, seed).await;
        assert_eq!(
            submit_request(&http, &base, &filler, "alice.oracle", &id(seed)).await,
            (202, id(seed))
        );
    }
    assert_eq!(inbox(&http, &base, &alice).await.len(), 16);
    let late = publish_account(&http, &base, 0x50).await;
    assert_eq!(submit_request(&http, &base, &late, "alice.oracle", &id(0x50)).await.0, 429);

    // At a full inbox, a retry of the already-open request answers 202 for both senders.
    assert_eq!(submit_request(&http, &base, &ignored, "alice.oracle", &id(0xc2)).await, (202, id(0xc2)));
    assert_eq!(
        submit_request(&http, &base, &blocked, "alice.oracle", &id(0xb2)).await,
        (202, id(0xb2)),
        "a blocked sender's retry must not answer 429 where an unblocked sender's retry answers 202"
    );
    assert_eq!(submit_request(&http, &base, &ignored, "alice.oracle", &id(0xc4)).await, (202, id(0xc2)));
    assert_eq!(submit_request(&http, &base, &blocked, "alice.oracle", &id(0xb4)).await, (202, id(0xb2)));

    // The blocked sender's shadow request never took an inbox slot or became visible.
    let last = inbox(&http, &base, &alice).await;
    assert_eq!(last.len(), 16);
    assert!(last.iter().all(|item| item["sender_account"] != blocked.id.as_str()));

    server.abort();
}
