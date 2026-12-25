use haydn_quil_client::filter::filter_for_address;
use haydn_quil_client::identity::{verify_handshake_binding, FalconPeerIdentity};
use haydn_quil_client::proto::{InboxMessage, InboxMessagePut, InboxMessageRequest};

#[test]
fn dispatch_filter_is_deterministic_and_respects_leading_byte_shortcut() {
    let mut addr = [0x22u8; 32];
    let f1 = filter_for_address(&addr);
    let f2 = filter_for_address(&addr);
    assert_eq!(f1, f2);
    assert!(f1[0] < f1[1] && f1[1] < f1[2]);

    // Leading byte > 0x3f or all-zero returns [0, 0, 0].
    addr[0] = 0x40;
    assert_eq!(filter_for_address(&addr), [0, 0, 0]);
    assert_eq!(filter_for_address(&[0u8; 32]), [0, 0, 0]);
    assert_eq!(filter_for_address(&[]), [0, 0, 0]);
}

#[test]
fn protobuf_inbox_message_and_request_roundtrip() {
    let msg = InboxMessage {
        address: vec![0x11; 32],
        timestamp: 1_797_600_000_123,
        ephemeral_public_key: vec![0x22; 16],
        message: b"manifest-anchor-payload".to_vec(),
    };
    let encoded = msg.encode();
    let decoded = InboxMessage::decode(&encoded).unwrap();
    assert_eq!(decoded, msg);

    let put = InboxMessagePut { message: msg };
    assert!(!put.encode().is_empty());

    let req = InboxMessageRequest {
        filter: vec![1, 2, 3],
        message_id: vec![],
        address: vec![],
        from_timestamp: 10,
        to_timestamp: 20,
    };
    assert!(!req.encode().is_empty());
}

#[test]
fn falcon_handshake_binding_verifies_and_rejects_tampered_hash() {
    let id = FalconPeerIdentity::generate();
    let pk_proto = id.public_key_protobuf();
    let hs_hash = [0x5Au8; 32];
    let sig = id.sign_handshake_hash(&hs_hash).unwrap();
    let peer_id = verify_handshake_binding(&pk_proto, &sig, &hs_hash).unwrap();
    assert!(peer_id.starts_with("Qm"));

    let wrong_hash = [0x5Bu8; 32];
    assert!(verify_handshake_binding(&pk_proto, &sig, &wrong_hash).is_err());
}

