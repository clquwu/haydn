//! Integration tests for 2x identical support servers (`op1` + `op2`) with
//! per-component partial failover (`docs/QUILIBRIUM-BETA-INFRA.md`) and relay security hardening:
//!
//! 1. `GET /v1/health` advertises granular `services: { edge, quil_anchor, sia, turn, wake }`.
//! 2. Unprovisioned `RelayConfig::beta` disables `services.turn` and returns `503` (Audit M-09).
//! 3. Disabling `sia` on `op1` makes `/v1/blobs/*` return `503` ONLY on `op1`, while `op1`'s
//!    `turn`, `quil_anchor`, and `edge` stay `200`, and `op2`'s `sia` serves blobs cleanly.
//! 4. Disabling `turn` on `op2` returns `503` on `op2` TURN while `op1` issues fresh CSPRNG TURN creds.
//! 5. Disabling `quil_anchor` on `op1` returns `503` on statements & handles while `op2` serves them.
//! 6. Conflicting blob overwrite returns `409 Conflict`, identical re-upload returns `200 OK` (Audit M-04).

use base64::Engine as _;
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::event::{EncryptedMediaRef, EventKind, HaydnEvent};
use haydn_relay::{operator_scoped_target, router, RelayConfig, RelayState, SubsystemHealth};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

fn proof_hdr(
    op_name: &str,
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
    let scoped = operator_scoped_target(op_name, target);
    let p = dev.request(stmt, method, &scoped, body, now).unwrap();
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&p).unwrap())
}

async fn spawn_node(
    cfg: RelayConfig,
) -> (String, Arc<RelayState>, tokio::task::JoinHandle<()>) {
    let state = RelayState::open(cfg).unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = router(state.clone());
    let task = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    (format!("http://{addr}"), state, task)
}

#[test]
fn encrypted_media_ref_mirrors_and_strict_validation() {
    let valid_ref = EncryptedMediaRef {
        transport: "sia".into(),
        object_id: "ab".repeat(32),
        key_hex: "cd".repeat(32),
        ciphertext_sha256_hex: "ef".repeat(32),
        expires_at_ms: Some(1_800_000_000_000),
        mirrors: vec![
            "https://op1.haydn.example".into(),
            "https://op2.haydn.example".into(),
        ],
    };
    let ev = HaydnEvent {
        version: 1,
        event_id: [7u8; 16],
        created_at_ms: 1_765_970_000_000,
        expires_at_ms: None,
        kind: EventKind::VoiceNote {
            duration_ms: 4200,
            waveform: vec![10, 40, 80, 30],
            object_ref: valid_ref.clone(),
            caption: None,
        },
    };
    let encoded = ev.encode().unwrap();
    let decoded = HaydnEvent::decode(&encoded).unwrap();
    assert_eq!(decoded, ev);

    // Path traversal display_name rejected (Audit M-01 / M-06)
    let bad_file = HaydnEvent {
        version: 1,
        event_id: [8u8; 16],
        created_at_ms: 1_765_970_000_000,
        expires_at_ms: None,
        kind: EventKind::FileCard {
            display_name: "../../evil.apk".into(),
            mime_type: "application/octet-stream".into(),
            size_bytes: 128,
            object_ref: valid_ref.clone(),
        },
    };
    assert!(bad_file.encode().is_err());

    // Oversized waveform rejected
    let bad_wave = HaydnEvent {
        version: 1,
        event_id: [9u8; 16],
        created_at_ms: 1_765_970_000_000,
        expires_at_ms: None,
        kind: EventKind::VoiceNote {
            duration_ms: 2000,
            waveform: vec![1u8; 300],
            object_ref: valid_ref,
            caption: None,
        },
    };
    assert!(bad_wave.encode().is_err());
}

