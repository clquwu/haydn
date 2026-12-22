//! Performance benchmark tests for Haydn core post-quantum identity, introduction offers,
//! event codec, and crash-safe encrypted outbox persistence.
//!
//! Run with `--nocapture` to inspect exact timings:
//! `cargo test -p haydn-core --test perf_benchmarks -- --nocapture`

use coppice_client::account::DeviceAccount;
use coppice_client::identity::introduction::{IntroductionAccount, IntroductionInbox};
use coppice_client::identity::AccountIdentity;
use coppice_client::MemoryStore;
use haydn_core::constants::{HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::event::{EventKind, HaydnEvent};
use haydn_core::outbox::OutboxJournal;
use std::time::Instant;
use tempfile::tempdir;

#[test]
fn bench_account_keygen_and_introduction_offers_1_vs_16() {
    let seed = [0x42u8; 64];

    // 1. Account root derivation + device identity + rev-1 enrollment statement + verify
    let t0 = Instant::now();
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &seed).expect("account root");
    let t_derive = t0.elapsed();

    let t1 = Instant::now();
    let mut device =
        DeviceAccount::create(&root, HAYDN_DEPLOYMENT_LOCAL_TEST_V1).expect("device account");
    let t_device = t1.elapsed();

    let t2 = Instant::now();
    let stmt = device.enrollment(&root, None).expect("rev-1 enrollment");
    device.observe(&stmt).expect("observe rev-1");
    let t_enroll = t2.elapsed();

    let t3 = Instant::now();
    stmt.verify(HAYDN_IDENTITY_NAMESPACE, &HAYDN_DEPLOYMENT_LOCAL_TEST_V1)
        .expect("statement verify");
    let t_verify = t3.elapsed();

    // 2. Compare offers_to_publish(count = 1) vs offers_to_publish(count = 16)
    let local = IntroductionAccount::new(&device, &stmt).expect("intro account");

    let mut inbox_single =
        IntroductionInbox::create(MemoryStore::default(), local).expect("create single inbox");
    let t4 = Instant::now();
    let one = inbox_single
        .offers_to_publish(local, 1, 1_700_000_000)
        .expect("single offer");
    let t_offer_1 = t4.elapsed();
    assert_eq!(one.len(), 1);

    let mut inbox_bulk =
        IntroductionInbox::create(MemoryStore::default(), local).expect("create bulk inbox");
    let t5 = Instant::now();
    let sixteen = inbox_bulk
        .offers_to_publish(local, 16, 1_700_000_000)
        .expect("sixteen offers");
    let t_offer_16 = t5.elapsed();
    assert_eq!(sixteen.len(), 16);

    // 3. Verify incremental stepping (mark slot 0 published -> count=2 generates ONLY slot 1)
    inbox_single
        .published(local, 0, one[0].offer.id(&stmt))
        .expect("mark slot 0 published");
    let t6 = Instant::now();
    let next_slot = inbox_single
        .offers_to_publish(local, 2, 1_700_000_002)
        .expect("incremental slot 1");
    let t_offer_inc = t6.elapsed();
    assert_eq!(next_slot.len(), 1);
    assert_eq!(next_slot[0].offer.slot, 1);

    // 4. Verify request signing throughput (10 Falcon HTTP request proofs)
    let t7 = Instant::now();
    for i in 0..10u64 {
        let proof = device
            .request(&stmt, "POST", "/v1/invites", b"{}", 1_700_000_000 + i)
            .expect("sign http proof");
        assert!(!proof.signature.is_empty());
    }
    let t_sign_10 = t7.elapsed();

    let speedup = t_offer_16.as_secs_f64() / t_offer_1.as_secs_f64().max(1e-6);
    println!(
        "[BENCH haydn-core] derive={:.2}ms | device_gen={:.2}ms | enroll+observe={:.2}ms | verify={:.2}ms | offers(1)={:.2}ms | offers(16)={:.2}ms | incremental(slot 1)={:.2}ms | 1-vs-16 speedup={:.1}x | sign_10={:.2}ms",
        t_derive.as_secs_f64() * 1000.0,
        t_device.as_secs_f64() * 1000.0,
        t_enroll.as_secs_f64() * 1000.0,
        t_verify.as_secs_f64() * 1000.0,
        t_offer_1.as_secs_f64() * 1000.0,
        t_offer_16.as_secs_f64() * 1000.0,
        t_offer_inc.as_secs_f64() * 1000.0,
        speedup,
        t_sign_10.as_secs_f64() * 1000.0,
    );

    assert!(
        t_offer_1 < t_offer_16,
        "expected offers_to_publish(1) ({t_offer_1:?}) < offers_to_publish(16) ({t_offer_16:?})"
    );
}

#[test]
fn bench_haydn_event_codec_and_encrypted_outbox() {
    let events: Vec<HaydnEvent> = (0..1_000u64)
        .map(|i| {
            let mut id = [0u8; 16];
            id[..8].copy_from_slice(&(i + 1).to_be_bytes());
            let mut prev = [0u8; 16];
            prev[..8].copy_from_slice(&i.max(1).to_be_bytes());
            HaydnEvent {
                version: 1,
                event_id: id,
                created_at_ms: 1_700_000_000_000 + i,
                expires_at_ms: None,
                kind: EventKind::Text {
                    body: format!("Post-quantum private message #{i} with UTF-8 café 🚀"),
                    reply_to: if i > 0 && i % 5 == 0 { Some(prev) } else { None },
                },
            }
        })
        .collect();

    let t0 = Instant::now();
    let encoded: Vec<Vec<u8>> = events.iter().map(|e| e.encode().expect("encode")).collect();
    let t_encode = t0.elapsed();

    let t1 = Instant::now();
    for (orig, raw) in events.iter().zip(encoded.iter()) {
        let dec = HaydnEvent::decode(raw).expect("decode");
        assert_eq!(dec.event_id, orig.event_id);
    }
    let t_decode = t1.elapsed();

    // Encrypted OutboxJournal persistence (50 encrypted save+reload cycles)
    let dir = tempdir().expect("tempdir");
    let path = dir.path().join("bench-outbox.enc");
    let key = [0x9Au8; 32];
    let aad = b"haydn-bench-outbox-v1";
    let mut journal = OutboxJournal::create_encrypted(&path, key, aad).expect("create encrypted");

    let t2 = Instant::now();
    for evt in events.iter().take(50) {
        journal.enqueue(evt).expect("enqueue + persist");
    }
    let t_save_50 = t2.elapsed();
    drop(journal);

    let t3 = Instant::now();
    let reloaded = OutboxJournal::open_encrypted(&path, key, aad, None).expect("reopen encrypted");
    let t_load = t3.elapsed();
    assert_eq!(reloaded.unretired_count(), 50);

    println!(
        "[BENCH haydn-core] encode_1000={:.2}ms | decode_1000={:.2}ms | outbox_save_50={:.2}ms ({:.2}ms/save) | outbox_load_50={:.2}ms",
        t_encode.as_secs_f64() * 1000.0,
        t_decode.as_secs_f64() * 1000.0,
        t_save_50.as_secs_f64() * 1000.0,
        (t_save_50.as_secs_f64() * 1000.0) / 50.0,
        t_load.as_secs_f64() * 1000.0,
    );

    assert!(t_encode.as_millis() < 2_000, "1000 encodes took {t_encode:?}");
    assert!(t_decode.as_millis() < 2_000, "1000 decodes took {t_decode:?}");
}
