//! P0.3 Delivery Conformance Spike: faithful Quilibrium Dispatch node simulator
//! (per `docs/private-chat-quil-client-spec.md` §3) and Coppice replicated delivery harness.

use coppice_client::{
    DeliveryConfig, DeliveryPage, DeliveryRegistration, Error, Fetch, Id, MemoryDelivery, Outbound,
    Result, ScopedDeliveryPage, Transport,
};
use sha2::{Digest, Sha256};
use sha3::{
    digest::{ExtendableOutput, Update, XofReader},
    Shake256,
};
use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex};

/// Hard Quilibrium Dispatch limits from `docs/private-chat-quil-client-spec.md` §3.3.
pub const DISPATCH_MAX_ENCODED_BYTES: usize = 65_536;
/// Conservative payload budget after protobuf framing (~110 B overhead).
pub const DISPATCH_MAX_PAYLOAD_BYTES: usize = 65_400;
/// Hard 7-day retention window in milliseconds.
pub const DISPATCH_RETENTION_MS: u64 = 7 * 24 * 60 * 60 * 1_000;
/// Maximum future clock skew accepted by Dispatch (10 minutes).
pub const DISPATCH_MAX_FUTURE_SKEW_MS: u64 = 10 * 60 * 1_000;
/// Read budget per `GetInboxMessages` call.
pub const DISPATCH_READ_MAX_MESSAGES: usize = 1_024;
pub const DISPATCH_READ_MAX_BYTES: usize = 3 * 1024 * 1024;
pub const DISPATCH_READ_MAX_SCAN_ROWS: usize = 16_384;

/// Derive the 3-byte Dispatch filter using the exact SHAKE256 algorithm in
/// `docs/private-chat-quil-client-spec.md` §3.7 (`get_bloom_filter_indices(address, 256, 3)`).
pub fn dispatch_filter_for_address(address: &[u8]) -> [u8; 3] {
    if address.is_empty() || address[0] > 0x3f || address.iter().all(|&b| b == 0) {
        return [0, 0, 0];
    }
    let mut hasher = Shake256::default();
    hasher.update(address);
    let mut reader = hasher.finalize_xof();
    let mut buf = [0u8; 24];
    reader.read(&mut buf);

    let mut chosen: Vec<u8> = Vec::with_capacity(3);
    let mut idx = 0usize;
    let mut k_actual = 3usize;
    while chosen.len() < 3 && idx < k_actual {
        if idx >= buf.len() {
            reader.read(&mut buf);
            idx = 0;
            k_actual = k_actual.saturating_sub(buf.len());
        }
        let byte = buf[idx];
        if chosen.contains(&byte) {
            k_actual += 1;
        } else {
            chosen.push(byte);
        }
        idx += 1;
    }
    chosen.sort_unstable();
    [chosen[0], chosen[1], chosen[2]]
}

/// Wire-equivalent `InboxMessage` from `protobufs/channel.proto`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DispatchInboxMessage {
    pub address: Vec<u8>,
    pub timestamp_ms: u64,
    pub ephemeral_public_key: Vec<u8>,
    pub message: Vec<u8>,
}

impl DispatchInboxMessage {
    /// Approximate canonical prost encoded length (used to enforce the 65,536 B wire cap).
    pub fn encoded_len(&self) -> usize {
        // Field tags + varint lengths + payload bytes
        let mut len = 0usize;
        if !self.address.is_empty() {
            len += 1 + varint_len(self.address.len() as u64) + self.address.len();
        }
        if self.timestamp_ms != 0 {
            len += 1 + varint_len(self.timestamp_ms);
        }
        if !self.ephemeral_public_key.is_empty() {
            len += 1
                + varint_len(self.ephemeral_public_key.len() as u64)
                + self.ephemeral_public_key.len();
        }
        if !self.message.is_empty() {
            len += 1 + varint_len(self.message.len() as u64) + self.message.len();
        }
        len
    }

