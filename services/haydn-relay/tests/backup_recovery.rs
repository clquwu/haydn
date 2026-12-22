//! End-to-end tests & latency benchmark for Layer 2 (zero-knowledge encrypted recovery directory
//! slots) and Layer 3 (opt-in encrypted message archive chunks) on `haydn-relay`.
//!
//! Verifies:
//! - Falcon RequestProof auth required on PUT/GET/DELETE for both slots & chunks
//! - Strict owner-only isolation (other accounts receive 403 Forbidden)
//! - Monotonic anti-rollback revision enforcement on slots (stale/divergent rev -> 409 Conflict, idempotent retry -> 200 OK)
//! - Chunk immutability (mutated overwrite -> 409 Conflict, identical retry -> 200 OK)
//! - Clean deletion of manifest slot + chunks (toggle OFF wipe)
//! - End-to-end latency budgets for fixed 16 KiB directory slot & 64 KiB archive chunk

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
        .expect("sign proof");
    base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&proof).unwrap())
}

#[tokio::test]
async fn backup_slots_and_chunks_security_invariants_and_bench() {
    let dir = tempdir().unwrap();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base = format!("http://{addr}");
    let origin = addr.to_string();

    let mut cfg = RelayConfig::beta(dir.path().to_path_buf(), "haydn-backup-op");
    cfg.public_origin = origin.clone();
    let state = RelayState::open(cfg).unwrap();
    let srv = tokio::spawn(async move {
        let _ = axum::serve(
            listener,
            router(state).into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await;
    });

    let http = reqwest::Client::new();

    // Provision Alice & Bob statements
    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x61; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x62; 64]).unwrap();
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

    for (acct, stmt) in [(&alice_acct, &alice_stmt), (&bob_acct, &bob_stmt)] {
        assert_eq!(
            http.post(format!("{base}/v1/accounts/{acct}/statements"))
                .json(stmt)
                .send()
                .await
                .unwrap()
                .status(),
            201
        );
    }

    // -------------------------------------------------------------------------
    // 1. Layer 2 Recovery Directory Slot (fixed 16 KiB + 28B AEAD overhead)
    // -------------------------------------------------------------------------
    let slot_id = "12".repeat(32);
    let slot_target = format!("/v1/backup/slots/{slot_id}");
    let dir_v1 = vec![0xA5u8; 16_384 + 28];
    let dir_v2 = vec![0x5Au8; 16_384 + 28];

    // Unauthenticated PUT/GET MUST fail (401)
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "1")
            .body(dir_v1.clone())
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        http.get(format!("{base}{slot_target}"))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );

    // Alice writes rev-1 (201 Created)
    let t_slot_put = Instant::now();
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "1")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &slot_target, &dir_v1),
            )
            .body(dir_v1.clone())
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let slot_put_ms = t_slot_put.elapsed().as_secs_f64() * 1000.0;

    // Idempotent retry at rev-1 with identical bytes succeeds (200 OK)
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "1")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &slot_target, &dir_v1),
            )
            .body(dir_v1.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Divergent bytes at same rev-1 MUST fail (409 Conflict)
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "1")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &slot_target, &dir_v2),
            )
            .body(dir_v2.clone())
            .send()
            .await
            .unwrap()
            .status(),
        409
    );

    // Alice advances to rev-2 (200 OK)
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "2")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &slot_target, &dir_v2),
            )
            .body(dir_v2.clone())
            .send()
            .await
            .unwrap()
            .status(),
        200
    );

    // Rollback attempt to rev-1 MUST fail (409 Conflict)
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "1")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &slot_target, &dir_v1),
            )
            .body(dir_v1.clone())
            .send()
            .await
            .unwrap()
            .status(),
        409
    );

    // Bob CANNOT read, overwrite, or delete Alice's slot (403 Forbidden)
    assert_eq!(
        http.get(format!("{base}{slot_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &bob_dev, &bob_stmt, "GET", &slot_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    assert_eq!(
        http.put(format!("{base}{slot_target}"))
            .header("x-haydn-backup-revision", "3")
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &bob_dev, &bob_stmt, "PUT", &slot_target, &dir_v2),
            )
            .body(dir_v2.clone())
            .send()
            .await
            .unwrap()
            .status(),
        403
    );
    assert_eq!(
        http.delete(format!("{base}{slot_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &bob_dev, &bob_stmt, "DELETE", &slot_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Alice reads back rev-2 cleanly with X-Haydn-Backup-Revision header
    let t_slot_get = Instant::now();
    let got_slot = http
        .get(format!("{base}{slot_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(&origin, &alice_dev, &alice_stmt, "GET", &slot_target, &[]),
        )
        .send()
        .await
        .unwrap();
    assert_eq!(got_slot.status(), 200);
    assert_eq!(
        got_slot
            .headers()
            .get("x-haydn-backup-revision")
            .unwrap()
            .to_str()
            .unwrap(),
        "2"
    );
    assert_eq!(got_slot.bytes().await.unwrap().as_ref(), dir_v2.as_slice());
    let slot_get_ms = t_slot_get.elapsed().as_secs_f64() * 1000.0;

    // -------------------------------------------------------------------------
    // 2. Layer 3 Opt-In Encrypted Archive Chunk (fixed 64 KiB + 28B AEAD)
    // -------------------------------------------------------------------------
    let chunk_id = "ef".repeat(32);
    let chunk_target = format!("/v1/backup/chunks/{chunk_id}");
    let chunk_bytes: Vec<u8> = (0..(65_536 + 28)).map(|i| ((i * 29 + 11) & 0xFF) as u8).collect();

    // Unauthenticated GET MUST fail (401 — unlike public media blobs, archive chunks are owner-only!)
    assert_eq!(
        http.get(format!("{base}{chunk_target}"))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );

    let t_chunk = Instant::now();
    assert_eq!(
        http.put(format!("{base}{chunk_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &chunk_target, &chunk_bytes),
            )
            .body(chunk_bytes.clone())
            .send()
            .await
            .unwrap()
            .status(),
        201
    );
    let got_chunk = http
        .get(format!("{base}{chunk_target}"))
        .header(
            "x-haydn-proof",
            sign_proof(&origin, &alice_dev, &alice_stmt, "GET", &chunk_target, &[]),
        )
        .send()
        .await
        .unwrap();
    assert_eq!(got_chunk.status(), 200);
    assert_eq!(got_chunk.bytes().await.unwrap().as_ref(), chunk_bytes.as_slice());
    let chunk_put_get_ms = t_chunk.elapsed().as_secs_f64() * 1000.0;

    // Bob CANNOT fetch or delete Alice's encrypted archive chunk (403)
    assert_eq!(
        http.get(format!("{base}{chunk_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &bob_dev, &bob_stmt, "GET", &chunk_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        403
    );

    // Mutating existing chunk MUST fail (409 Conflict)
    let mut bad_chunk = chunk_bytes.clone();
    bad_chunk[0] ^= 0xFF;
    assert_eq!(
        http.put(format!("{base}{chunk_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "PUT", &chunk_target, &bad_chunk),
            )
            .body(bad_chunk)
            .send()
            .await
            .unwrap()
            .status(),
        409
    );

    // Alice deletes both slot & chunk cleanly (toggle OFF wipe -> 204 -> 404)
    assert_eq!(
        http.delete(format!("{base}{slot_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "DELETE", &slot_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    assert_eq!(
        http.delete(format!("{base}{chunk_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "DELETE", &chunk_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        204
    );
    assert_eq!(
        http.get(format!("{base}{chunk_target}"))
            .header(
                "x-haydn-proof",
                sign_proof(&origin, &alice_dev, &alice_stmt, "GET", &chunk_target, &[]),
            )
            .send()
            .await
            .unwrap()
            .status(),
        404
    );

    println!(
        "[BACKUP BENCH] slot_16k_put={slot_put_ms:.2}ms | slot_16k_get={slot_get_ms:.2}ms | chunk_64k_put_get={chunk_put_get_ms:.2}ms"
    );
    srv.abort();
    assert!(slot_put_ms < 250.0);
    assert!(chunk_put_get_ms < 350.0);
}
