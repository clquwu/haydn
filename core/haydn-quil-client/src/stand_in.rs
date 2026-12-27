//! A node in memory for tests, with the real protocol and limits.

use crate::filter::filter_for_address;
use crate::identity::FalconPeerIdentity;
use crate::kem::Sntrup761;
use crate::node::MAX_MESSAGE;
use crate::pqnoise::PqNoiseChannel;
use crate::proto::{
    grpc_frame_decode, grpc_frame_encode, InboxMessage, InboxMessagePut, InboxMessageRequest, InboxMessageResponse,
    PATH_PUT_INBOX_MESSAGE,
};
use std::collections::BTreeSet;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

const PAGE: usize = 1024;

#[derive(Default)]
struct State {
    messages: Vec<InboxMessage>,
    /// Takes nothing any more.
    full: bool,
    /// Hears everything and says nothing.
    silent: bool,
    /// Refuses what is more than 10 minutes ahead of this, as a real node does.
    clock: Option<u64>,
    /// Who asked for which group of inboxes.
    asked: BTreeSet<(String, Vec<u8>)>,
}

pub struct StandIn {
    pub address: String,
    pub id: String,
    state: Arc<Mutex<State>>,
    connections: Arc<AtomicUsize>,
    serving: tokio::task::JoinHandle<()>,
}

impl Drop for StandIn {
    fn drop(&mut self) {
        self.serving.abort();
    }
}

impl StandIn {
    pub async fn start() -> Self {
        Self::start_at("127.0.0.1:0").await
    }

    /// Switched off and set up anew at the same address: another ID, and nothing in it.
    pub async fn replace(&mut self) {
        self.serving.abort();
        let _ = (&mut self.serving).await;
        *self = Self::start_at(&self.address.clone()).await;
    }

    async fn start_at(address: &str) -> Self {
        let listener = tokio::net::TcpListener::bind(address).await.unwrap();
        let address = listener.local_addr().unwrap().to_string();
        let identity = Arc::new(FalconPeerIdentity::generate());
        let id = identity.peer_id_base58();
        let state = Arc::new(Mutex::new(State::default()));
        let shared = state.clone();
        let connections = Arc::<AtomicUsize>::default();
        let count = connections.clone();
        let serving = tokio::spawn(async move {
            // Ends with this task, like the connections of a node that is switched off.
            let mut open = tokio::task::JoinSet::new();
            while let Ok((stream, _)) = listener.accept().await {
                count.fetch_add(1, Ordering::SeqCst);
                open.spawn(serve(stream, identity.clone(), shared.clone()));
            }
        });
        Self { address, id, state, connections, serving }
    }

    /// How many were opened so far.
    pub fn connections(&self) -> usize {
        self.connections.load(Ordering::SeqCst)
    }

    pub fn set_full(&self, full: bool) {
        self.state.lock().unwrap().full = full;
    }

    pub fn set_clock(&self, clock: Option<u64>) {
        self.state.lock().unwrap().clock = clock;
    }

    /// How many groups of inboxes the most curious identity asked for.
    pub fn most_asked_by_one(&self) -> usize {
        let state = self.state.lock().unwrap();
        state.asked.iter().map(|(who, _)| state.asked.iter().filter(|(other, _)| other == who).count()).max().unwrap_or(0)
    }

    pub fn set_silent(&self, silent: bool) {
        self.state.lock().unwrap().silent = silent;
    }

    pub fn messages(&self) -> Vec<InboxMessage> {
        self.state.lock().unwrap().messages.clone()
    }

    /// The time is outside of what the phones encrypt, so a node can say anything.
    pub fn set_last_time(&self, time: u64) {
        self.state.lock().unwrap().messages.last_mut().unwrap().timestamp = time;
    }

    /// As a node does after 7 days, or when its disk is lost.
    pub fn forget_all(&self) {
        self.state.lock().unwrap().messages.clear();
    }
}

async fn serve(stream: tokio::net::TcpStream, identity: Arc<FalconPeerIdentity>, state: Arc<Mutex<State>>) -> Option<()> {
    let channel = PqNoiseChannel::accept_with_kem::<Sntrup761>(stream, &identity).await.ok()?;
    let who = channel.remote_peer_id.clone();
    let mut connection = h2::server::Builder::new()
        .initial_window_size(8 << 20)
        .initial_connection_window_size(16 << 20)
        .handshake::<_, bytes::Bytes>(channel.into_stream())
        .await
        .ok()?;
    let mut running = tokio::task::JoinSet::new();
    while let Some(Ok((request, respond))) = connection.accept().await {
        running.spawn(answer(request, respond, who.clone(), state.clone()));
    }
    Some(())
}

async fn answer(request: http::Request<h2::RecvStream>, mut respond: h2::server::SendResponse<bytes::Bytes>, who: String, state: Arc<Mutex<State>>) -> Option<()> {
    let put = request.uri().path() == PATH_PUT_INBOX_MESSAGE;
    let mut body = request.into_body();
    let mut all = Vec::new();
    while let Some(data) = body.data().await {
        let data = data.ok()?;
        body.flow_control().release_capacity(data.len()).ok()?;
        all.extend_from_slice(&data);
    }
    let asked = grpc_frame_decode(&all).ok()?;
    if state.lock().unwrap().silent {
        std::future::pending::<()>().await;
    }
    let reply = if put { store(&state, asked) } else { Ok(find(&state, who, asked)?) };
    let head = http::Response::builder().header("content-type", "application/grpc");
    match reply {
        Ok(reply) => {
            let mut stream = respond.send_response(head.body(()).ok()?, false).ok()?;
            stream.send_data(grpc_frame_encode(&reply).into(), false).ok()?;
            stream.send_trailers([("grpc-status".parse().ok()?, "0".parse().ok()?)].into_iter().collect()).ok()
        }
        Err(code) => respond.send_response(head.header("grpc-status", code).body(()).ok()?, true).ok().map(drop),
    }
}

fn store(state: &Mutex<State>, asked: &[u8]) -> Result<Vec<u8>, &'static str> {
    let message = InboxMessagePut::decode(asked).map_err(|_| "3")?.message;
    let mut state = state.lock().unwrap();
    if state.full {
        return Err("8");
    }
    if message.encode().len() > MAX_MESSAGE || state.clock.is_some_and(|clock| message.timestamp > clock + 600_000) {
        return Err("3");
    }
    state.messages.push(message);
    state.messages.sort_by_key(|message| message.timestamp);
    Ok(Vec::new())
}

fn find(state: &Mutex<State>, who: String, asked: &[u8]) -> Option<Vec<u8>> {
    let asked = InboxMessageRequest::decode(asked).ok()?;
    let mut state = state.lock().unwrap();
    state.asked.insert((who, asked.filter.to_vec()));
    let fits = |message: &&InboxMessage| {
        filter_for_address(&message.address)[..] == asked.filter[..] && message.timestamp >= asked.from_timestamp
    };
    Some(InboxMessageResponse { messages: state.messages.iter().filter(fits).take(PAGE).cloned().collect() }.encode())
}
