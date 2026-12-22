//! End-to-end HTTP performance benchmarks for `haydn-relay` (health, statement publish/fetch,
//! invite create/preview).
//!
//! Run with `--nocapture` to inspect timings:
//! `cargo test -p haydn-relay --test perf_benchmarks -- --nocapture`

use base64::Engine as _;
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_relay::{origin_scoped_target, router, RelayConfig, RelayState};
use std::net::SocketAddr;
use std::time::{Instant, SystemTime, UNIX_EPOCH};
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
    let json = serde_json::to_vec(&proof).expect("serialize proof");
    base64::engine::general_purpose::STANDARD.encode(json)
}

#[tokio::test]
async fn bench_relay_http_hot_paths() {
    let dir = tempdir().expect("tempdir");
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind ephemeral port");
    let addr = listener.local_addr().expect("local addr");
    let base_url = format!("http://{addr}");
    let public_origin = addr.to_string();

    let mut cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-bench-relay");
    cfg.public_origin = public_origin.clone();
    let state = RelayState::open(cfg).expect("open relay state");
    let app = router(state);
    let server = tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .ok();
    });

    // Build real post-quantum account + rev-1 statement
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x55u8; 64]).unwrap();
    let device = DeviceIdentity::generate().unwrap();
    let stmt = root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![device.authorization()])
        .unwrap();
    let acct_hex = hex::encode(stmt.account_id());
    let stmt_bytes = serde_json::to_vec(&stmt).unwrap();

    let client = reqwest::Client::builder()
        .pool_max_idle_per_host(4)
        .build()
        .unwrap();

    // 1. 20x /v1/health (keep-alive)
    let t0 = Instant::now();
    for _ in 0..20 {
        let resp = client
            .get(format!("{base_url}/v1/health"))
            .send()
            .await
            .expect("health");
        assert!(resp.status().is_success());
    }
    let t_health_20 = t0.elapsed();

    // 2. Publish account statement + fetch latest
    let t1 = Instant::now();
    let stmt_target = format!("/v1/accounts/{acct_hex}/statements");
    let resp = client
        .post(format!("{base_url}{stmt_target}"))
        .header("content-type", "application/json")
        .body(stmt_bytes.clone())
        .send()
        .await
        .expect("publish statement");
    assert!(resp.status().is_success(), "publish status={}", resp.status());
    let t_pub_stmt = t1.elapsed();

    let t2 = Instant::now();
    let resp = client
        .get(format!("{base_url}{stmt_target}/latest"))
        .send()
        .await
        .expect("fetch latest statement");
    assert!(resp.status().is_success());
    let t_fetch_stmt = t2.elapsed();

    // 3. 10x Invite create + preview
    let t3 = Instant::now();
    for i in 0..10u32 {
        let tok = format!("{:032x}", i + 1);
        let body = serde_json::to_vec(&serde_json::json!({
            "token": tok,
            "creator_account": acct_hex,
            "creator_display_name": "BenchUser",
            "creator_offer_json": "{\"dummy\":\"offer\"}",
            "expires_at_ms": (now_secs() + 86_400) * 1000,
        }))
        .unwrap();
        let proof = sign_header(&public_origin, &device, &stmt, "POST", "/v1/invites", &body);
        let resp = client
            .post(format!("{base_url}/v1/invites"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof)
            .body(body)
            .send()
            .await
            .expect("create invite");
        assert!(resp.status().is_success(), "invite status={}", resp.status());

        let prev = client
            .get(format!("{base_url}/v1/invites/{tok}"))
            .send()
            .await
            .expect("preview invite");
        assert!(prev.status().is_success());
    }
    let t_invites_10 = t3.elapsed();

    println!(
        "[BENCH haydn-relay] health_20={:.2}ms ({:.2}ms/req) | pub_stmt={:.2}ms | fetch_stmt={:.2}ms | create+preview_10_invites={:.2}ms ({:.2}ms/pair)",
        t_health_20.as_secs_f64() * 1000.0,
        (t_health_20.as_secs_f64() * 1000.0) / 20.0,
        t_pub_stmt.as_secs_f64() * 1000.0,
        t_fetch_stmt.as_secs_f64() * 1000.0,
        t_invites_10.as_secs_f64() * 1000.0,
        (t_invites_10.as_secs_f64() * 1000.0) / 10.0,
    );

    server.abort();
    assert!(t_health_20.as_millis() < 2_000);
    assert!(t_invites_10.as_millis() < 5_000);
}