#[tokio::test]
async fn two_identical_operators_partial_component_failover_and_blob_conflict() {
    let dir1 = tempfile::tempdir().unwrap();
    let dir2 = tempfile::tempdir().unwrap();
    let dir_unprov = tempfile::tempdir().unwrap();

    // Unprovisioned beta config MUST disable TURN and return 503 (Audit M-09)
    let (unprov_url, _unprov_state, unprov_task) =
        spawn_node(RelayConfig::beta(dir_unprov.path().to_path_buf(), "haydn-unprov")).await;
    let http = reqwest::Client::new();
    let unprov_health: serde_json::Value = http
        .get(format!("{unprov_url}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(unprov_health["services"]["turn"], false);
    assert_eq!(
        http.get(format!("{unprov_url}/v1/turn/credentials"))
            .send()
            .await
            .unwrap()
            .status(),
        503
    );
    unprov_task.abort();

    // Bring up 2 identical provisioned operators: op1 + op2
    let cfg1 = RelayConfig::beta(dir1.path().to_path_buf(), "haydn-op1").with_turn(
        "op1-unique-turn-secret-aaaa",
        vec!["turns:op1.haydn.example:5349?transport=tcp".into()],
    );
    let cfg2 = RelayConfig::beta(dir2.path().to_path_buf(), "haydn-op2").with_turn(
        "op2-unique-turn-secret-bbbb",
        vec!["turns:op2.haydn.example:5349?transport=tcp".into()],
    );
    let (op1_url, op1_state, op1_task) = spawn_node(cfg1).await;
    let (op2_url, op2_state, op2_task) = spawn_node(cfg2).await;

    // Simulate PARTIAL failure:
    // - op1 loses Sia renterd ONLY (edge, quil_anchor, turn, wake remain healthy)
    // - op2 loses TURN ONLY (edge, quil_anchor, sia, wake remain healthy)
    op1_state.set_subsystem_health(SubsystemHealth {
        edge: true,
        quil_anchor: true,
        sia: false,
        turn: true,
        wake: true,
    });
    op2_state.set_subsystem_health(SubsystemHealth {
        edge: true,
        quil_anchor: true,
        sia: true,
        turn: false,
        wake: true,
    });

    // Verify /v1/health reports per-component state accurately
    let h1: serde_json::Value = http
        .get(format!("{op1_url}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let h2: serde_json::Value = http
        .get(format!("{op2_url}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(h1["ok"], true);
    assert_eq!(h1["services"]["sia"], false);
    assert_eq!(h1["services"]["turn"], true);
    assert_eq!(h2["ok"], true);
    assert_eq!(h2["services"]["sia"], true);
    assert_eq!(h2["services"]["turn"], false);

    // Publish caller AccountStatement on both op1 & op2 (op1 quil_anchor is healthy at start)
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x44; 64]).unwrap();
    let dev = DeviceIdentity::generate().unwrap();
    let stmt = root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![dev.authorization()])
        .unwrap();
    let acct_hex = hex::encode(root.account_id());
    assert_eq!(
        http.post(format!("{op1_url}/v1/accounts/{acct_hex}/statements"))
            .json(&stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    assert_eq!(
        http.post(format!("{op2_url}/v1/accounts/{acct_hex}/statements"))
            .json(&stmt)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );

    // 1. Sia blob upload fails with 503 on op1, succeeds with 201 on op2!
    let blob_id = "12".repeat(32);
    let blob_target = format!("/v1/blobs/{blob_id}");
    let blob_bytes = b"encrypted-voice-note-ciphertext-for-op2".to_vec();
    let op1_blob_proof = proof_hdr("haydn-op1", &dev, &stmt, "PUT", &blob_target, &blob_bytes);
    // Cross-operator replay test (Audit Neon H-07 / Codex R2-M06): op1 proof MUST be rejected by op2 (401)!
    assert_eq!(
        http.put(format!("{op2_url}{blob_target}"))
            .header("x-haydn-proof", &op1_blob_proof)
            .body(blob_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        http.put(format!("{op1_url}{blob_target}"))
            .header("x-haydn-proof", &op1_blob_proof)
            .body(blob_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        503
    );
    assert_eq!(
        http.put(format!("{op2_url}{blob_target}"))
            .header("x-haydn-proof", proof_hdr("haydn-op2", &dev, &stmt, "PUT", &blob_target, &blob_bytes))
            .body(blob_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    // Idempotent re-upload returns 200 OK; conflicting content returns 409 Conflict (Audit M-04)
    assert_eq!(
        http.put(format!("{op2_url}{blob_target}"))
            .header("x-haydn-proof", proof_hdr("haydn-op2", &dev, &stmt, "PUT", &blob_target, &blob_bytes))
            .body(blob_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    let tampered = b"tampered-different-ciphertext".to_vec();
    assert_eq!(
        http.put(format!("{op2_url}{blob_target}"))
            .header("x-haydn-proof", proof_hdr("haydn-op2", &dev, &stmt, "PUT", &blob_target, &tampered))
            .body(tampered)
            .send()
            .await
            .unwrap()
            .status(),
        409
    );

    // 2. TURN credentials succeed on op1 (with 32-char CSPRNG hex tag!) and return 503 on op2!
    let t1: serde_json::Value = http
        .get(format!("{op1_url}/v1/turn/credentials"))
        .header("x-haydn-proof", proof_hdr("haydn-op1", &dev, &stmt, "GET", "/v1/turn/credentials", &[]))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let tag1 = t1["username"].as_str().unwrap().split(':').nth(1).unwrap();
    assert_eq!(tag1.len(), 32);
    assert_eq!(
        http.get(format!("{op2_url}/v1/turn/credentials"))
            .header("x-haydn-proof", proof_hdr("haydn-op2", &dev, &stmt, "GET", "/v1/turn/credentials", &[]))
            .send()
            .await
            .unwrap()
            .status(),
        503
    );

    // 3. Quilibrium anchor partial failure: disable quil_anchor on op1 -> 503 on statements, op2 succeeds!
    op1_state.set_subsystem_health(SubsystemHealth {
        edge: true,
        quil_anchor: false,
        sia: false,
        turn: true,
        wake: true,
    });
    let root2 = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x55; 64]).unwrap();
    let dev2 = DeviceIdentity::generate().unwrap();
    let stmt2 = root2
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![dev2.authorization()])
        .unwrap();
    let acct2_hex = hex::encode(root2.account_id());

    assert_eq!(
        http.post(format!("{op1_url}/v1/accounts/{acct2_hex}/statements"))
            .json(&stmt2)
            .send()
            .await
            .unwrap()
            .status(),
        503
    );
    assert_eq!(
        http.post(format!("{op2_url}/v1/accounts/{acct2_hex}/statements"))
            .json(&stmt2)
            .send()
            .await
            .unwrap()
            .status(),
        201
    );

    // Meanwhile op1's TURN is STILL healthy even with both sia & quil_anchor down!
    assert_eq!(
        http.get(format!("{op1_url}/v1/turn/credentials"))
            .header("x-haydn-proof", proof_hdr("haydn-op1", &dev, &stmt, "GET", "/v1/turn/credentials", &[]))
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    op1_task.abort();
    op2_task.abort();
}
