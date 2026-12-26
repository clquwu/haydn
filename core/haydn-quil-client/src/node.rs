//! One open connection to one node, for storing and reading inbox messages.

use crate::filter::filter_for_address;
use crate::identity::FalconPeerIdentity;
use crate::kem::Sntrup761;
use crate::pqnoise::PqNoiseChannel;
use crate::proto::{
    grpc_frame_decode, grpc_frame_encode, InboxMessage, InboxMessagePut, InboxMessageRequest, InboxMessageResponse,
    GRPC_MAX_FRAME_BYTES, PATH_GET_INBOX_MESSAGES, PATH_PUT_INBOX_MESSAGE,
};
use sha2::Digest as _;
use std::collections::HashSet;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite};

/// The largest encoded message that a node takes.
pub const MAX_MESSAGE: usize = 64 * 1024;
/// How long a node keeps a message.
pub const RETENTION: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const CONNECTING: Duration = Duration::from_secs(6);
const REQUEST: Duration = Duration::from_secs(10);
/// All pages of one inbox together. What is left comes with the next reading.
const READING: Duration = Duration::from_secs(30);
/// What one look at an inbox may bring. A node could go on forever otherwise.
const MOST_AT_ONCE: usize = 64 * 1024 * 1024;

#[derive(Debug, thiserror::Error)]
pub enum NodeError {
    /// No answer, or one that isn't from this node. Another node may do.
    #[error("no answer: {0}")]
    Away(String),
    /// The node has no room, or this sender has used up its share. Later, or another node.
    #[error("full: {0}")]
    Full(String),
    /// The node will never take this message.
    #[error("refused: {0}")]
    Refused(String),
}

fn away(error: impl std::fmt::Display) -> NodeError {
    NodeError::Away(error.to_string())
}

pub struct Node {
    requests: h2::client::SendRequest<bytes::Bytes>,
    connection: tokio::task::JoinHandle<()>,
    authority: String,
}

impl Drop for Node {
    fn drop(&mut self) {
        self.connection.abort();
    }
}

/// RFC 1928, without a password.
async fn ask_proxy(stream: &mut tokio::net::TcpStream, address: &str) -> Result<(), NodeError> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (host, port) = address.rsplit_once(':').ok_or_else(|| away("not host:port"))?;
    let port: u16 = port.parse().map_err(away)?;
    let host = host.trim_matches(['[', ']']);
    let mut request = vec![5, 1, 0];
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(ip)) => {
            request.push(1);
            request.extend(ip.octets());
        }
        Ok(std::net::IpAddr::V6(ip)) => {
            request.push(4);
            request.extend(ip.octets());
        }
        // The proxy looks up the name, so nobody else hears about it.
        Err(_) => {
            request.extend([3, u8::try_from(host.len()).map_err(away)?]);
            request.extend(host.as_bytes());
        }
    }
    request.extend(port.to_be_bytes());
    stream.write_all(&[5, 1, 0]).await.map_err(away)?;
    let mut answer = [0; 2];
    stream.read_exact(&mut answer).await.map_err(away)?;
    if answer != [5, 0] {
        return Err(away("the proxy wants a password"));
    }
    stream.write_all(&request).await.map_err(away)?;
    let mut answer = [0; 4];
    stream.read_exact(&mut answer).await.map_err(away)?;
    if answer[..2] != [5, 0] {
        return Err(away("the proxy can't reach the node"));
    }
    let rest = match answer[3] {
        1 => 4,
        4 => 16,
        _ => stream.read_u8().await.map_err(away)? as usize,
    };
    let mut bound = vec![0; rest + 2];
    stream.read_exact(&mut bound).await.map(drop).map_err(away)
}

impl Node {
    /// `id` is the node's own ID (`Qm…`). Whoever answers with another one is not this node.
    pub async fn connect(address: &str, id: Option<&str>, as_whom: &FalconPeerIdentity) -> Result<Self, NodeError> {
        Self::connect_through(None, address, id, as_whom).await
    }

    /// With a SOCKS5 `proxy`, only that one learns this phone's IP address. Without an answer from it, there is no
    /// connection at all.
    pub async fn connect_through(
        proxy: Option<&str>,
        address: &str,
        id: Option<&str>,
        as_whom: &FalconPeerIdentity,
    ) -> Result<Self, NodeError> {
        let connect = async {
            let mut stream = tokio::net::TcpStream::connect(proxy.unwrap_or(address)).await.map_err(away)?;
            stream.set_nodelay(true).map_err(away)?;
            if proxy.is_some() {
                ask_proxy(&mut stream, address).await?;
            }
            Self::over(stream, address, id, as_whom).await
        };
        tokio::time::timeout(CONNECTING, connect).await.map_err(|_| away("it took too long"))?
    }

