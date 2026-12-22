//! Comprehensive HTTP contract & security negative-path unit tests for `haydn-relay`.

use base64::Engine as _;
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_relay::{origin_scoped_target, router, RelayConfig, RelayState};
use std::net::SocketAddr;
use std::time::{SystemTime, UNIX_EPOCH};
use tempfile::tempdir;

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

fn sign_header(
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
        .expect("sign request");
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&proof).unwrap())
}

#[tokio::test]
async fn relay_health_statement_tamper_and_invite_auth_guards() {
    let dir = tempdir().expect("tempdir");
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://{addr}");
    let public_origin = addr.to_string();

    let mut cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-unit-relay");
    cfg.public_origin = public_origin.clone();
    let state = RelayState::open(cfg).unwrap();
    let server = tokio::spawn(async move {
        axum::serve(
            listener,
            router(state).into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .ok();
    });

    let client = reqwest::Client::new();

    // 1. /v1/health contract
    let health: serde_json::Value = client
        .get(format!("{base_url}/v1/health"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(health["ok"], true);
    assert_eq!(health["operator"], "haydn-unit-relay");
    assert_eq!(health["deployment"], hex::encode(HAYDN_DEPLOYMENT_BETA_V1));

    // 2. Unknown account returns 404
    let missing_acct = "ff".repeat(32);
    let r404 = client
        .get(format!("{base_url}/v1/accounts/{missing_acct}/statements/latest"))
        .send()
        .await
        .unwrap();
    assert_eq!(r404.status().as_u16(), 404);

    // 3. Tampered statement signature is rejected (400)
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x33u8; 64]).unwrap();
    let device = DeviceIdentity::generate().unwrap();
    let stmt = root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![device.authorization()])
        .unwrap();
    let acct_hex = hex::encode(stmt.account_id());

    let mut bad_stmt: serde_json::Value = serde_json::to_value(&stmt).unwrap();
    bad_stmt["revision"] = serde_json::json!(99);
    let r_bad = client
        .post(format!("{base_url}/v1/accounts/{acct_hex}/statements"))
        .json(&bad_stmt)
        .send()
        .await
        .unwrap();
    assert!(
        r_bad.status().is_client_error(),
        "expected 4xx on tampered statement, got {}",
        r_bad.status()
    );

    // Publish genuine statement -> 200/201
    let r_ok = client
        .post(format!("{base_url}/v1/accounts/{acct_hex}/statements"))
        .header("content-type", "application/json")
        .body(serde_json::to_vec(&stmt).unwrap())
        .send()
        .await
        .unwrap();
    assert!(r_ok.status().is_success());

    // 4. Unauthenticated invite creation (no X-Haydn-Proof) is rejected (401/403)
    let invite_body = serde_json::to_vec(&serde_json::json!({
        "token": "ab".repeat(16),
        "creator_account": acct_hex,
        "creator_display_name": "Alice",
        "creator_offer_json": "{}",
        "expires_at_ms": (now_secs() + 3600) * 1000,
    }))
    .unwrap();
    let r_unauth = client
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .body(invite_body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(r_unauth.status().as_u16(), 401);

    // 5. Wrong-origin proof is rejected (401/403)
    let wrong_origin_proof =
        sign_header("evil.example:443", &device, &stmt, "POST", "/v1/invites", &invite_body);
    let r_wrong_origin = client
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", wrong_origin_proof)
        .body(invite_body.clone())
        .send()
        .await
        .unwrap();
    assert!(
        r_wrong_origin.status().as_u16() == 401 || r_wrong_origin.status().as_u16() == 403,
        "expected 401/403 for wrong-origin proof, got {}",
        r_wrong_origin.status()
    );

    // 6. Genuine origin-bound proof creates invite cleanly, and unknown invite preview returns 404
    let good_proof =
        sign_header(&public_origin, &device, &stmt, "POST", "/v1/invites", &invite_body);
    let r_created = client
        .post(format!("{base_url}/v1/invites"))
        .header("content-type", "application/json")
        .header("x-haydn-proof", good_proof)
        .body(invite_body)
        .send()
        .await
        .unwrap();
    assert!(r_created.status().is_success());

    let r_missing_invite = client
        .get(format!("{base_url}/v1/invites/{}", "cd".repeat(16)))
        .send()
        .await
        .unwrap();
    assert_eq!(r_missing_invite.status().as_u16(), 404);

    server.abort();
}
