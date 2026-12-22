use haydn_quil_client::filter::filter_for_address;
use haydn_quil_client::identity::{verify_handshake_binding, FalconPeerIdentity};
use haydn_quil_client::pqnoise::{
    dispatch_inbox_put_pqnoise, is_loopback_addr, PqNoiseChannel,
};
use haydn_quil_client::proto::{
    InboxMessage, InboxMessagePut, InboxMessageRequest, PATH_PUT_INBOX_MESSAGE,
};
use tokio::net::TcpListener;

#[test]
fn dispatch_filter_is_deterministic_and_respects_leading_byte_shortcut() {
    let mut addr = [0x22u8; 32];
    let f1 = filter_for_address(&addr);
    let f2 = filter_for_address(&addr);
    assert_eq!(f1, f2);
    assert!(f1[0] < f1[1] && f1[1] < f1[2]);

    // Spec shortcut: leading byte > 0x3f or all-zero returns [0, 0, 0].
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

#[tokio::test]
async fn pqnoise_dispatch_blocks_public_addr_without_opt_in_and_succeeds_on_loopback() {
    assert!(is_loopback_addr("127.0.0.1:8340"));
    assert!(is_loopback_addr("localhost:8340"));
    assert!(!is_loopback_addr("203.0.113.10:8340"));

    // Safety gate: non-loopback rejected immediately without dialing!
    let blocked = dispatch_inbox_put_pqnoise("203.0.113.10:8340", None, false, b"frame").await;
    assert!(blocked.is_err());

    // Live loopback PQNoise mock node!
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server_id = FalconPeerIdentity::generate();
    let expected_peer_id = server_id.peer_id_base58().to_string();

    let server_task = tokio::spawn(async move {
        let (stream, _) = listener.accept().await.unwrap();
        let mut ch = PqNoiseChannel::accept_with_kem::<
            clatter::crypto::kem::rust_crypto_ml_kem::MlKem1024,
        >(stream, &server_id)
        .await
        .unwrap();
        let req = ch.recv_encrypted().await.unwrap();
        let path_len = u32::from_be_bytes(req[0..4].try_into().unwrap()) as usize;
        let path = std::str::from_utf8(&req[4..4 + path_len]).unwrap();
        assert_eq!(path, PATH_PUT_INBOX_MESSAGE);
        let body_off = 4 + path_len;
        let body_len = u32::from_be_bytes(req[body_off..body_off + 4].try_into().unwrap()) as usize;
        let body = &req[body_off + 4..body_off + 4 + body_len];
        assert_eq!(body, b"test-inbox-put-frame");
        ch.send_encrypted(b"OK").await.unwrap();
    });

    let receipt = dispatch_inbox_put_pqnoise(
        &addr.to_string(),
        Some(&expected_peer_id),
        false,
        b"test-inbox-put-frame",
    )
    .await
    .unwrap();
    assert_eq!(receipt.len(), 16);
    server_task.await.unwrap();
}
