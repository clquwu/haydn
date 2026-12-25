//! Against the real node software, on this computer only:
//! `HAYDN_QUIL_NODES="127.0.0.1:8340 127.0.0.1:8341" cargo test --test real_nodes -- --nocapture`

use haydn_quil_client::filter::random_dispatch_address;
use haydn_quil_client::identity::FalconPeerIdentity;
use haydn_quil_client::node::{Node, NodeError, MAX_MESSAGE};
use haydn_quil_client::proto::InboxMessage;
use std::time::{SystemTime, UNIX_EPOCH};

fn nodes() -> Vec<String> {
    let nodes: Vec<String> =
        std::env::var("HAYDN_QUIL_NODES").unwrap_or_default().split_whitespace().map(str::to_string).collect();
    assert!(nodes.iter().all(|node| node.starts_with("127.0.0.1:")), "only nodes on this computer");
    if nodes.is_empty() {
        println!("skipped: HAYDN_QUIL_NODES names no node");
    }
    nodes
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis() as u64
}

fn message(inbox: &[u8; 32], timestamp: u64, message: Vec<u8>) -> InboxMessage {
    InboxMessage { address: inbox.to_vec(), timestamp, message, ..Default::default() }
}

#[tokio::test]
async fn stores_and_reads_on_every_node() {
    for address in nodes() {
        let writer = Node::connect(&address, None, &FalconPeerIdentity::generate()).await.unwrap();
        let (inbox, other) = (random_dispatch_address(), random_dispatch_address());
        let first = now();
        // The largest that fits: address, time and message with their protobuf headers.
        let sizes = [0, 1, 1_200, MAX_MESSAGE - 34 - 7 - 4];
        for (index, size) in sizes.into_iter().enumerate() {
            writer.put(message(&inbox, first + index as u64, vec![7; size])).await.unwrap();
        }
        writer.put(message(&other, first, b"not mine".to_vec())).await.unwrap();

        // Somebody else, who knows nothing but the inbox.
        let reader = Node::connect(&address, None, &FalconPeerIdentity::generate()).await.unwrap();
        let read: Vec<usize> = reader.read(&inbox, 0).await.unwrap().iter().map(|m| m.message.len()).collect();
        assert_eq!(read, sizes);
        assert_eq!(reader.read(&inbox, first + 3).await.unwrap().len(), 1);
        assert!(reader.read(&random_dispatch_address(), 0).await.unwrap().is_empty());

        let too_long = writer.put(message(&inbox, first, vec![7; MAX_MESSAGE])).await;
        assert!(matches!(too_long, Err(NodeError::Refused(_))), "{too_long:?}");
        let too_old = writer.put(message(&inbox, first - 8 * 86_400_000, vec![7])).await;
        assert!(matches!(too_old, Err(NodeError::Refused(_))), "{too_old:?}");

        let impostor = Node::connect(&address, Some("QmNotThisNode"), &FalconPeerIdentity::generate()).await;
        assert!(matches!(impostor, Err(NodeError::Away(_))));
    }
}

#[tokio::test]
async fn reads_more_than_one_page_and_says_when_a_sender_is_out_of_room() {
    let Some(address) = nodes().into_iter().next_back() else { return };
    let inbox = random_dispatch_address();
    let start = now();
    let mut sent = 0;
    // Each identity may store 120 messages an hour.
    for _ in 0..10 {
        let writer = Node::connect(&address, None, &FalconPeerIdentity::generate()).await.unwrap();
        for _ in 0..120 {
            writer.put(message(&inbox, start + sent, sent.to_be_bytes().to_vec())).await.unwrap();
            sent += 1;
        }
        let one_more = writer.put(message(&inbox, start, vec![0])).await;
        assert!(matches!(one_more, Err(NodeError::Full(_))), "{one_more:?}");
    }
    let reader = Node::connect(&address, None, &FalconPeerIdentity::generate()).await.unwrap();
    let read: Vec<Vec<u8>> = reader.read(&inbox, 0).await.unwrap().into_iter().map(|m| m.message).collect();
    assert_eq!(read, (0..sent).map(|n| n.to_be_bytes().to_vec()).collect::<Vec<_>>());
}

#[tokio::test]
async fn nobody_there_is_not_a_refusal() {
    let away = Node::connect("127.0.0.1:9", None, &FalconPeerIdentity::generate()).await;
    assert!(matches!(away, Err(NodeError::Away(_))));
}