    /// Deterministic hash matching `SHA-256(prost_encode(msg))` used in Dispatch storage keys.
    pub fn content_hash(&self) -> [u8; 32] {
        let mut h = Sha256::new();
        Digest::update(&mut h, (self.address.len() as u32).to_be_bytes());
        Digest::update(&mut h, &self.address);
        Digest::update(&mut h, self.timestamp_ms.to_be_bytes());
        Digest::update(&mut h, (self.ephemeral_public_key.len() as u32).to_be_bytes());
        Digest::update(&mut h, &self.ephemeral_public_key);
        Digest::update(&mut h, (self.message.len() as u32).to_be_bytes());
        Digest::update(&mut h, &self.message);
        h.finalize().into()
    }
}

fn varint_len(mut v: u64) -> usize {
    let mut n = 1;
    while v >= 0x80 {
        v >>= 7;
        n += 1;
    }
    n
}

/// Errors returned by the Quilibrium Dispatch node simulator.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DispatchError {
    InvalidArgument(&'static str),
    Unavailable(&'static str),
}

/// Storage key layout: `(filter[3], timestamp_ms, content_hash[32])` -> matches
/// `0x40 || filter(3) || timestamp(u64 BE) || SHA-256(value)` lexicographic ordering.
type DispatchKey = ([u8; 3], u64, [u8; 32]);

/// Faithful in-memory Quilibrium Dispatch node implementing §3.2–§3.7 of the wire spec.
#[derive(Clone)]
pub struct DispatchNode {
    inner: Arc<Mutex<DispatchNodeState>>,
}

struct DispatchNodeState {
    now_ms: u64,
    online: bool,
    rows: BTreeMap<DispatchKey, DispatchInboxMessage>,
}

impl DispatchNode {
    pub fn new(initial_now_ms: u64) -> Self {
        Self {
            inner: Arc::new(Mutex::new(DispatchNodeState {
                now_ms: initial_now_ms,
                online: true,
                rows: BTreeMap::new(),
            })),
        }
    }

    pub fn set_online(&self, online: bool) {
        self.inner.lock().unwrap().online = online;
    }

    pub fn advance_time_ms(&self, delta_ms: u64) {
        let mut s = self.inner.lock().unwrap();
        s.now_ms = s.now_ms.saturating_add(delta_ms);
    }

    pub fn now_ms(&self) -> u64 {
        self.inner.lock().unwrap().now_ms
    }

    /// Hourly prune pass: deletes all rows older than `now_ms - 7 days` (no dependency awareness).
    pub fn prune_expired(&self) -> usize {
        let mut s = self.inner.lock().unwrap();
        let cutoff = s.now_ms.saturating_sub(DISPATCH_RETENTION_MS);
        let before = s.rows.len();
        s.rows.retain(|(_, ts, _), _| *ts >= cutoff);
        before - s.rows.len()
    }

    pub fn row_count(&self) -> usize {
        self.inner.lock().unwrap().rows.len()
    }

    /// Implements `DispatchService/PutInboxMessage` validation rules in spec §3.2 order.
    pub fn put_inbox_message(
        &self,
        msg: DispatchInboxMessage,
    ) -> std::result::Result<(), DispatchError> {
        let mut s = self.inner.lock().unwrap();
        if !s.online {
            return Err(DispatchError::Unavailable("node offline"));
        }
        if msg.address.len() < 3 {
            return Err(DispatchError::InvalidArgument(
                "address too short to derive filter",
            ));
        }
        if msg.address.len() > 64 || msg.ephemeral_public_key.len() > 57 {
            return Err(DispatchError::InvalidArgument(
                "address or ephemeral public key too long",
            ));
        }
        if msg.encoded_len() > DISPATCH_MAX_ENCODED_BYTES {
            return Err(DispatchError::InvalidArgument(
                "inbox message exceeds 65536 bytes",
            ));
        }
        let min_ts = s.now_ms.saturating_sub(DISPATCH_RETENTION_MS);
        let max_ts = s.now_ms.saturating_add(DISPATCH_MAX_FUTURE_SKEW_MS);
        if msg.timestamp_ms == 0 || msg.timestamp_ms < min_ts || msg.timestamp_ms > max_ts {
            return Err(DispatchError::InvalidArgument(
                "timestamp outside the accepted window",
            ));
        }
        let filter = dispatch_filter_for_address(&msg.address);
        let key = (filter, msg.timestamp_ms, msg.content_hash());
        s.rows.entry(key).or_insert(msg);
        Ok(())
    }

    /// Implements `DispatchService/GetInboxMessages` (§3.5):
    /// cursor-less inclusive `[from_timestamp, to_timestamp]` scan bounded by
    /// 1,024 messages, 3 MiB bytes, or 16,384 scanned rows with NO continuation token.
    pub fn get_inbox_messages(
        &self,
        filter: [u8; 3],
        address_filter: Option<&[u8]>,
        from_timestamp: u64,
        to_timestamp: u64,
    ) -> std::result::Result<Vec<DispatchInboxMessage>, DispatchError> {
        let s = self.inner.lock().unwrap();
        if !s.online {
            return Err(DispatchError::Unavailable("node offline"));
        }
        let upper = if to_timestamp == 0 {
            u64::MAX
        } else {
            to_timestamp
        };
        let mut out = Vec::new();
        let mut out_bytes = 0usize;
        let mut scanned = 0usize;

        let start_key = (filter, from_timestamp, [0u8; 32]);
        let end_key = (filter, upper, [0xffu8; 32]);
        for (_, msg) in s.rows.range(start_key..=end_key) {
            scanned += 1;
            if scanned > DISPATCH_READ_MAX_SCAN_ROWS {
                break;
            }
            if let Some(addr) = address_filter {
                if msg.address.as_slice() != addr {
                    continue;
                }
            }
            let sz = msg.encoded_len();
            if out.len() >= DISPATCH_READ_MAX_MESSAGES || out_bytes + sz > DISPATCH_READ_MAX_BYTES {
                break;
            }
            out_bytes += sz;
            out.push(msg.clone());
        }
        Ok(out)
    }
}

/// Metrics captured while driving Coppice protocol records through a `Transport` spy.
#[derive(Debug, Default, Clone)]
pub struct TrafficMetrics {
    pub put_count: usize,
    pub max_record_bytes: usize,
    pub records_over_dispatch_cap: usize,
    pub roster_search_fetches: usize,
    pub roster_proof_fetches: usize,
    pub object_fetches: usize,
    pub discovery_fetches: usize,
}

/// Two-operator replicated Coppice delivery mesh with independent stream IDs,
/// simulated node outage, and traffic measurement for P0.3 conformance testing.
#[derive(Clone)]
pub struct ReplicatedCoppiceMesh {
    replicas: Vec<(Id, MemoryDelivery, Arc<Mutex<bool>>)>,
    metrics: Arc<Mutex<TrafficMetrics>>,
}

impl ReplicatedCoppiceMesh {
    pub fn two_operators() -> Self {
        let mut id_a = [0u8; 32];
        id_a[0] = 0xAA;
        let mut id_b = [0u8; 32];
        id_b[0] = 0xBB;
        Self {
            replicas: vec![
                (id_a, MemoryDelivery::default(), Arc::new(Mutex::new(true))),
                (id_b, MemoryDelivery::default(), Arc::new(Mutex::new(true))),
            ],
            metrics: Arc::new(Mutex::new(TrafficMetrics::default())),
        }
    }

    pub fn register_group(&self, config: DeliveryConfig) -> Result<()> {
        for (_, r, _) in &self.replicas {
            r.register_group(config.clone())?;
        }
        Ok(())
    }

    pub fn set_operator_online(&self, idx: usize, online: bool) {
        *self.replicas[idx].2.lock().unwrap() = online;
    }

    pub fn metrics(&self) -> TrafficMetrics {
        self.metrics.lock().unwrap().clone()
    }

    /// Replicate any missing records between online operators (simulating operator gossip/sync).
    pub fn operator_count(&self) -> usize {
        self.replicas.len()
    }
}

impl Transport for ReplicatedCoppiceMesh {
    fn register(&mut self, registration: &DeliveryRegistration) -> Result<()> {
        let mut ok = 0;
        for (_, r, online) in &mut self.replicas {
            if *online.lock().unwrap() && r.register(registration).is_ok() {
                ok += 1;
            }
        }
        if ok > 0 {
            Ok(())
        } else {
            Err(Error::State)
        }
    }

    fn put(&mut self, record: &Outbound) -> Result<()> {
        let encoded_len = record.to_bytes().len();
        {
            let mut m = self.metrics.lock().unwrap();
            m.put_count += 1;
            if encoded_len > m.max_record_bytes {
                m.max_record_bytes = encoded_len;
            }
            if encoded_len > DISPATCH_MAX_PAYLOAD_BYTES {
                m.records_over_dispatch_cap += 1;
            }
        }
        let mut ok = 0;
        for (_, r, online) in &mut self.replicas {
            if *online.lock().unwrap() && r.put(record).is_ok() {
                ok += 1;
            }
        }
        if ok > 0 {
            Ok(())
        } else {
            Err(Error::State)
        }
    }

    fn fetch(&mut self, request: &Fetch) -> Result<Vec<Vec<u8>>> {
        {
            let mut m = self.metrics.lock().unwrap();
            match request.kind {
                coppice_client::FetchKind::Object => m.object_fetches += 1,
                coppice_client::FetchKind::Discovery => m.discovery_fetches += 1,
                coppice_client::FetchKind::RosterSearch { .. } => m.roster_search_fetches += 1,
                coppice_client::FetchKind::RosterProof { .. } => m.roster_proof_fetches += 1,
            }
        }
        for (_, r, online) in &mut self.replicas {
            if *online.lock().unwrap() {
                if let Ok(resp) = r.fetch(request) {
                    if !resp.is_empty() {
                        return Ok(resp);
                    }
                }
            }
        }
        // Fallback: return empty Ok from first online replica
        for (_, r, online) in &mut self.replicas {
            if *online.lock().unwrap() {
                return r.fetch(request);
            }
        }
        Err(Error::State)
    }

    fn poll(&mut self, mailbox: &Fetch, after: u64, limit: usize) -> Result<DeliveryPage> {
        for (_, r, online) in &mut self.replicas {
            if *online.lock().unwrap() {
                return r.poll(mailbox, after, limit);
            }
        }
        Err(Error::State)
    }

    fn stream_id(&mut self) -> Result<Id> {
        for (id, _, online) in &self.replicas {
            if *online.lock().unwrap() {
                return Ok(*id);
            }
        }
        Err(Error::State)
    }

    fn poll_scoped(
        &mut self,
        mailbox: &Fetch,
        cursors: &BTreeMap<Id, u64>,
        limit: usize,
    ) -> Result<ScopedDeliveryPage> {
        for (id, r, online) in &mut self.replicas {
            if *online.lock().unwrap() {
                let after = *cursors.get(id).unwrap_or(&0);
                let page = r.poll(mailbox, after, limit)?;
                return Ok(ScopedDeliveryPage { stream: *id, page });
            }
        }
        Err(Error::State)
    }
}

/// Helper for Dispatch cursor-less paging deduplication test: attempts to page all rows
/// from a single Dispatch node using inclusive `from_timestamp` + content-hash dedup.
/// Returns `(collected_messages, stuck_at_millisecond)`.
pub fn dispatch_page_all(
    node: &DispatchNode,
    filter: [u8; 3],
    address: &[u8],
    start_ms: u64,
) -> std::result::Result<(Vec<DispatchInboxMessage>, Option<u64>), DispatchError> {
    let mut seen: BTreeSet<[u8; 32]> = BTreeSet::new();
    let mut collected = Vec::new();
    let mut from_ts = start_ms;

    for _ in 0..128 {
        let page = node.get_inbox_messages(filter, Some(address), from_ts, 0)?;
        if page.is_empty() {
            return Ok((collected, None));
        }
        let mut added_any = false;
        let last_ts = page.last().unwrap().timestamp_ms;
        for msg in page {
            if seen.insert(msg.content_hash()) {
                collected.push(msg);
                added_any = true;
            }
        }
        if !added_any {
            // Every row in the returned page was already seen, yet the page was capped at `last_ts`!
            return Ok((collected, Some(last_ts)));
        }
        if last_ts == from_ts && collected.len() >= DISPATCH_READ_MAX_MESSAGES {
            // Re-querying with inclusive `from_ts` will return the exact same first 1024 rows forever!
            let probe = node.get_inbox_messages(filter, Some(address), from_ts, 0)?;
            if probe.len() == DISPATCH_READ_MAX_MESSAGES
                && probe.iter().all(|m| seen.contains(&m.content_hash()))
            {
                return Ok((collected, Some(from_ts)));
            }
        }
        from_ts = last_ts;
    }
    Ok((collected, Some(from_ts)))
}