    /// The same over a connection that is already open, for example through a proxy.
    pub async fn over<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
        stream: S,
        authority: &str,
        id: Option<&str>,
        as_whom: &FalconPeerIdentity,
    ) -> Result<Self, NodeError> {
        let channel = PqNoiseChannel::connect_with_kem::<Sntrup761>(stream, as_whom, id).await.map_err(away)?;
        let (requests, connection) = h2::client::Builder::new()
            .initial_window_size(GRPC_MAX_FRAME_BYTES as u32)
            .initial_connection_window_size(GRPC_MAX_FRAME_BYTES as u32)
            .handshake(channel.into_stream())
            .await
            .map_err(away)?;
        let connection = tokio::spawn(async move {
            let _ = connection.await;
        });
        Ok(Self { requests, connection, authority: authority.to_string() })
    }

    /// `Ok` only when the node says that it stored the message.
    pub async fn put(&self, message: InboxMessage) -> Result<(), NodeError> {
        self.call(PATH_PUT_INBOX_MESSAGE, &InboxMessagePut { message }.encode()).await.map(drop)
    }

    /// Everything in this inbox with this time or a later one, in the node's order. The node is asked for a group of
    /// inboxes and not for this one.
    pub async fn read(&self, inbox: &[u8; 32], from: u64) -> Result<Vec<InboxMessage>, NodeError> {
        let mut found = Vec::new();
        self.read_pages(inbox, from, |page| {
            found.extend(page);
            true
        })
        .await?;
        Ok(found)
    }

    /// The same, page by page, so that a node that sends a lot doesn't fill the phone's memory. Ends when `each` says no.
    pub async fn read_pages(&self, inbox: &[u8; 32], from: u64, mut each: impl FnMut(Vec<InboxMessage>) -> bool) -> Result<(), NodeError> {
        let mut any = false;
        // Of the page before, because only its end can come again. All of them would fill the phone's memory.
        let mut seen = HashSet::new();
        let mut from = from;
        let mut size = 0;
        let began = tokio::time::Instant::now();
        loop {
            if began.elapsed() > READING {
                // It may only have rubbish for us, and no end of it.
                return if any { Ok(()) } else { Err(away("it took too long")) };
            }
            let request =
                InboxMessageRequest { filter: filter_for_address(inbox).to_vec(), from_timestamp: from, ..Default::default() };
            let answer = self.call(PATH_GET_INBOX_MESSAGES, &request.encode()).await?;
            size += answer.len();
            if size > MOST_AT_ONCE {
                return Ok(());
            }
            let page = InboxMessageResponse::decode(&answer).map_err(away)?.messages;
            drop(answer);
            let Some(last) = page.iter().map(|message| message.timestamp).max() else { return Ok(()) };
            let mut new = false;
            let before = std::mem::take(&mut seen);
            let mut found = Vec::new();
            let in_page = page.len();
            for message in page {
                let hash: [u8; 32] = sha2::Sha256::digest(message.encode()).into();
                if seen.insert(hash) && !before.contains(&hash) {
                    new = true;
                    if message.address == inbox {
                        found.push(message);
                    }
                }
            }
            if !found.is_empty() {
                any = true;
                if !each(found) {
                    return Ok(());
                }
            }
            // The next page starts with the messages of the last millisecond again. When it has nothing else, either
            // that was all, or more of them share one millisecond than a page holds. Those can't be reached, but later ones can.
            if new {
                from = from.max(last);
            } else if last > from {
                from = last;
            } else if let (2.., Some(next)) = (in_page, last.checked_add(1)) {
                from = next;
            } else {
                return Ok(());
            }
        }
    }

    async fn call(&self, path: &str, body: &[u8]) -> Result<Vec<u8>, NodeError> {
        tokio::time::timeout(REQUEST, self.exchange(path, body)).await.map_err(|_| away("it took too long"))?
    }

    async fn exchange(&self, path: &str, body: &[u8]) -> Result<Vec<u8>, NodeError> {
        let request = http::Request::post(format!("http://{}{path}", self.authority))
            .header("content-type", "application/grpc")
            .header("te", "trailers")
            .body(())
            .map_err(away)?;
        let mut requests = self.requests.clone().ready().await.map_err(away)?;
        let (response, mut upload) = requests.send_request(request, false).map_err(away)?;
        upload.send_data(grpc_frame_encode(body).into(), true).map_err(away)?;

        let (head, mut reply) = response.await.map_err(away)?.into_parts();
        let mut answer = Vec::new();
        while let Some(data) = reply.data().await {
            let data = data.map_err(away)?;
            reply.flow_control().release_capacity(data.len()).map_err(away)?;
            answer.extend_from_slice(&data);
            if answer.len() > GRPC_MAX_FRAME_BYTES + 5 {
                return Err(away("the answer is too long"));
            }
        }
        let trailers = reply.trailers().await.map_err(away)?;
        // A refusal comes without a body, and then its code is in the headers.
        let of = trailers.as_ref().unwrap_or(&head.headers);
        let text = |name| of.get(name).and_then(|value| value.to_str().ok()).unwrap_or_default().to_string();
        match (head.status, text("grpc-status").as_str()) {
            // A yes always has one message, even an empty one.
            (http::StatusCode::OK, "0") => grpc_frame_decode(&answer).map(<[u8]>::to_vec).map_err(away),
            // RESOURCE_EXHAUSTED
            (_, "8") => Err(NodeError::Full(text("grpc-message"))),
            // INVALID_ARGUMENT, PERMISSION_DENIED
            (_, "3" | "7") => Err(NodeError::Refused(text("grpc-message"))),
            (status, code) => Err(away(format!("{status}, gRPC status {code:?}"))),
        }
    }
}
