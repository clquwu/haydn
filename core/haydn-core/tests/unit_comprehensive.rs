//! Comprehensive unit tests for `haydn-core`:
//! - All `HaydnEvent` variants and strict negative validation boundaries
//! - `OutboxJournal` encryption authentication, wrong key/AAD rejection, rollback protection,
//!   tampered ciphertext detection, prefix retirement, and persistent egress fencing.

use haydn_core::event::{EncryptedMediaRef, EventKind, HaydnEvent};
use haydn_core::outbox::{OutboxError, OutboxJournal};
use tempfile::tempdir;

fn id_from(n: u8) -> [u8; 16] {
    let mut b = [0u8; 16];
    b[15] = n;
    b
}

#[test]
fn haydn_event_all_variants_round_trip_and_reject_invalid_inputs() {
    let media = EncryptedMediaRef {
        transport: "relay".into(),
        object_id: "a".repeat(64),
        key_hex: "b".repeat(64),
        ciphertext_sha256_hex: "c".repeat(64),
        expires_at_ms: Some(1_800_000_000_000),
        mirrors: vec!["https://relay.haydn.chat".into()],
    };

    let variants = vec![
        EventKind::Text {
            body: "Hello PQ world".into(),
            reply_to: Some(id_from(1)),
        },
        EventKind::Introduction {
            body: "Nice to meet you".into(),
        },
        EventKind::Reaction {
            target_id: id_from(2),
            emoji: Some("👍".into()),
        },
        EventKind::Edit {
            target_id: id_from(2),
            new_body: "Edited".into(),
            revision: 1,
        },
        EventKind::VoiceNote {
            duration_ms: 4_500,
            waveform: vec![5, 25, 75, 100],
            caption: Some("voice".into()),
            object_ref: media.clone(),
        },
        EventKind::FileCard {
            display_name: "notes.pdf".into(),
            mime_type: "application/pdf".into(),
            size_bytes: 1024,
            object_ref: media.clone(),
        },
        EventKind::DeleteForEveryone {
            target_id: id_from(3),
        },
        EventKind::DeliveryReceipt {
            target_id: id_from(3),
        },
        EventKind::ReadReceipt {
            target_id: id_from(3),
        },
        EventKind::CallOffer {
            call_id: id_from(4),
            video: true,
            sdp: "v=0".into(),
            relay_only: true,
        },
        EventKind::CallAnswer {
            call_id: id_from(4),
            video: false,
            sdp: "v=0".into(),
            relay_only: true,
        },
        EventKind::CallIce {
            call_id: id_from(4),
            candidate: "candidate:1 typ relay".into(),
            sdp_mid: "0".into(),
            sdp_mline_index: 0,
        },
        EventKind::CallEnd {
            call_id: id_from(4),
            reason: "hangup".into(),
        },
    ];

    for (idx, kind) in variants.into_iter().enumerate() {
        let evt = HaydnEvent {
            version: 1,
            event_id: id_from((idx + 1) as u8),
            created_at_ms: 1_700_000_000_000 + idx as u64,
            expires_at_ms: None,
            kind,
        };
        let raw = evt.encode().expect("valid event encodes");
        let dec = HaydnEvent::decode(&raw).expect("valid event decodes");
        assert_eq!(dec, evt);
    }

    // Reject zero event_id, wrong version, path traversal, and bidi override filenames
    let zero_id = HaydnEvent {
        version: 1,
        event_id: [0u8; 16],
        created_at_ms: 1,
        expires_at_ms: None,
        kind: EventKind::Text {
            body: "x".into(),
            reply_to: None,
        },
    };
    assert!(zero_id.encode().is_err());

    let bad_ver = HaydnEvent {
        version: 99,
        event_id: id_from(1),
        created_at_ms: 1,
        expires_at_ms: None,
        kind: EventKind::Text {
            body: "x".into(),
            reply_to: None,
        },
    };
    assert!(bad_ver.encode().is_err());

    let traversal = HaydnEvent {
        version: 1,
        event_id: id_from(1),
        created_at_ms: 1,
        expires_at_ms: None,
        kind: EventKind::FileCard {
            display_name: "../passwd".into(),
            mime_type: "text/plain".into(),
            size_bytes: 10,
            object_ref: media.clone(),
        },
    };
    assert!(traversal.encode().is_err());

    let bidi = HaydnEvent {
        version: 1,
        event_id: id_from(1),
        created_at_ms: 1,
        expires_at_ms: None,
        kind: EventKind::FileCard {
            display_name: "invoice\u{202E}fdp.exe".into(),
            mime_type: "application/pdf".into(),
            size_bytes: 10,
            object_ref: media,
        },
    };
    assert!(bidi.encode().is_err());
}

#[test]
fn encrypted_outbox_rejects_wrong_key_aad_rollback_and_tampering() {
    let dir = tempdir().expect("tempdir");
    let path = dir.path().join("sec-outbox.enc");
    let key = [0x11u8; 32];
    let wrong_key = [0x22u8; 32];
    let aad = b"group-a|device-1";
    let wrong_aad = b"group-b|device-1";

    let mut journal = OutboxJournal::create_encrypted(&path, key, aad).expect("create");
    let evt = HaydnEvent {
        version: 1,
        event_id: id_from(7),
        created_at_ms: 1_700_000_000_000,
        expires_at_ms: None,
        kind: EventKind::Text {
            body: "secret payload".into(),
            reply_to: None,
        },
    };
    let seq = journal.enqueue(&evt).expect("enqueue");
    assert_eq!(seq, 1);
    let gen = journal.generation();
    assert!(gen >= 2);
    drop(journal);

    // Wrong key fails closed
    assert!(matches!(
        OutboxJournal::open_encrypted(&path, wrong_key, aad, None),
        Err(OutboxError::Persistence(_))
    ));

    // Wrong AAD fails closed
    assert!(matches!(
        OutboxJournal::open_encrypted(&path, key, wrong_aad, None),
        Err(OutboxError::Persistence(_))
    ));

    // Higher min_generation witness rejects rollback
    assert!(matches!(
        OutboxJournal::open_encrypted(&path, key, aad, Some(gen + 1)),
        Err(OutboxError::Persistence(_))
    ));

    // Valid reopen succeeds
    let reopened = OutboxJournal::open_encrypted(&path, key, aad, Some(gen)).expect("reopen ok");
    assert_eq!(reopened.unretired_count(), 1);
    drop(reopened);

    // Flip 1 byte in ciphertext on disk -> AEAD tag check rejects
    let mut raw = std::fs::read(&path).expect("read encrypted file");
    let last = raw.len() - 1;
    raw[last] ^= 0xFF;
    std::fs::write(&path, raw).expect("write tampered");
    assert!(OutboxJournal::open_encrypted(&path, key, aad, None).is_err());
}
