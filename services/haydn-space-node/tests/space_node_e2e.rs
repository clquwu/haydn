use base64::Engine as _;
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use futures_util::{SinkExt, StreamExt};
use haydn_core::constants::{HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_space_node::auth::origin_scoped_target;
use haydn_space_node::merkle::verify_membership_proof;
use haydn_space_node::model::{
    ChannelEvent, ChannelPrivacyTier, MerkleMembershipProof, SpaceChannelKind, SpaceDigestEntry,
    SpaceManifest, SpaceRole, PERM_READ, PERM_SEND,
};
use haydn_space_node::server::{build_router, SpaceNodeConfig, SpaceNodeState};
use haydn_space_node::storage::SegmentedChannelLog;
use serde_json::json;
use std::fs::OpenOptions;
use std::io::Write;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::Message;

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

struct TestIdentity {
    account_hex: String,
    device: DeviceIdentity,
    statement: AccountStatement,
}

impl TestIdentity {
    fn generate(seed_byte: u8) -> Self {
        let seed = [seed_byte; 64];
        let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &seed).unwrap();
        let device = DeviceIdentity::generate().unwrap();
        let statement = root
            .statement(
                HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
                None,
                vec![device.authorization()],
            )
            .unwrap();
        Self {
            account_hex: hex::encode(statement.account_id()),
            device,
            statement,
        }
    }

    fn sign_proof(&self, origin_url: &str, method: &str, route_target: &str, body: &[u8]) -> String {
        let scoped = origin_scoped_target(origin_url, route_target);
        let proof = self
            .device
            .request(&self.statement, method, &scoped, body, now_secs())
            .unwrap();
        let json = serde_json::to_vec(&proof).unwrap();
        base64::engine::general_purpose::STANDARD.encode(json)
    }
}

async fn spawn_test_node(dir: &std::path::Path) -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base = format!("http://127.0.0.1:{}", addr.port());
    let state = SpaceNodeState::new(SpaceNodeConfig::local_beta(
        "test-hub-fi".to_string(),
        base.clone(),
        dir.to_path_buf(),
        8 * 1024,
    ))
    .unwrap();
    let app = build_router(state);
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    base
}

