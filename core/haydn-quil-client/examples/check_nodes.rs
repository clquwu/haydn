//! Before nodes go into the signed list: checks that each one answers as itself, takes a message from a stranger and gives
//! it back. Reads lines that begin with `address id` and prints those that did, fastest first.
//! It leaves one message of 100 random bytes on each, and they see this computer's IP address:
//!   cargo run --example check_nodes < nodes.txt > good.txt
//! What it prints can go in again some days later. Then it only looks whether the messages are still there.
use haydn_quil_client::filter::random_dispatch_address;
use haydn_quil_client::identity::FalconPeerIdentity;
use haydn_quil_client::node::Node;
use haydn_quil_client::proto::InboxMessage;
use std::io::BufRead;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

/// How long connecting took, and the inbox with the message.
async fn check(address: &str, id: &str, left_in: Option<&str>) -> Result<(u128, String), String> {
    let began = Instant::now();
    let node = Node::connect(address, Some(id), &FalconPeerIdentity::generate()).await.map_err(|why| why.to_string())?;
    let connected = began.elapsed().as_millis();
    if let Some(inbox) = left_in {
        let found = node.read(&from_hex(inbox).ok_or("not an inbox")?, 0).await.map_err(|why| why.to_string())?;
        return if found.is_empty() { Err("it lost the message".to_string()) } else { Ok((connected, inbox.to_string())) };
    }
    let inbox = random_dispatch_address();
    let timestamp = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis() as u64;
    let body: Vec<u8> = (0..4).flat_map(|_| random_dispatch_address()).take(100).collect();
    let message = InboxMessage { address: inbox.to_vec(), timestamp, message: body.clone(), ..Default::default() };
    node.put(message).await.map_err(|why| why.to_string())?;
    let found = node.read(&inbox, timestamp - 1).await.map_err(|why| why.to_string())?;
    let hex: String = inbox.iter().map(|byte| format!("{byte:02x}")).collect();
    found.iter().any(|message| message.message == body).then_some((connected, hex)).ok_or("it doesn't give the message back".to_string())
}

fn from_hex(text: &str) -> Option<[u8; 32]> {
    let bytes: Option<Vec<u8>> = (0..32).map(|at| u8::from_str_radix(text.get(2 * at..2 * at + 2)?, 16).ok()).collect();
    bytes?.try_into().ok()
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let lines: Vec<String> = std::io::stdin().lock().lines().map_while(Result::ok).collect();
    let mut good = Vec::new();
    for some in lines.chunks(8) {
        let mut running = tokio::task::JoinSet::new();
        for line in some {
            let line = line.clone();
            running.spawn(async move {
                let mut words = line.split_whitespace();
                let result = match (words.next(), words.next()) {
                    (Some(address), Some(id)) => check(address, id, words.next().filter(|word| word.len() == 64)).await,
                    _ => Err("not `address id`".to_string()),
                };
                (line.split_whitespace().take(2).collect::<Vec<_>>().join(" "), result)
            });
        }
        while let Some(Ok((line, result))) = running.join_next().await {
            match result {
                Ok((took, inbox)) => good.push((took, line, inbox)),
                Err(why) => eprintln!("- {line}: {why}"),
            }
        }
    }
    good.sort();
    for (took, line, inbox) in good {
        println!("{line} {inbox} {took} ms");
    }
}