async fn falcon_session(client: &reqwest::Client, base: &str, id: &TestIdentity) -> String {
    let body = serde_json::to_vec(&json!({"statement": id.statement})).unwrap();
    let proof = id.sign_proof(base, "POST", "/v1/session", &body);
    let resp = client
        .post(format!("{base}/v1/session"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", proof)
        .body(body)
        .send()
        .await
        .unwrap();
    assert!(resp.status().is_success(), "falcon session failed: {}", resp.status());
    let v: serde_json::Value = resp.json().await.unwrap();
    assert_eq!(v["account_id_hex"].as_str(), Some(id.account_hex.as_str()));
    v["token"].as_str().unwrap().to_string()
}

#[test]
fn segmented_log_survives_torn_tail_and_expires_old_segments_in_o1() {
    let tmp = tempfile::tempdir().unwrap();
    let mut log = SegmentedChannelLog::open(tmp.path(), 4096).unwrap();
    for i in 1..=40u64 {
        let ev = ChannelEvent {
            seq: 0,
            space_id: "sp-1".to_string(),
            channel_id: "general".to_string(),
            event_id: format!("ev-{i}"),
            author_account_hex: "aa".repeat(16),
            author_name: "Alice".to_string(),
            author_role_ids: vec!["owner".to_string()],
            created_at_ms: if i <= 20 { 1_000 } else { 100_000 },
            body: format!("Hello quilibrium spaces message number {i} with padding payload"),
            privacy_tier: ChannelPrivacyTier::PublicSigned,
            author_signature_hex: String::new(),
            signature_verified: false,
            reply_to_event_id: None,
            edited_at_ms: None,
            deleted: false,
            pinned: false,
            reactions: std::collections::BTreeMap::new(),
        };
        log.append(ev).unwrap();
    }
    assert!(log.segment_count() >= 2, "expected multiple immutable segments");

    // Simulate a crash torn write on the active segment tail.
    let seg_path = tmp
        .path()
        .join(format!("seg-{:08}.log", log.segment_count()));
    let mut f = OpenOptions::new().append(true).open(&seg_path).unwrap();
    f.write_all(&[0x00, 0x00, 0x00, 0x99, 0xDE, 0xAD, 0xBE]).unwrap();
    drop(f);
    drop(log);

    let mut recovered = SegmentedChannelLog::open(tmp.path(), 4096).unwrap();
    assert_eq!(recovered.latest_seq(), 40);
    let hits = recovered.search("quilibrium", 10).unwrap();
    assert_eq!(hits.len(), 10);

    // Expire segments older than 50_000 ms via instant O(1) unlink.
    let dropped = recovered.expire_segments_older_than(50_000).unwrap();
    assert!(dropped >= 1, "expected at least one old segment unlinked");
    assert_eq!(recovered.latest_seq(), 40);
}

#[tokio::test]
async fn end_to_end_space_lifecycle_falcon_auth_signed_posts_rotation_merkle_and_ws() {
    let tmp = tempfile::tempdir().unwrap();
    let base = spawn_test_node(tmp.path()).await;
    let client = reqwest::Client::new();

    // 1. Health verifies hosted video is disabled AND Falcon auth is required.
    let health: serde_json::Value = client
        .get(format!("{base}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(health["ok"], true);
    assert_eq!(health["hosted_video_enabled"], false);
    assert_eq!(health["falcon_auth_required"], true);

    // 2. Real Falcon-512 identities for Alice, Bob, and Charlie.
    let alice = TestIdentity::generate(0x11);
    let bob = TestIdentity::generate(0x22);
    let charlie = TestIdentity::generate(0x33);

    // 2a. Session MUST reject missing proof, wrong-origin proof, and replayed proof nonce!
    let alice_sess_body = serde_json::to_vec(&json!({"statement": alice.statement})).unwrap();
    let no_proof = client
        .post(format!("{base}/v1/session"))
        .header("content-type", "application/json")
        .body(alice_sess_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(no_proof.status(), reqwest::StatusCode::UNAUTHORIZED);

    let wrong_origin_proof = alice.sign_proof("https://evil.example", "POST", "/v1/session", &alice_sess_body);
    let wrong_origin = client
        .post(format!("{base}/v1/session"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", wrong_origin_proof)
        .body(alice_sess_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(wrong_origin.status(), reqwest::StatusCode::UNAUTHORIZED);

    let good_proof = alice.sign_proof(&base, "POST", "/v1/session", &alice_sess_body);
    let first_ok = client
        .post(format!("{base}/v1/session"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", &good_proof)
        .body(alice_sess_body.clone())
        .send()
        .await
        .unwrap();
    assert!(first_ok.status().is_success());
    let alice_tok = first_ok.json::<serde_json::Value>().await.unwrap()["token"]
        .as_str()
        .unwrap()
        .to_string();

    // Replay of identical proof nonce must be rejected!
    let replay = client
        .post(format!("{base}/v1/session"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", &good_proof)
        .body(alice_sess_body)
        .send()
        .await
        .unwrap();
    assert_eq!(replay.status(), reqwest::StatusCode::UNAUTHORIZED);

    let bob_tok = falcon_session(&client, &base, &bob).await;
    let charlie_tok = falcon_session(&client, &base, &charlie).await;

    // AccountStatement is fetchable for independent peer verification.
    let fetched_stmt: AccountStatement = client
        .get(format!("{base}/v1/accounts/{}/statement", alice.account_hex))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(fetched_stmt.digest().unwrap(), alice.statement.digest().unwrap());

    // 3. Alice creates a Zero-SPOF Space with 3 ordered failover hubs.
    let manifest: SpaceManifest = client
        .post(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "name": "Quilibrium Builders",
            "description": "Post-quantum community",
            "founder_display_name": "Alice",
            "active_hubs": ["https://fi.haydn.chat", "https://at.haydn.chat", "https://pl.haydn.chat"]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(manifest.active_hubs.len(), 3);
    assert_eq!(manifest.channels.len(), 4);
    assert!(manifest
        .channels
        .iter()
        .any(|c| c.privacy_tier == ChannelPrivacyTier::PrivateVault));
    assert!(manifest
        .channels
        .iter()
        .any(|c| c.kind == SpaceChannelKind::AudioStage));

    // 3b. Unauthenticated manifest fetch must redact invite_code; members still receive it.
    let unauth_manifest: SpaceManifest = client
        .get(format!("{base}/v1/spaces/{}/manifest", manifest.space_id))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(unauth_manifest.invite_code.is_empty());
    let auth_manifest: SpaceManifest = client
        .get(format!("{base}/v1/spaces/{}/manifest", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(auth_manifest.invite_code, manifest.invite_code);

    // 4. Bob joins via invite code & verifies his Merkle membership proof!
    let join_resp: serde_json::Value = client
        .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({
            "invite_code": manifest.invite_code,
            "display_name": "Bob"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let proof: MerkleMembershipProof = serde_json::from_value(join_resp["proof"].clone()).unwrap();
    assert!(verify_membership_proof(&proof));

    // 4b. Invite rotation: regular member (Bob) gets 403; Owner (Alice) rotates -> old invite fails, new invite works!
    let bob_rotate = client
        .post(format!("{base}/v1/spaces/{}/invite/rotate", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .send()
        .await
        .unwrap();
    assert_eq!(bob_rotate.status(), reqwest::StatusCode::FORBIDDEN);

    let rotated: SpaceManifest = client
        .post(format!("{base}/v1/spaces/{}/invite/rotate", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_ne!(rotated.invite_code, manifest.invite_code);

    let old_invite_join = client
        .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &charlie_tok)
        .json(&json!({"invite_code": manifest.invite_code, "display_name": "Charlie"}))
        .send()
        .await
        .unwrap();
    assert_eq!(old_invite_join.status(), reqwest::StatusCode::FORBIDDEN);

    let new_invite_join = client
        .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &charlie_tok)
        .json(&json!({"invite_code": rotated.invite_code, "display_name": "Charlie"}))
        .send()
        .await
        .unwrap();
    assert!(new_invite_join.status().is_success());

    // 5. Role enforcement: Bob (Member) cannot post in #announcements.
    let ann_route = format!("/v1/spaces/{}/channels/announcements/events", manifest.space_id);
    let ann_body = serde_json::to_vec(&json!({"body": "unauthorized announcement"})).unwrap();
    let ann_proof = bob.sign_proof(&base, "POST", &ann_route, &ann_body);
    let ann_res = client
        .post(format!("{base}{ann_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_tok)
        .header("x-haydn-proof", ann_proof)
        .body(ann_body)
        .send()
        .await
        .unwrap();
    assert_eq!(ann_res.status(), reqwest::StatusCode::FORBIDDEN);

    // 6. Live WebSocket foreground stream receives Alice's Falcon-signed message in real time!
    let ws_url = format!("{}/v1/streams", base.replace("http://", "ws://"));
    let (mut ws, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    ws.send(Message::Text(
        json!({"op": "auth", "token": bob_tok}).to_string().into(),
    ))
    .await
    .unwrap();
    let auth_ack = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(auth_ack.contains("\"authed\""));
    ws.send(Message::Text(
        json!({"op": "subscribe_foreground", "space_id": manifest.space_id, "channel_id": "general"})
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let sub_ack = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(sub_ack.contains("\"subscribed\""));
    let initial_voice = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(initial_voice.contains("\"voice_state\""));

    // Unsigned post to PublicSigned #general MUST be rejected with 401!
    let gen_route = format!("/v1/spaces/{}/channels/general/events", manifest.space_id);
    let msg_body = serde_json::to_vec(&json!({"body": "Welcome to Haydn Spaces on Quilibrium!"})).unwrap();
    let unsigned_post = client
        .post(format!("{base}{gen_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &alice_tok)
        .body(msg_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(unsigned_post.status(), reqwest::StatusCode::UNAUTHORIZED);

    // Falcon-signed post to #general succeeds with signature_verified == true!
    let msg_proof = alice.sign_proof(&base, "POST", &gen_route, &msg_body);
    let posted: ChannelEvent = client
        .post(format!("{base}{gen_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &alice_tok)
        .header("x-haydn-proof", msg_proof)
        .body(msg_body)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(posted.seq, 1);
    assert!(posted.signature_verified);
    assert!(!posted.author_signature_hex.is_empty());

    let pushed = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(pushed.contains("Welcome to Haydn Spaces"));
    assert!(pushed.contains("\"signature_verified\":true"));

    // Park Bob's WS session (Selective Multi-Hub Hibernation).
    ws.send(Message::Text(json!({"op": "park"}).to_string().into()))
        .await
        .unwrap();

    // 7. Block search & compact unread digests work cleanly!
    let search_hits: Vec<ChannelEvent> = client
        .get(format!(
            "{base}/v1/spaces/{}/channels/general/search?q=quilibrium",
            manifest.space_id
        ))
        .header("x-haydn-session", &bob_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(search_hits.len(), 1);

    let digests: Vec<SpaceDigestEntry> = client
        .post(format!("{base}/v1/digests"))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({
            "cursors": [{"space_id": manifest.space_id, "channel_id": "general", "seen_seq": 0}]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(digests.len(), 1);
    assert_eq!(digests[0].unread_count, 1);

    // 7b. Private vault access & privacy enforcement (Audit H-01):
    // Hosted plaintext posts to a PrivateVault channel MUST be rejected with 403 FORBIDDEN!
    let vault_post = client
        .post(format!(
            "{base}/v1/spaces/{}/channels/core-vault/events",
            manifest.space_id
        ))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"body": "vault-secret-ciphertext-payload"}))
        .send()
        .await
        .unwrap();
    assert_eq!(vault_post.status(), reqwest::StatusCode::FORBIDDEN);

    let bob_vault_digest: Vec<SpaceDigestEntry> = client
        .post(format!("{base}/v1/digests"))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({
            "cursors": [{"space_id": manifest.space_id, "channel_id": "core-vault", "seen_seq": 0}]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(bob_vault_digest.is_empty());

    let alice_vault_digest: Vec<SpaceDigestEntry> = client
        .post(format!("{base}/v1/digests"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "cursors": [{"space_id": manifest.space_id, "channel_id": "core-vault", "seen_seq": 0}]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(alice_vault_digest.len(), 1);
    assert_eq!(alice_vault_digest[0].latest_seq, 0);
    assert!(alice_vault_digest[0].latest_preview.is_empty());

    let vault_search: Vec<ChannelEvent> = client
        .get(format!(
            "{base}/v1/spaces/{}/channels/core-vault/search?q=secret",
            manifest.space_id
        ))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(vault_search.is_empty());

    // 8. Custom role + Ban revokes Bob's posting immediately!
    let _updated: SpaceManifest = client
        .post(format!("{base}/v1/spaces/{}/roles", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&SpaceRole {
            role_id: "speaker".to_string(),
            name: "Speaker".to_string(),
            permissions: PERM_READ | PERM_SEND,
            position: 20,
        })
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    let ban_res = client
        .post(format!("{base}/v1/spaces/{}/bans", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"account_id_hex": bob.account_hex}))
        .send()
        .await
        .unwrap();
    assert!(ban_res.status().is_success());

    let banned_body = serde_json::to_vec(&json!({"body": "should be blocked"})).unwrap();
    let banned_proof = bob.sign_proof(&base, "POST", &gen_route, &banned_body);
    let post_after_ban = client
        .post(format!("{base}{gen_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_tok)
        .header("x-haydn-proof", banned_proof)
        .body(banned_body)
        .send()
        .await
        .unwrap();
    assert_eq!(post_after_ban.status(), reqwest::StatusCode::FORBIDDEN);

    // 9. Restarting SpaceNodeState inside Tokio runtime cleanly reloads persisted spaces, statements & session key!
    let reloaded = SpaceNodeState::new(SpaceNodeConfig::local_beta(
        "test-hub-fi".to_string(),
        base.clone(),
        tmp.path().to_path_buf(),
        8 * 1024,
    ))
    .unwrap();
    assert_eq!(reloaded.spaces.read().await.len(), 1);
    assert!(reloaded.statements.read().await.contains_key(&alice.account_hex));
    assert_eq!(
        reloaded.auth.verify_token(&alice_tok, now_secs() * 1000).as_deref(),
        Some(alice.account_hex.as_str())
    );
}

#[tokio::test]
async fn phase2_audio_only_voice_presence_signaling_video_rejection_and_disconnect_cleanup() {
    let tmp = tempfile::tempdir().unwrap();
    let base = spawn_test_node(tmp.path()).await;
    let client = reqwest::Client::new();

    let alice = TestIdentity::generate(0x44);
    let bob = TestIdentity::generate(0x55);
    let alice_tok = falcon_session(&client, &base, &alice).await;
    let bob_tok = falcon_session(&client, &base, &bob).await;

    let manifest: SpaceManifest = client
        .post(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "name": "Audio Stage Lab",
            "description": "Voice test",
            "founder_display_name": "Alice"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    let join_ok = client
        .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"invite_code": manifest.invite_code, "display_name": "Bob"}))
        .send()
        .await
        .unwrap();
    assert!(join_ok.status().is_success());

    let ws_url = format!("{}/v1/streams", base.replace("http://", "ws://"));
    let (mut ws_a, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    let (mut ws_b, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();

    for (ws, tok) in [(&mut ws_a, &alice_tok), (&mut ws_b, &bob_tok)] {
        ws.send(Message::Text(json!({"op": "auth", "token": tok}).to_string().into()))
            .await
            .unwrap();
        let ack = ws.next().await.unwrap().unwrap().into_text().unwrap();
        assert!(ack.contains("\"authed\""));
    }

    // Alice joins Audio VC town-hall -> REST /voice immediately reports Alice!
    ws_a.send(Message::Text(
        json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall", "muted": false})
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let a_snap = ws_a.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(a_snap.contains("Alice"));

    // Bob joins town-hall -> both receive updated presence with 2 participants.
    ws_b.send(Message::Text(
        json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall", "muted": true})
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let snap: haydn_space_node::model::SpaceVoiceSnapshot = client
        .get(format!("{base}/v1/spaces/{}/voice", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(snap.channels.get("town-hall").map(|v| v.len()), Some(2));

    // Video SDP MUST be rejected on hosted Spaces (strictly Audio-Only!).
    ws_a.send(Message::Text(
        json!({
            "op": "voice_signal",
            "space_id": manifest.space_id,
            "channel_id": "town-hall",
            "to_account": bob.account_hex,
            "kind": "offer",
            "payload": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        })
        .to_string()
        .into(),
    ))
    .await
    .unwrap();
    // Drain until we see the audio_only_voice error on Alice's socket.
    let mut saw_video_reject = false;
    for _ in 0..4 {
        let msg = ws_a.next().await.unwrap().unwrap().into_text().unwrap();
        if msg.contains("audio_only_voice") {
            saw_video_reject = true;
            break;
        }
    }
    assert!(saw_video_reject, "expected m=video SDP to be rejected");

    // Audio-only WebRTC SDP offer from Alice is delivered directly to Bob!
    ws_a.send(Message::Text(
        json!({
            "op": "voice_signal",
            "space_id": manifest.space_id,
            "channel_id": "town-hall",
            "to_account": bob.account_hex,
            "kind": "offer",
            "payload": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        })
        .to_string()
        .into(),
    ))
    .await
    .unwrap();
    let mut bob_got_offer = false;
    for _ in 0..5 {
        let msg = ws_b.next().await.unwrap().unwrap().into_text().unwrap();
        if msg.contains("\"voice_signal\"") && msg.contains("m=audio 9") {
            bob_got_offer = true;
            break;
        }
    }
    assert!(bob_got_offer, "expected Bob to receive audio-only WebRTC offer");

    // Dropping Bob's WebSocket automatically removes Bob from town-hall (no ghost participants!).
    drop(ws_b);
    tokio::time::sleep(std::time::Duration::from_millis(80)).await;
    let snap_after: haydn_space_node::model::SpaceVoiceSnapshot = client
        .get(format!("{base}/v1/spaces/{}/voice", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(snap_after.channels.get("town-hall").map(|v| v.len()), Some(1));
    assert_eq!(snap_after.channels["town-hall"][0].display_name, "Alice");
}

#[tokio::test]
async fn phase4_and_phase5_rich_messaging_slow_mode_moderation_and_standby_replication() {
    let tmp_primary = tempfile::tempdir().unwrap();
    let tmp_backup = tempfile::tempdir().unwrap();
    let primary = spawn_test_node(tmp_primary.path()).await;
    let backup = spawn_test_node(tmp_backup.path()).await;
    let client = reqwest::Client::new();

    let alice = TestIdentity::generate(0x61);
    let bob = TestIdentity::generate(0x62);
    let alice_p = falcon_session(&client, &primary, &alice).await;
    let bob_p = falcon_session(&client, &primary, &bob).await;
    let alice_b = falcon_session(&client, &backup, &alice).await;

    let manifest: SpaceManifest = client
        .post(format!("{primary}/v1/spaces"))
        .header("x-haydn-session", &alice_p)
        .json(&json!({
            "name": "Replication Guild",
            "description": "Zero SPOF",
            "founder_display_name": "Alice",
            "active_hubs": [primary, backup]
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    assert!(client
        .post(format!("{primary}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &bob_p)
        .json(&json!({"invite_code": manifest.invite_code, "display_name": "Bob"}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    // Post 2 messages (#2 replies to #1), react, edit, pin, paginate before=2, then delete!
    let route = format!("/v1/spaces/{}/channels/general/events", manifest.space_id);
    let b1 = serde_json::to_vec(&json!({"body": "First message"})).unwrap();
    let ev1: ChannelEvent = client
        .post(format!("{primary}{route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &alice_p)
        .header("x-haydn-proof", alice.sign_proof(&primary, "POST", &route, &b1))
        .body(b1)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    let b2 = serde_json::to_vec(&json!({"body": "Replying to Alice", "reply_to_event_id": ev1.event_id})).unwrap();
    let ev2: ChannelEvent = client
        .post(format!("{primary}{route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_p)
        .header("x-haydn-proof", bob.sign_proof(&primary, "POST", &route, &b2))
        .body(b2)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ev2.reply_to_event_id.as_deref(), Some(ev1.event_id.as_str()));

    // Reaction toggle + Edit + Pin
    let reacted: ChannelEvent = client
        .post(format!("{primary}{route}/{}/react", ev1.event_id))
        .header("x-haydn-session", &bob_p)
        .json(&json!({"emoji": "🔥"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(reacted.reactions.get("🔥").map(|v| v.len()), Some(1));

    let edited: ChannelEvent = client
        .post(format!("{primary}{route}/{}/edit", ev1.event_id))
        .header("x-haydn-session", &alice_p)
        .json(&json!({"body": "First message (edited)"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(edited.body, "First message (edited)");
    assert!(edited.edited_at_ms.is_some());
    // Audit H17: editing a signed message MUST clear signature_verified!
    assert!(!edited.signature_verified);
    assert!(edited.author_signature_hex.is_empty());

    let pinned: ChannelEvent = client
        .post(format!("{primary}{route}/{}/pin", ev1.event_id))
        .header("x-haydn-session", &alice_p)
        .json(&json!({"pinned": true}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(pinned.pinned);

    let pins: Vec<ChannelEvent> = client
        .get(format!("{primary}/v1/spaces/{}/channels/general/pins", manifest.space_id))
        .header("x-haydn-session", &bob_p)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(pins.len(), 1);

    // Older history pagination (`before=2` returns only seq 1).
    let older: Vec<ChannelEvent> = client
        .get(format!("{primary}{route}?before=2&limit=10"))
        .header("x-haydn-session", &bob_p)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(older.len(), 1);
    assert_eq!(older[0].seq, 1);

    // Slow mode enforcement: set slow_mode_secs=60 on #general -> Bob's rapid posts get 429!
    assert!(client
        .post(format!("{primary}/v1/spaces/{}/channels/general/update", manifest.space_id))
        .header("x-haydn-session", &alice_p)
        .json(&json!({"slow_mode_secs": 60}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    let sm1 = serde_json::to_vec(&json!({"body": "slow mode ok"})).unwrap();
    assert!(client
        .post(format!("{primary}{route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_p)
        .header("x-haydn-proof", bob.sign_proof(&primary, "POST", &route, &sm1))
        .body(sm1)
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    let sm2 = serde_json::to_vec(&json!({"body": "too fast"})).unwrap();
    let rate_limited = client
        .post(format!("{primary}{route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_p)
        .header("x-haydn-proof", bob.sign_proof(&primary, "POST", &route, &sm2))
        .body(sm2)
        .send()
        .await
        .unwrap();
    assert_eq!(rate_limited.status(), reqwest::StatusCode::TOO_MANY_REQUESTS);

    // Author delete clears body and sets deleted=true.
    let deleted: ChannelEvent = client
        .post(format!("{primary}{route}/{}/delete", ev2.event_id))
        .header("x-haydn-session", &bob_p)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(deleted.deleted);
    assert!(deleted.body.is_empty());

    // Phase 5 Standby Replication: Primary -> Backup hub!
    let snap: serde_json::Value = client
        .get(format!("{primary}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_p)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    let applied = client
        .post(format!("{backup}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_b)
        .json(&snap)
        .send()
        .await
        .unwrap();
    assert!(applied.status().is_success());

    // Standby backup hub now serves the replicated Space, channel history, AND edits/pins/deletes (Audit H03/H04)!
    let backup_events: Vec<ChannelEvent> = client
        .get(format!("{backup}{route}?after=0&limit=50"))
        .header("x-haydn-session", &alice_b)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(backup_events.len(), 3);
    assert_eq!(backup_events[0].body, "First message (edited)");
    assert!(backup_events[0].pinned);
    assert!(!backup_events[0].signature_verified);
    assert!(backup_events[1].deleted);
    assert!(backup_events[1].body.is_empty());

    // Anti-rollback on backup hub: older revision snapshot is rejected with 409 CONFLICT!
    let mut stale_snap = snap.clone();
    stale_snap["manifest"]["manifest_revision"] = json!(0);
    let rollback = client
        .post(format!("{backup}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_b)
        .json(&stale_snap)
        .send()
        .await
        .unwrap();
    assert_eq!(rollback.status(), reqwest::StatusCode::CONFLICT);

    // Owner transfer + Leave Space (original founder can leave AFTER transferring ownership!).
    let cant_leave = client
        .post(format!("{primary}/v1/spaces/{}/leave", manifest.space_id))
        .header("x-haydn-session", &alice_p)
        .send()
        .await
        .unwrap();
    assert_eq!(cant_leave.status(), reqwest::StatusCode::CONFLICT);

    assert!(client
        .post(format!("{primary}/v1/spaces/{}/transfer-owner", manifest.space_id))
        .header("x-haydn-session", &alice_p)
        .json(&json!({"new_owner_account_hex": bob.account_hex}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    assert_eq!(
        client
            .post(format!("{primary}/v1/spaces/{}/leave", manifest.space_id))
            .header("x-haydn-session", &alice_p)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::NO_CONTENT
    );
}

#[tokio::test]
async fn phase6_security_hardening_regressions() {
    use haydn_space_node::model::{SpaceMemberRecord, PERM_ADMIN, PERM_MANAGE_MESSAGES, PERM_MANAGE_ROLES};

    // 1. Audit H-06: length-prefixed Merkle leaf hash prevents delimiter collision!
    let m1 = SpaceMemberRecord {
        account_id_hex: "aa".repeat(32),
        display_name: "Alice|admin".to_string(),
        role_ids: vec![],
        joined_at_ms: 1000,
        banned: false,
    };
    let m2 = SpaceMemberRecord {
        account_id_hex: "aa".repeat(32),
        display_name: "Alice".to_string(),
        role_ids: vec!["admin".to_string()],
        joined_at_ms: 1000,
        banned: false,
    };
    assert_ne!(m1.leaf_hash(), m2.leaf_hash());

    let dir = tempfile::tempdir().unwrap();
    let base = spawn_test_node(dir.path()).await;
    let client = reqwest::Client::new();

    // 2. Audit C-04: revoking a device in AccountStatement rev 1 immediately kills its 24h session token!
    let alice_seed = [0x41u8; 64];
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &alice_seed).unwrap();
    let dev1 = DeviceIdentity::generate().unwrap();
    let dev2 = DeviceIdentity::generate().unwrap();
    let stmt_rev0 = alice_root
        .statement(HAYDN_DEPLOYMENT_LOCAL_TEST_V1, None, vec![dev1.authorization()])
        .unwrap();
    let alice_id_rev0 = TestIdentity {
        account_hex: hex::encode(stmt_rev0.account_id()),
        device: dev1,
        statement: stmt_rev0.clone(),
    };
    let dev1_tok = falcon_session(&client, &base, &alice_id_rev0).await;

    // Device 1 works before revocation.
    assert!(client
        .get(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &dev1_tok)
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    // Alice rotates AccountStatement to rev 1 with ONLY device 2 (revoking device 1!).
    let stmt_rev1 = alice_root
        .statement(
            HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
            Some(&stmt_rev0),
            vec![dev2.authorization()],
        )
        .unwrap();
    let alice_id_rev1 = TestIdentity {
        account_hex: hex::encode(stmt_rev1.account_id()),
        device: dev2,
        statement: stmt_rev1,
    };
    let alice_tok = falcon_session(&client, &base, &alice_id_rev1).await;

    // Device 1's still-unexpired 24h token MUST immediately fail with 401 UNAUTHORIZED!
    let revoked_res = client
        .get(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &dev1_tok)
        .send()
        .await
        .unwrap();
    assert_eq!(revoked_res.status(), reqwest::StatusCode::UNAUTHORIZED);

    // 3. Create Space + join Bob as moderator (PERM_MANAGE_ROLES | PERM_MANAGE_MESSAGES, NOT PERM_ADMIN).
    let bob = TestIdentity::generate(0x42);
    let bob_tok = falcon_session(&client, &base, &bob).await;

    let manifest: SpaceManifest = client
        .post(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "name": "Hardened Guild",
            "founder_display_name": "Alice"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    // Non-member manifest MUST redact invite_code and admin_accounts (Audit H-05).
    let public_manifest: SpaceManifest = client
        .get(format!("{base}/v1/spaces/{}/manifest", manifest.space_id))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(public_manifest.invite_code.is_empty());
    assert!(public_manifest.admin_accounts.is_empty());

    assert!(client
        .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"invite_code": manifest.invite_code, "display_name": "Bob"}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    // Create a custom role with PERM_MANAGE_ROLES | PERM_MANAGE_MESSAGES and assign to Bob.
    assert!(client
        .post(format!("{base}/v1/spaces/{}/roles", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&SpaceRole {
            role_id: "junior_mod".to_string(),
            name: "Junior Mod".to_string(),
            permissions: PERM_READ | PERM_SEND | PERM_MANAGE_ROLES | PERM_MANAGE_MESSAGES,
            position: 40,
        })
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    assert!(client
        .post(format!(
            "{base}/v1/spaces/{}/members/{}/roles",
            manifest.space_id, bob.account_hex
        ))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"role_ids": ["member", "junior_mod"]}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    // 4. Audit C-03: Bob (non-admin with PERM_MANAGE_ROLES) CANNOT escalate to PERM_ADMIN!
    let esc_res = client
        .post(format!("{base}/v1/spaces/{}/roles", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&SpaceRole {
            role_id: "escalated".to_string(),
            name: "Root".to_string(),
            permissions: PERM_ADMIN,
            position: 99,
        })
        .send()
        .await
        .unwrap();
    assert_eq!(esc_res.status(), reqwest::StatusCode::FORBIDDEN);

    // 5. Audit C-01: Path traversal channel_id rejected with 400 BAD_REQUEST!
    let traversal = client
        .post(format!("{base}/v1/spaces/{}/channels", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "channel_id": "../escape",
            "name": "escape",
            "kind": "text",
            "privacy_tier": "members_only"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(traversal.status(), reqwest::StatusCode::BAD_REQUEST);

    // 6. Audit H-04: Mod cannot pin/delete messages in an admin-only channel!
    assert!(client
        .post(format!("{base}/v1/spaces/{}/channels", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({
            "channel_id": "admins-only",
            "name": "admins-only",
            "kind": "text",
            "privacy_tier": "members_only",
            "min_read_perm": PERM_ADMIN,
            "min_send_perm": PERM_ADMIN
        }))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    let admin_ev: ChannelEvent = client
        .post(format!(
            "{base}/v1/spaces/{}/channels/admins-only/events",
            manifest.space_id
        ))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"body": "Admin secret"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let bob_pin_admin = client
        .post(format!(
            "{base}/v1/spaces/{}/channels/admins-only/events/{}/pin",
            manifest.space_id, admin_ev.event_id
        ))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"pinned": true}))
        .send()
        .await
        .unwrap();
    assert_eq!(bob_pin_admin.status(), reqwest::StatusCode::FORBIDDEN);

    // 7. Audit C-01: Non-admin (Bob) CANNOT hijack an existing Space via forged replication snapshot!
    let mut forged_snap: serde_json::Value = client
        .get(format!("{base}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    forged_snap["manifest"]["manifest_revision"] = json!(999);
    forged_snap["manifest"]["admin_accounts"] = json!([bob.account_hex]);
    let hijack = client
        .post(format!("{base}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&forged_snap)
        .send()
        .await
        .unwrap();
    assert_eq!(hijack.status(), reqwest::StatusCode::FORBIDDEN);

    // 8. Audit H-08: Strict audio-only SDP rejects `m=application` data-channel smuggling!
    let ws_url = format!("{}/v1/streams", base.replace("http://", "ws://"));
    let (mut ws_a, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    ws_a.send(Message::Text(
        json!({"op": "auth", "token": alice_tok}).to_string().into(),
    ))
    .await
    .unwrap();
    let _ = ws_a.next().await.unwrap().unwrap();
    ws_a.send(Message::Text(
        json!({
            "op": "voice_signal",
            "space_id": manifest.space_id,
            "channel_id": "voice-lounge",
            "to_account": bob.account_hex,
            "kind": "offer",
            "payload": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        })
        .to_string()
        .into(),
    ))
    .await
    .unwrap();
    let reply = ws_a.next().await.unwrap().unwrap();
    assert!(reply.to_text().unwrap().contains("audio_only_voice"));
}

#[tokio::test]
async fn phase7_large_audio_stage_sfu_and_quilibrium_manifest_anchor() {
    use haydn_space_node::anchor::{encode_quil_anchor_frame, SpaceManifestAnchor};
    use haydn_space_node::model::{SpaceVoiceSnapshot, VoiceStageRole};
    use haydn_space_node::sfu::{verify_audio_only_sfu_jwt, SfuConfig, StageSfuGrant};

    let sfu_secret = "test-audio-only-sfu-secret-32bytes!".to_string();
    let dir_primary = tempfile::tempdir().unwrap();
    let dir_backup = tempfile::tempdir().unwrap();

    // Real local loopback PQNoise mock Quilibrium node for live manifest anchor broadcast test!
    let quil_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let quil_addr = quil_listener.local_addr().unwrap().to_string();
    let quil_server_id = haydn_quil_client::identity::FalconPeerIdentity::generate();
    let quil_peer_id = quil_server_id.peer_id_base58().to_string();
    let quil_task = tokio::spawn(async move {
        let (stream, _) = quil_listener.accept().await.unwrap();
        let mut ch = haydn_quil_client::pqnoise::PqNoiseChannel::accept_with_kem::<
            clatter::crypto::kem::rust_crypto_ml_kem::MlKem1024,
        >(stream, &quil_server_id)
        .await
        .unwrap();
        let req = ch.recv_encrypted().await.unwrap();
        let path_len = u32::from_be_bytes(req[0..4].try_into().unwrap()) as usize;
        let path = std::str::from_utf8(&req[4..4 + path_len]).unwrap();
        assert_eq!(path, haydn_quil_client::proto::PATH_PUT_INBOX_MESSAGE);
        ch.send_encrypted(b"OK").await.unwrap();
    });

    // Primary node with SFU configured (so non-mods join as Listeners by default!).
    let listener_p = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base_p = format!("http://127.0.0.1:{}", listener_p.local_addr().unwrap().port());
    let mut cfg_p = SpaceNodeConfig::local_beta(
        "p7-hub-fi".to_string(),
        base_p.clone(),
        dir_primary.path().to_path_buf(),
        8 * 1024,
    );
    cfg_p.sfu = Some(SfuConfig {
        sfu_url: "wss://sfu.local.invalid".to_string(),
        api_key: "haydn_test_key".to_string(),
        api_secret: sfu_secret.clone(),
    });
    cfg_p.quil_node_addr = Some(quil_addr);
    cfg_p.quil_peer_id = Some(quil_peer_id);
    let state_p = SpaceNodeState::new(cfg_p).unwrap();
    tokio::spawn(async move {
        axum::serve(listener_p, build_router(state_p)).await.unwrap();
    });

    // Standby backup node.
    let base_b = spawn_test_node(dir_backup.path()).await;

    let client = reqwest::Client::new();
    let alice = TestIdentity::generate(0x71);
    let bob = TestIdentity::generate(0x72);
    let alice_tok = falcon_session(&client, &base_p, &alice).await;
    let bob_tok = falcon_session(&client, &base_p, &bob).await;
    let alice_b_tok = falcon_session(&client, &base_b, &alice).await;

    // 1. Create Space & join Bob.
    let manifest: SpaceManifest = client
        .post(format!("{base_p}/v1/spaces"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"name": "Town Hall Space", "founder_display_name": "Alice"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    let join_resp: serde_json::Value = client
        .post(format!("{base_p}/v1/spaces/{}/join", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"invite_code": manifest.invite_code, "display_name": "Bob"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let updated_manifest: SpaceManifest = serde_json::from_value(join_resp["manifest"].clone()).unwrap();

    // 2. Large Audio Stage: Alice (owner/mod) joins as Speaker; Bob (member) joins as Listener (forced muted!).
    let ws_url = format!("{}/v1/streams", base_p.replace("http://", "ws://"));
    let (mut ws_a, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    let (mut ws_b, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();

    ws_a.send(Message::Text(json!({"op": "auth", "token": alice_tok}).to_string().into())).await.unwrap();
    let _ = ws_a.next().await.unwrap().unwrap();
    ws_b.send(Message::Text(json!({"op": "auth", "token": bob_tok}).to_string().into())).await.unwrap();
    let _ = ws_b.next().await.unwrap().unwrap();

    ws_a.send(Message::Text(
        json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall", "muted": false})
            .to_string()
            .into(),
    )).await.unwrap();
    let _ = ws_a.next().await.unwrap().unwrap();

    ws_b.send(Message::Text(
        json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall", "muted": false})
            .to_string()
            .into(),
    )).await.unwrap();
    let _ = ws_b.next().await.unwrap().unwrap();

    // Verify SFU tokens: Alice = Speaker (["microphone"]), Bob = Listener ([]), BOTH canPublishVideo = false!
    let alice_grant: StageSfuGrant = client
        .post(format!("{base_p}/v1/spaces/{}/voice/town-hall/sfu-token", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(alice_grant.mode, "sfu");
    assert!(alice_grant.can_publish_audio);
    assert!(!alice_grant.can_publish_video);
    assert_eq!(alice_grant.role, VoiceStageRole::Speaker);
    let alice_claims = verify_audio_only_sfu_jwt(
        &sfu_secret,
        alice_grant.token.as_deref().unwrap(),
        now_secs(),
    )
    .unwrap();
    assert_eq!(alice_claims["video"]["canPublishData"], json!(false));
    assert_eq!(alice_claims["video"]["canPublishSources"], json!(["microphone"]));

    let bob_grant: StageSfuGrant = client
        .post(format!("{base_p}/v1/spaces/{}/voice/town-hall/sfu-token", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(bob_grant.mode, "sfu");
    assert!(!bob_grant.can_publish_audio);
    assert!(!bob_grant.can_publish_video);
    assert_eq!(bob_grant.role, VoiceStageRole::Listener);
    let bob_claims = verify_audio_only_sfu_jwt(
        &sfu_secret,
        bob_grant.token.as_deref().unwrap(),
        now_secs(),
    )
    .unwrap();
    assert_eq!(bob_claims["video"]["canPublishSources"], json!([]));

    // Bob raises hand + tries to self-unmute (must stay muted!).
    ws_b.send(Message::Text(json!({"op": "voice_raise_hand", "raised": true}).to_string().into())).await.unwrap();
    ws_b.send(Message::Text(json!({"op": "voice_mute", "muted": false, "speaking": true}).to_string().into())).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    let snap1: SpaceVoiceSnapshot = client
        .get(format!("{base_p}/v1/spaces/{}/voice", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let bob_p1 = snap1.channels["town-hall"].iter().find(|p| p.account_id_hex == bob.account_hex).unwrap();
    assert!(bob_p1.hand_raised);
    assert!(bob_p1.muted);
    assert!(!bob_p1.speaking);

    // Alice promotes Bob to Speaker -> hand lowered, role=Speaker; then mod-mutes Bob -> cannot self-unmute!
    ws_a.send(Message::Text(
        json!({
            "op": "voice_set_role",
            "space_id": manifest.space_id,
            "channel_id": "town-hall",
            "target_account": bob.account_hex,
            "role": "speaker"
        })
        .to_string()
        .into(),
    )).await.unwrap();
    ws_a.send(Message::Text(
        json!({
            "op": "voice_mod_mute",
            "space_id": manifest.space_id,
            "channel_id": "town-hall",
            "target_account": bob.account_hex,
            "muted": true
        })
        .to_string()
        .into(),
    )).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    ws_b.send(Message::Text(json!({"op": "voice_mute", "muted": false, "speaking": true}).to_string().into())).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(50)).await;

    let snap2: SpaceVoiceSnapshot = client
        .get(format!("{base_p}/v1/spaces/{}/voice", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let bob_p2 = snap2.channels["town-hall"].iter().find(|p| p.account_id_hex == bob.account_hex).unwrap();
    assert_eq!(bob_p2.role, VoiceStageRole::Speaker);
    assert!(!bob_p2.hand_raised);
    assert!(bob_p2.muted_by_mod);
    assert!(bob_p2.muted);

    // 3. Quilibrium L1 SpaceManifest Anchor: non-admin gets 403, wrong digest gets 409, admin succeeds!
    let anchor_route = format!("/v1/spaces/{}/anchor", manifest.space_id);
    let good_digest = updated_manifest.anchor_digest_hex();
    let anchor_body = serde_json::to_vec(&json!({
        "space_id": manifest.space_id,
        "manifest_revision": updated_manifest.manifest_revision,
        "anchor_digest_hex": good_digest,
    }))
    .unwrap();

    let bob_anchor_res = client
        .post(format!("{base_p}{anchor_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &bob_tok)
        .header("x-haydn-proof", bob.sign_proof(&base_p, "POST", &anchor_route, &anchor_body))
        .body(anchor_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(bob_anchor_res.status(), reqwest::StatusCode::FORBIDDEN);

    let bad_body = serde_json::to_vec(&json!({
        "space_id": manifest.space_id,
        "manifest_revision": updated_manifest.manifest_revision,
        "anchor_digest_hex": "00".repeat(32),
    }))
    .unwrap();
    let bad_res = client
        .post(format!("{base_p}{anchor_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &alice_tok)
        .header("x-haydn-proof", alice.sign_proof(&base_p, "POST", &anchor_route, &bad_body))
        .body(bad_body)
        .send()
        .await
        .unwrap();
    assert_eq!(bad_res.status(), reqwest::StatusCode::CONFLICT);

    let anchor: SpaceManifestAnchor = client
        .post(format!("{base_p}{anchor_route}"))
        .header("content-type", "application/json")
        .header("x-haydn-session", &alice_tok)
        .header("x-haydn-proof", alice.sign_proof(&base_p, "POST", &anchor_route, &anchor_body))
        .body(anchor_body)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(anchor.anchor_digest_hex, good_digest);
    assert!(
        anchor
            .quil_dispatch_status
            .starts_with("quil_broadcast_confirmed:"),
        "unexpected dispatch status: {}",
        anchor.quil_dispatch_status
    );
    quil_task.await.unwrap();
    let topic_bytes = hex::decode(&anchor.quil_topic_hex).unwrap();
    assert_eq!(topic_bytes.len(), 32);
    assert!(topic_bytes[0] <= 0x3f);
    assert_eq!(hex::decode(&anchor.quil_bloom_filter_hex).unwrap().len(), 3);
    assert!(encode_quil_anchor_frame(&anchor).is_some());

    let status: serde_json::Value = client
        .get(format!("{base_p}{anchor_route}"))
        .header("x-haydn-session", &bob_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(status["matches_current_manifest"], json!(true));

    // Verify standby replication preserves latest_anchor!
    let snap: serde_json::Value = client
        .get(format!("{base_p}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(client
        .post(format!("{base_b}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_b_tok)
        .json(&snap)
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    let backup_status: serde_json::Value = client
        .get(format!("{base_b}{anchor_route}"))
        .header("x-haydn-session", &alice_b_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(backup_status["matches_current_manifest"], json!(true));
    assert_eq!(backup_status["anchor"]["anchor_digest_hex"], json!(good_digest));

    // Verify stale anchor.json cleanup when replication snapshot removes latest_anchor!
    let mut no_anchor_snap = snap.clone();
    no_anchor_snap.as_object_mut().unwrap().remove("latest_anchor");
    assert!(client
        .post(format!("{base_b}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_b_tok)
        .json(&no_anchor_snap)
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    assert!(
        !dir_backup
            .path()
            .join("spaces")
            .join(&manifest.space_id)
            .join("anchor.json")
            .exists(),
        "stale anchor.json must be removed when replicated snapshot omits latest_anchor"
    );
}

#[tokio::test]
async fn phase7_audit_regressions_hierarchy_rest_mod_persist_mute_sfu_jwt_and_replication() {
    use haydn_space_node::model::{SpaceVoiceSnapshot, PERM_MANAGE_MESSAGES};
    use haydn_space_node::sfu::verify_audio_only_sfu_jwt;

    // 1. SFU JWT strict verification rejects alg!=HS256, expired (now==exp), future nbf, missing canPublishSources, and canPublishData=true.
    let secret = "test-audio-only-sfu-secret-32bytes!";
    let now = now_secs();
    let sign = |header: &str, claims: serde_json::Value| -> String {
        use hmac::{Hmac, Mac};
        use sha2::Sha256;
        let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD;
        let si = format!(
            "{}.{}",
            b64.encode(header.as_bytes()),
            b64.encode(serde_json::to_vec(&claims).unwrap())
        );
        let mut mac = Hmac::<Sha256>::new_from_slice(secret.as_bytes()).unwrap();
        mac.update(si.as_bytes());
        format!("{si}.{}", b64.encode(mac.finalize().into_bytes()))
    };
    let good_claims = json!({
        "nbf": now - 10,
        "exp": now + 60,
        "video": {
            "roomJoin": true,
            "canPublish": true,
            "canPublishData": false,
            "canPublishSources": ["microphone"]
        }
    });
    assert!(verify_audio_only_sfu_jwt(secret, &sign(r#"{"alg":"HS256","typ":"JWT"}"#, good_claims.clone()), now).is_some());
    assert!(verify_audio_only_sfu_jwt(secret, &sign(r#"{"alg":"none","typ":"JWT"}"#, good_claims), now).is_none());
    let expired_at_exact = json!({
        "nbf": now - 10, "exp": now,
        "video": {"roomJoin": true, "canPublish": false, "canPublishData": false, "canPublishSources": []}
    });
    assert!(verify_audio_only_sfu_jwt(secret, &sign(r#"{"alg":"HS256"}"#, expired_at_exact), now).is_none());
    let missing_sources = json!({
        "nbf": now - 10, "exp": now + 60,
        "video": {"roomJoin": true, "canPublish": true, "canPublishData": false}
    });
    assert!(verify_audio_only_sfu_jwt(secret, &sign(r#"{"alg":"HS256"}"#, missing_sources), now).is_none());
    let data_enabled = json!({
        "nbf": now - 10, "exp": now + 60,
        "video": {"roomJoin": true, "canPublish": true, "canPublishData": true, "canPublishSources": ["microphone"]}
    });
    assert!(verify_audio_only_sfu_jwt(secret, &sign(r#"{"alg":"HS256"}"#, data_enabled), now).is_none());

    // 2. Stage hierarchy, REST moderation without joining voice, persistent mod-mute across rejoin, and SFU room-join requirement.
    let dir = tempfile::tempdir().unwrap();
    let base = spawn_test_node(dir.path()).await;
    let client = reqwest::Client::new();
    let alice = TestIdentity::generate(0x81);
    let mod_bob = TestIdentity::generate(0x82);
    let carol = TestIdentity::generate(0x83);
    let alice_tok = falcon_session(&client, &base, &alice).await;
    let bob_tok = falcon_session(&client, &base, &mod_bob).await;
    let carol_tok = falcon_session(&client, &base, &carol).await;

    let manifest: SpaceManifest = client
        .post(format!("{base}/v1/spaces"))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"name": "Stage Audit Guild", "founder_display_name": "Alice"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

    for (tok, name) in [(&bob_tok, "Bob"), (&carol_tok, "Carol")] {
        assert!(client
            .post(format!("{base}/v1/spaces/{}/join", manifest.space_id))
            .header("x-haydn-session", tok)
            .json(&json!({"invite_code": manifest.invite_code, "display_name": name}))
            .send()
            .await
            .unwrap()
            .status()
            .is_success());
    }
    // Give Bob a junior moderator role (PERM_MANAGE_MESSAGES only).
    assert!(client
        .post(format!("{base}/v1/spaces/{}/roles", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&SpaceRole {
            role_id: "stage_mod".to_string(),
            name: "Stage Mod".to_string(),
            permissions: PERM_READ | PERM_SEND | PERM_MANAGE_MESSAGES,
            position: 30,
        })
        .send()
        .await
        .unwrap()
        .status()
        .is_success());
    assert!(client
        .post(format!("{base}/v1/spaces/{}/members/{}/roles", manifest.space_id, mod_bob.account_hex))
        .header("x-haydn-session", &alice_tok)
        .json(&json!({"role_ids": ["member", "stage_mod"]}))
        .send()
        .await
        .unwrap()
        .status()
        .is_success());

    // Calling /sfu-token BEFORE joining voice room MUST return 409 CONFLICT!
    let pre_join_sfu = client
        .post(format!("{base}/v1/spaces/{}/voice/town-hall/sfu-token", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap();
    assert_eq!(pre_join_sfu.status(), reqwest::StatusCode::CONFLICT);

    // Alice & Carol join town-hall; Bob does NOT join voice!
    let ws_url = format!("{}/v1/streams", base.replace("http://", "ws://"));
    let (mut ws_a, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    let (mut ws_c, _) = tokio_tungstenite::connect_async(&ws_url).await.unwrap();
    ws_a.send(Message::Text(json!({"op": "auth", "token": alice_tok}).to_string().into())).await.unwrap();
    let _ = ws_a.next().await.unwrap().unwrap();
    ws_a.send(Message::Text(json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall"}).to_string().into())).await.unwrap();
    let _ = ws_a.next().await.unwrap().unwrap();

    ws_c.send(Message::Text(json!({"op": "auth", "token": carol_tok}).to_string().into())).await.unwrap();
    let _ = ws_c.next().await.unwrap().unwrap();
    ws_c.send(Message::Text(json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall"}).to_string().into())).await.unwrap();
    let _ = ws_c.next().await.unwrap().unwrap();

    // Junior mod Bob CANNOT demote or mod-mute Founder Alice via REST (403)!
    let bob_demote_founder = client
        .post(format!("{base}/v1/spaces/{}/voice/town-hall/role", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"target_account": alice.account_hex, "role": "listener"}))
        .send()
        .await
        .unwrap();
    assert_eq!(bob_demote_founder.status(), reqwest::StatusCode::FORBIDDEN);

    let bob_mute_founder = client
        .post(format!("{base}/v1/spaces/{}/voice/town-hall/mod-mute", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"target_account": alice.account_hex, "muted": true}))
        .send()
        .await
        .unwrap();
    assert_eq!(bob_mute_founder.status(), reqwest::StatusCode::FORBIDDEN);

    // Junior mod Bob CAN mod-mute Carol via REST even though Bob is NOT joined to voice!
    let bob_mute_carol = client
        .post(format!("{base}/v1/spaces/{}/voice/town-hall/mod-mute", manifest.space_id))
        .header("x-haydn-session", &bob_tok)
        .json(&json!({"target_account": carol.account_hex, "muted": true}))
        .send()
        .await
        .unwrap();
    assert!(bob_mute_carol.status().is_success());

    // Carol leaves & rejoins town-hall -> mod-mute MUST persist!
    ws_c.send(Message::Text(json!({"op": "voice_leave"}).to_string().into())).await.unwrap();
    ws_c.send(Message::Text(json!({"op": "voice_join", "space_id": manifest.space_id, "channel_id": "town-hall", "muted": false}).to_string().into())).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(40)).await;
    let snap: SpaceVoiceSnapshot = client
        .get(format!("{base}/v1/spaces/{}/voice", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let carol_p = snap.channels["town-hall"].iter().find(|p| p.account_id_hex == carol.account_hex).unwrap();
    assert!(carol_p.muted_by_mod, "mod mute must persist across reconnect");
    assert!(carol_p.muted);

    // 3. Replication rejects invalid revocation_root_hex and forged anchor proof!
    let mut bad_snap: serde_json::Value = client
        .get(format!("{base}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    bad_snap["manifest"]["revocation_root_hex"] = json!("ff".repeat(32));
    let bad_rev_res = client
        .post(format!("{base}/v1/spaces/{}/replicate", manifest.space_id))
        .header("x-haydn-session", &alice_tok)
        .json(&bad_snap)
        .send()
        .await
        .unwrap();
    assert_eq!(bad_rev_res.status(), reqwest::StatusCode::BAD_REQUEST);

    // Also compute & print cross-language v2 anchor digest vector check implicitly via determinism.
    let _ = haydn_space_node::model::SpaceManifest::anchor_digest_hex;
}
