//! Quilibrium-First Coppice `Transport` (`QuilDispatchTransport`).
//!
//! Runs real post-quantum Coppice E2EE messaging DIRECTLY over Quilibrium `DispatchService`
//! nodes (no custom Coppice relay server required for live messaging!):
//! - Uses tuned Coppice limits (`roster_capacity = 4` for 2-device DMs, `8` for small groups,
//!   `tickets = 2`) so every non-attachment Coppice record fits comfortably under Quilibrium's
//!   65,400 B Dispatch payload cap.
//! - Packs small Coppice `Outbound` records into `HQB1` bundles (`<= 64,000 B`) to minimize
//!   Dispatch puts well below the 120 puts/hr per-identity quota.
//! - Fans out bundles across 2–3 independent Quilibrium Dispatch nodes using a random 32-byte
//!   chat address (`address[0] <= 0x3f`) for redundancy (surviving dead Quilibrium nodes).
//! - Reads by **3-byte bloom filter ONLY** (omitting `address` on wire for privacy!), matches
//!   the 32-byte address locally, deduplicates by `SHA-256`, unpacks bundles into a local object
//!   cache, and runs **`coppice_client::answer_fetch` CLIENT-SIDE** (`Object`, `Discovery`,
//!   `RosterSearch`, and blinded `RosterProof` assembly)!

use crate::dispatch_spike::{
    dispatch_filter_for_address, DispatchInboxMessage, DispatchNode, DISPATCH_MAX_ENCODED_BYTES,
    DISPATCH_MAX_FUTURE_SKEW_MS, DISPATCH_MAX_PAYLOAD_BYTES, DISPATCH_READ_MAX_BYTES,
    DISPATCH_READ_MAX_MESSAGES,
};
use coppice_client::{
    answer_fetch, DeliveryConfig, DeliveryItem, DeliveryPage, DeliveryRegistration, Error, Fetch,
    Id, Limits, Outbound, Publication, Result, ScopedDeliveryPage, Transport,
};
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::sync::{Arc, Mutex};

const BUNDLE_MAGIC: &[u8; 4] = b"HQB1";
const MAX_BUNDLE_PAYLOAD: usize = 64_000;
const MAX_CACHED_RECORDS: usize = 4_096;
const MAX_CACHED_BYTES: usize = 32 * 1024 * 1024;
const MAX_SEEN_HASHES: usize = 8_192;
const MAX_SCAN_PAGES_PER_NODE: usize = 16;
const RECORD_KIND_OUTBOUND: u8 = 1;
const RECORD_KIND_REGISTRATION: u8 = 2;

/// Tuned Coppice `Limits` for Quilibrium Dispatch 2-device DMs (`roster_capacity = 4`).
/// Keeps max Coppice non-attachment record <= ~13 KB (far below Dispatch's 65,400 B cap).
pub fn haydn_quil_dm_limits() -> Limits {
    Limits {
        roster_capacity: 4,
        ..Limits::default()
    }
}

/// Tuned Coppice `Limits` for Quilibrium Dispatch small groups (`roster_capacity = 8`).
pub fn haydn_quil_group_limits() -> Limits {
    Limits {
        roster_capacity: 8,
        ..Limits::default()
    }
}

/// Recommended ticket count per inventory provision on Quilibrium Dispatch.
pub const HAYDN_QUIL_TICKETS: u32 = 2;

/// Traffic & bundle efficiency metrics for `QuilDispatchTransport`.
#[derive(Debug, Default, Clone)]
pub struct QuilDispatchMetrics {
    pub coppice_puts: usize,
    pub dispatch_bundles_sent: usize,
    pub max_bundle_bytes: usize,
    pub max_single_record_bytes: usize,
    pub client_side_answer_fetches: usize,
    /// Audit R8-M10: incremented whenever a capped page had zero timestamp progress (same-ms saturation).
    pub timestamp_saturation_events: usize,
    /// Audit R8-M11: incremented whenever cache backpressure halted ingest to protect unread records.
    pub cache_backpressure_events: usize,
}

enum PendingBundleItem {
    Outbound(Publication, Vec<u8>),
    Registration(DeliveryRegistration, Vec<u8>),
}

impl PendingBundleItem {
    fn wire(&self) -> (u8, &[u8]) {
        match self {
            Self::Outbound(_, b) => (RECORD_KIND_OUTBOUND, b.as_slice()),
            Self::Registration(_, b) => (RECORD_KIND_REGISTRATION, b.as_slice()),
        }
    }

    fn wire_len(&self) -> usize {
        1 + 4 + self.wire().1.len()
    }
}

#[derive(Default)]
struct LocalObjectCache {
    /// Ephemeral stream epoch ID minted per cache instance and rotated whenever mailbox cursor continuity
    /// cannot be preserved (Audit R5-M02 / R7-M09).
    stream_epoch_id: Id,
    /// Strictly monotonic cursor counter shared across the entire stream epoch so evicted mailboxes
    /// NEVER reset to cursor 1 under the same epoch (Audit R7-M09).
    global_cursor_seq: u64,
    /// Audit R8-M11: highest cursor observed as acknowledged by Coppice `poll` / `poll_scoped`;
    /// mailbox records with cursor > `highest_acknowledged_cursor` are NEVER evicted under cache pressure!
    highest_acknowledged_cursor: u64,
    /// Audit Neon R10-H01 / Codex R10-M12: true once this cold cache instance has aligned its local cursor
    /// numbering against the caller's persisted acknowledged cursor `after` (or `with_initial_cursor`).
    cursor_aligned: bool,
    /// Per-record assigned mailbox cursor (if any), for unread-preserving eviction checks (Audit R8-M11).
    record_cursors: BTreeMap<Id, u64>,
    /// Audit Codex R10-M13: source Dispatch bundle hash + row timestamp per cached record so eviction
    /// clears obsolete dedup markers and enables bounded dependency rehydration on `fetch()` misses!
    record_source: BTreeMap<Id, ([u8; 32], u64)>,
    earliest_evicted_ts_ms: Option<u64>,
    seen_hash_gen: u64,
    seen_dispatch_hashes: BTreeMap<[u8; 32], u64>,
    seen_hash_order: VecDeque<(u64, [u8; 32])>,
    records: BTreeMap<Id, Publication>,
    record_order: VecDeque<Id>,
    cached_bytes: usize,
    indexes: BTreeMap<Id, BTreeSet<Id>>,
    /// Mailbox entries stored as `(stable_cursor, ciphertext_id)` so evictions never shift cursor indices (Audit R4-M03).
    mailboxes: BTreeMap<Id, Vec<(u64, Id)>>,
    registrations: BTreeMap<Id, DeliveryRegistration>,
    /// Overlapping scan window watermark per node (ms).
    node_last_scan_ms: Vec<u64>,
    /// Unfinished per-node continuation timestamp persisted independently of overlap watermark when
    /// a scan hits `MAX_SCAN_PAGES_PER_NODE` or fails mid-pagination (Audit R7-M08).
    node_pending_continuation_ms: Vec<Option<u64>>,
    /// Pending outbound records queued for bundling (ingested into local cache ONLY after publish succeeds!).
    pending_bundle: Vec<PendingBundleItem>,
    pending_bundle_bytes: usize,
    metrics: QuilDispatchMetrics,
}

/// Coppice `Transport` backed directly by 2–3 Quilibrium Dispatch nodes + client-side
/// `coppice_client::answer_fetch` over a local object cache.
#[derive(Clone)]
pub struct QuilDispatchTransport {
    /// 32-byte random chat Dispatch address (`address[0] <= 0x3f`, non-zero).
    chat_address: [u8; 32],
    /// Derived 3-byte Quilibrium bloom filter.
    filter: [u8; 3],
    /// 2–3 independent Quilibrium Dispatch nodes for client-side fan-out & failover.
    nodes: Vec<DispatchNode>,
    /// Group delivery configuration (group ID & capability).
    group_config: DeliveryConfig,
    /// When false (default, Audit R4-M02), every `put()` flushes synchronously before returning `Ok`.
    /// Callers with durable retry ownership may opt into control-record batching via `with_deferred_control_batching(true)`.
    defer_control_batching: bool,
    /// Local object cache + client-side `answer_fetch` index.
    cache: Arc<Mutex<LocalObjectCache>>,
    /// Serializes concurrent `flush_bundle` calls so newly enqueued items are never double-drained (Audit M-18 / R3-L05).
    flush_lock: Arc<Mutex<()>>,
}

impl QuilDispatchTransport {
    pub fn new(
        chat_address: [u8; 32],
        nodes: Vec<DispatchNode>,
        group_config: DeliveryConfig,
    ) -> Result<Self> {
        if chat_address[0] > 0x3f || chat_address == [0u8; 32] || nodes.is_empty() {
            return Err(Error::Malformed);
        }
        let filter = dispatch_filter_for_address(&chat_address);
        let node_count = nodes.len();
        // Audit R8-M12: derive a deterministic stable stream epoch ID per (group, chat_address)
        // so repeated transport restarts reuse one stream slot instead of exhausting Coppice's 64-stream limit!
        let mut hasher = Sha256::new();
        hasher.update(b"haydn.quil.stream.v1");
        hasher.update(group_config.group);
        hasher.update(chat_address);
        let stream_epoch_id: [u8; 32] = hasher.finalize().into();
        Ok(Self {
            chat_address,
            filter,
            nodes,
            group_config,
            defer_control_batching: false,
            cache: Arc::new(Mutex::new(LocalObjectCache {
                stream_epoch_id,
                node_last_scan_ms: vec![0; node_count],
                node_pending_continuation_ms: vec![None; node_count],
                ..LocalObjectCache::default()
            })),
            flush_lock: Arc::new(Mutex::new(())),
        })
    }

    /// Return the current deterministic/active stream epoch ID for this transport.
    pub fn stream_epoch_id(&self) -> Result<Id> {
        let c = self.cache.lock().map_err(|_| Error::State)?;
        Ok(c.stream_epoch_id)
    }

    /// Seed the minimum local cursor sequence (e.g., from persisted transport state) before first sync (Audit R9-H02 / R9-M10).
    pub fn with_initial_cursor(self, min_cursor: u64) -> Self {
        if let Ok(mut c) = self.cache.lock() {
            if min_cursor > c.global_cursor_seq {
                c.global_cursor_seq = min_cursor;
            }
            if min_cursor > c.highest_acknowledged_cursor {
                c.highest_acknowledged_cursor = min_cursor;
            }
            if min_cursor > 0 {
                c.cursor_aligned = true;
            }
        }
        self
    }

    /// Explicitly rotate the stream epoch ID after caller invokes `client.forget_delivery_stream(old_epoch)`
    /// (Audit R8-M12 / Codex R9-M10 / Codex R10-L08). Performs a consistent full cache, cursor, dedup, and scan reset so the
    /// rotated epoch re-ingests cleanly without stale deduplication or missing mailbox indexes.
    pub fn rotate_stream_epoch(&self) -> Result<Id> {
        let mut c = self.cache.lock().map_err(|_| Error::State)?;
        Ok(reset_cache_for_new_epoch(&mut c))
    }

    /// Opt-in control-record batching for callers that own durable retry/flush guarantees.
    pub fn with_deferred_control_batching(mut self, enabled: bool) -> Self {
        self.defer_control_batching = enabled;
        self
    }

    pub fn filter(&self) -> [u8; 3] {
        self.filter
    }

    pub fn metrics(&self) -> QuilDispatchMetrics {
        self.cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .metrics
            .clone()
    }

    /// Flush any buffered `HQB1` bundle to all online Quilibrium Dispatch nodes (fan-out).
    /// Serialized by `flush_lock` and preserves buffered records on failure (Audit M-10, M-18, R3-L05, R4-M02).
    pub fn flush_bundle(&self) -> Result<()> {
        let _guard = self.flush_lock.lock().map_err(|_| Error::State)?;
        self.flush_bundle_locked()
    }

    fn flush_bundle_locked(&self) -> Result<()> {
        let (flushed_count, payload) = {
            let c = self.cache.lock().map_err(|_| Error::State)?;
            if c.pending_bundle.is_empty() {
                return Ok(());
            }
            (c.pending_bundle.len(), encode_bundle(&c.pending_bundle))
        };
        if payload.len() > DISPATCH_MAX_PAYLOAD_BYTES {
            return Err(Error::Limit);
        }
        self.publish_bundle_to_nodes(payload)?;
        let mut c = self.cache.lock().map_err(|_| Error::State)?;
        let drain_n = flushed_count.min(c.pending_bundle.len());
        let drained: Vec<PendingBundleItem> = c.pending_bundle.drain(0..drain_n).collect();
        c.pending_bundle_bytes = c.pending_bundle.iter().map(PendingBundleItem::wire_len).sum();
        // Audit R4-M02: ingest into local cache ONLY AFTER Dispatch publication succeeds!
        for item in drained {
            match item {
                PendingBundleItem::Outbound(pub_rec, _) => {
                    let _ = ingest_publication_bounded(&mut c, pub_rec, None);
                }
                PendingBundleItem::Registration(reg, _) => {
                    if c.registrations.len() < 128 {
                        c.registrations.insert(reg.wake_scope(), reg);
                    }
                }
            }
        }
        Ok(())
    }

    /// Pull new Dispatch bundles from all online Quilibrium nodes using **3-byte filter ONLY**
    /// (omitting `address` on the wire for privacy!), filter by `chat_address` locally,
    /// deduplicate by `SHA-256`, and populate our local object cache.
    pub fn sync_from_dispatch(&self) -> Result<usize> {
        self.sync_from_dispatch_inner(false)
    }

    fn sync_from_dispatch_inner(&self, allow_backpressure_pause: bool) -> Result<usize> {
        let mut newly_ingested = 0usize;
        // Audit Neon M-06 / Codex M-03: overlap exceeds DISPATCH_MAX_FUTURE_SKEW_MS (600s + 30s margin)!
        let overlap_ms = DISPATCH_MAX_FUTURE_SKEW_MS.saturating_add(30_000);
        let mut reachable_nodes = 0usize;
        let mut responded_nodes = 0usize;
        let mut scan_truncated = false;
        let mut timestamp_saturated = false;
        let mut backpressure_triggered = false;

        for (idx, node) in self.nodes.iter().enumerate() {
            let node_now = node.now_ms();
            // Audit R7-M08: resume from unfinished continuation timestamp if a prior scan hit the 16-page cap or errored mid-scan!
            let mut from_ts = {
                let c = self.cache.lock().map_err(|_| Error::State)?;
                c.node_pending_continuation_ms[idx]
                    .unwrap_or_else(|| c.node_last_scan_ms[idx].saturating_sub(overlap_ms))
            };
            let mut max_valid_ts = from_ts;
            let mut node_ok = false;
            let mut node_incomplete = false;

            // Bounded pagination loop handling both 1,024-row AND 3 MiB byte caps without dropping
            // same-millisecond tail messages (Audit Neon R5-M02 / Codex R5-M01 / R7-M08 / R8-M10 / R8-M11)
            let scan_ts_ceiling = node_now.saturating_add(DISPATCH_MAX_FUTURE_SKEW_MS);
            for page_idx in 0..MAX_SCAN_PAGES_PER_NODE {
                // Privacy rule (spec §3.8): pass `address_filter = None` on the wire!
                let Ok(rows) = node.get_inbox_messages(self.filter, None, from_ts, 0) else {
                    if page_idx > 0 {
                        // Audit R7-M08: mid-scan failure invalidates this node's completion and saves continuation!
                        node_ok = false;
                        node_incomplete = true;
                        scan_truncated = true;
                    }
                    break; // Tolerate offline/dead Quilibrium node on page 0
                };
                node_ok = true;
                if rows.is_empty() {
                    break;
                }
                let mut page_max_row_ts = from_ts;
                let row_count = rows.len();
                let mut page_bytes = 0usize;
                let mut page_backpressured = false;
                for row in rows {
                    page_bytes = page_bytes.saturating_add(row.encoded_len());
                    let bounded_row_ts = row.timestamp_ms.min(scan_ts_ceiling);
                    if bounded_row_ts > page_max_row_ts {
                        page_max_row_ts = bounded_row_ts;
                    }
                    // Audit M-18: validate exact 32-byte address BEFORE advancing scan timestamp!
                    if row.address.as_slice() != self.chat_address.as_slice() {
                        continue;
                    }
                    let hash: [u8; 32] = Sha256::digest(&row.message).into();
                    let already_seen = {
                        let c = self.cache.lock().map_err(|_| Error::State)?;
                        c.seen_dispatch_hashes.contains_key(&hash)
                    };
                    if already_seen {
                        // Still advance bounded watermark for previously decoded valid messages
                        let clamped = row.timestamp_ms.min(node_now);
                        if clamped > max_valid_ts {
                            max_valid_ts = clamped;
                        }
                        continue;
                    }
                    if let Ok(items) = decode_bundle(&row.message) {
                        // Audit R8-M11: apply backpressure BEFORE evicting unread records, and mark `seen_dispatch_hashes`
                        // ONLY when every record in this row was safely admitted to the cache!
                        let mut c = self.cache.lock().map_err(|_| Error::State)?;
                        let mut parsed_pubs = Vec::new();
                        let mut parsed_regs = Vec::new();
                        for (kind, bytes) in items {
                            match kind {
                                RECORD_KIND_OUTBOUND => {
                                    if let Ok(pub_rec) = Publication::from_bytes(&bytes) {
                                        if pub_rec.group == self.group_config.group {
                                            parsed_pubs.push(pub_rec);
                                        }
                                    }
                                }
                                RECORD_KIND_REGISTRATION => {
                                    if let Ok(reg) = DeliveryRegistration::from_bytes(&bytes) {
                                        parsed_regs.push(reg);
                                    }
                                }
                                _ => {}
                            }
                        }
                        let mut row_admitted = true;
                        for pub_rec in parsed_pubs {
                            if !ingest_publication_bounded(&mut c, pub_rec, Some((hash, row.timestamp_ms))) {
                                row_admitted = false;
                                break;
                            }
                            newly_ingested += 1;
                        }
                        if !row_admitted {
                            c.metrics.cache_backpressure_events += 1;
                            page_backpressured = true;
                            node_incomplete = true;
                            backpressure_triggered = true;
                            from_ts = from_ts.min(row.timestamp_ms);
                            break;
                        }
                        for reg in parsed_regs {
                            if c.registrations.len() < 128 {
                                c.registrations.insert(reg.wake_scope(), reg);
                            }
                        }
                        // Audit Neon R11-M01 / Codex R11-M13: generation-tagged dedup queue keeps BOTH
                        // `seen_dispatch_hashes` and `seen_hash_order` strictly bounded <= MAX_SEEN_HASHES
                        // without stale pops evicting a rehydrated bundle hash!
                        c.seen_hash_gen = c.seen_hash_gen.wrapping_add(1);
                        let gen = c.seen_hash_gen;
                        c.seen_dispatch_hashes.insert(hash, gen);
                        c.seen_hash_order.push_back((gen, hash));
                        while c.seen_dispatch_hashes.len() > MAX_SEEN_HASHES
                            || c.seen_hash_order.len() > MAX_SEEN_HASHES
                        {
                            let Some((oldest_gen, oldest_hash)) = c.seen_hash_order.pop_front() else {
                                break;
                            };
                            if c.seen_dispatch_hashes.get(&oldest_hash) == Some(&oldest_gen) {
                                c.seen_dispatch_hashes.remove(&oldest_hash);
                            }
                        }
                        // Advance watermark ONLY after valid bundle decode AND clamped to node_now (Audit Neon M-06)!
                        let clamped = row.timestamp_ms.min(node_now);
                        if clamped > max_valid_ts {
                            max_valid_ts = clamped;
                        }
                    }
                }
                if page_backpressured {
                    break;
                }
                let potentially_capped = row_count >= DISPATCH_READ_MAX_MESSAGES
                    || page_bytes.saturating_add(DISPATCH_MAX_ENCODED_BYTES)
                        >= DISPATCH_READ_MAX_BYTES;
                if !potentially_capped {
                    break;
                }
                // Audit Neon R6-M02 / Codex R8-M10: detect same-millisecond saturation explicitly
                // and surface Error::Limit instead of silently stalling forever!
                if page_max_row_ts <= from_ts {
                    if let Ok(mut c) = self.cache.lock() {
                        c.metrics.timestamp_saturation_events += 1;
                    }
                    node_incomplete = true;
                    timestamp_saturated = true;
                    break;
                }
                // Paginate inclusively at `page_max_row_ts` so same-ms tail items are NEVER skipped;
                // `seen_dispatch_hashes` deduplicates already-ingested rows at that millisecond.
                from_ts = page_max_row_ts;
                if page_idx + 1 == MAX_SCAN_PAGES_PER_NODE {
                    node_incomplete = true;
                    scan_truncated = true;
                }
            }

            if node_ok {
                responded_nodes += 1;
            }
            if node_incomplete {
                let mut c = self.cache.lock().map_err(|_| Error::State)?;
                c.node_pending_continuation_ms[idx] = Some(from_ts);
            } else if node_ok {
                reachable_nodes += 1;
                let mut c = self.cache.lock().map_err(|_| Error::State)?;
                c.node_pending_continuation_ms[idx] = None;
                c.node_last_scan_ms[idx] = c.node_last_scan_ms[idx].max(max_valid_ts);
            }
        }
        if timestamp_saturated {
            return Err(Error::Limit);
        }
        if backpressure_triggered {
            // Audit Codex R9-M09: when polling under unread cache pressure, pause ingestion (preserving
            // `node_pending_continuation_ms` and leaving unread rows un-marked in `seen_dispatch_hashes`)
            // and return Ok so poll()/poll_scoped() can deliver the cached unread page and free capacity!
            if allow_backpressure_pause && responded_nodes > 0 && !scan_truncated {
                return Ok(newly_ingested);
            }
            return Err(Error::Limit);
        }
        if reachable_nodes == 0 || scan_truncated {
            return Err(Error::State);
        }
        Ok(newly_ingested)
    }

    /// Audit Neon M-06 & Codex M-02: hold `flush_lock` across capacity check, pre-flush, push, and immediate flush!
    fn enqueue_item(&self, item: PendingBundleItem, flush_immediately: bool) -> Result<()> {
        let _guard = self.flush_lock.lock().map_err(|_| Error::State)?;
        let raw_len = item.wire().1.len();
        let item_wire_len = 1usize
            .checked_add(4)
            .and_then(|v| v.checked_add(raw_len))
            .ok_or(Error::Limit)?;
        if 6usize
            .checked_add(item_wire_len)
            .map_or(true, |v| v > MAX_BUNDLE_PAYLOAD)
        {
            return Err(Error::Limit);
        }

        let need_pre_flush = {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            if raw_len > c.metrics.max_single_record_bytes {
                c.metrics.max_single_record_bytes = raw_len;
            }
            !c.pending_bundle.is_empty()
                && (6 + c.pending_bundle_bytes + item_wire_len > MAX_BUNDLE_PAYLOAD)
        };

        if need_pre_flush {
            self.flush_bundle_locked()?;
        }

        {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            c.pending_bundle.push(item);
            c.pending_bundle_bytes += item_wire_len;
        }

        if flush_immediately {
            self.flush_bundle_locked()?;
        }
        Ok(())
    }

    fn publish_bundle_to_nodes(&self, payload: Vec<u8>) -> Result<()> {
        let mut ok_nodes = 0usize;
        for node in &self.nodes {
            let msg = DispatchInboxMessage {
                address: self.chat_address.to_vec(),
                timestamp_ms: node.now_ms(),
                ephemeral_public_key: Vec::new(),
                message: payload.clone(),
            };
            if node.put_inbox_message(msg).is_ok() {
                ok_nodes += 1;
            }
        }
        if ok_nodes == 0 {
            return Err(Error::State);
        }
        let mut c = self.cache.lock().map_err(|_| Error::State)?;
        c.metrics.dispatch_bundles_sent += 1;
        if payload.len() > c.metrics.max_bundle_bytes {
            c.metrics.max_bundle_bytes = payload.len();
        }
        Ok(())
    }
}

impl Transport for QuilDispatchTransport {
    fn register(&mut self, registration: &DeliveryRegistration) -> Result<()> {
        let bytes = registration.to_bytes();
        // Audit R4-M02: publish to Dispatch BEFORE inserting into local cache!
        self.enqueue_item(PendingBundleItem::Registration(registration.clone(), bytes), true)
    }

    fn put(&mut self, record: &Outbound) -> Result<()> {
        // Audit M-17 & R4-M02: strip bearer authorization via `Publication::from_outbound` AND ingest
        // into local cache ONLY after Dispatch publication succeeds!
        let pub_rec = Publication::from_outbound(record)?;
        if pub_rec.group != self.group_config.group {
            return Err(Error::Unauthorized);
        }
        let bytes = pub_rec.to_bytes()?;
        let flush_now = !self.defer_control_batching || record.mailbox.is_some();
        {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            c.metrics.coppice_puts += 1;
        }
        self.enqueue_item(PendingBundleItem::Outbound(pub_rec, bytes), flush_now)
    }

    fn fetch(&mut self, request: &Fetch) -> Result<Vec<Vec<u8>>> {
        // Audit M-18 & R4-M03 & Codex R9-M09 & Codex R10-M13: propagate flush & sync errors while allowing
        // backpressure pause AND bounded dependency rehydration if a prior eviction dropped a non-mailbox object!
        self.flush_bundle()?;
        self.sync_from_dispatch_inner(true)?;

        let first_pass = {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            c.metrics.client_side_answer_fetches += 1;
            let group = self.group_config.group;
            answer_fetch(request, |selector| Ok(lookup_in_cache(&c, group, selector)))
        };
        // Audit Codex R10-M13 / R11-M12: trigger bounded dependency rehydration on BOTH empty results
        // AND `Error::Missing(_)` (e.g., blinded roster proof / roster search missing an evicted node),
        // and propagate rehydration scan errors instead of swallowing them!
        let should_try_rehydrate = match &first_pass {
            Ok(items) => items.is_empty(),
            Err(Error::Missing(_)) => true,
            Err(_) => false,
        };
        if !should_try_rehydrate {
            return first_pass;
        }
        let evicted_ts = {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            if let Some(ev_ts) = c.earliest_evicted_ts_ms.take() {
                let overlap_ms = DISPATCH_MAX_FUTURE_SKEW_MS.saturating_add(30_000);
                let target_ts = ev_ts.saturating_sub(overlap_ms);
                for cont in &mut c.node_pending_continuation_ms {
                    *cont = Some(cont.map_or(target_ts, |prev| prev.min(target_ts)));
                }
                Some(ev_ts)
            } else {
                None
            }
        };
        if let Some(ev_ts) = evicted_ts {
            if let Err(err) = self.sync_from_dispatch_inner(true) {
                if let Ok(mut c) = self.cache.lock() {
                    c.earliest_evicted_ts_ms = Some(
                        c.earliest_evicted_ts_ms
                            .map_or(ev_ts, |prev| prev.min(ev_ts)),
                    );
                }
                return Err(err);
            }
            let c = self.cache.lock().map_err(|_| Error::State)?;
            let group = self.group_config.group;
            return answer_fetch(request, |selector| Ok(lookup_in_cache(&c, group, selector)));
        }
        first_pass
    }

    fn poll(&mut self, mailbox: &Fetch, after: u64, limit: usize) -> Result<DeliveryPage> {
        self.flush_bundle()?;
        {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            rebase_cursors_for_acknowledged(&mut c, after);
        }
        self.sync_from_dispatch_inner(true)?;
        if limit == 0 {
            return Ok(DeliveryPage {
                items: Vec::new(),
                next_cursor: after,
            });
        }
        let c = self.cache.lock().map_err(|_| Error::State)?;
        let list = c.mailboxes.get(&mailbox.selector);
        let mut items = Vec::new();
        let mut next_cursor = after;
        if let Some(entries) = list {
            for &(cursor, id) in entries {
                if cursor <= after {
                    continue;
                }
                if items.len() >= limit {
                    break;
                }
                if let Some(out) = c.records.get(&id) {
                    items.push(DeliveryItem {
                        cursor,
                        bytes: out.bytes.clone(),
                    });
                    next_cursor = cursor;
                }
            }
        }
        Ok(DeliveryPage { items, next_cursor })
    }

    fn stream_id(&mut self) -> Result<Id> {
        let c = self.cache.lock().map_err(|_| Error::State)?;
        Ok(c.stream_epoch_id)
    }

    fn poll_scoped(
        &mut self,
        mailbox: &Fetch,
        cursors: &BTreeMap<Id, u64>,
        limit: usize,
    ) -> Result<ScopedDeliveryPage> {
        self.flush_bundle()?;
        {
            let mut c = self.cache.lock().map_err(|_| Error::State)?;
            let epoch = c.stream_epoch_id;
            // Audit Codex R11-M11: always align against `cursors.get(&epoch).copied().unwrap_or(0)`
            // so the first scoped poll on a fresh stream marks `cursor_aligned = true` and the second
            // poll does not needlessly rebase/redeliver already-acknowledged records!
            let ack = cursors.get(&epoch).copied().unwrap_or(0);
            rebase_cursors_for_acknowledged(&mut c, ack);
        }
        self.sync_from_dispatch_inner(true)?;
        let c = self.cache.lock().map_err(|_| Error::State)?;
        let epoch = c.stream_epoch_id;
        let after = *cursors.get(&epoch).unwrap_or(&0);
        if limit == 0 {
            return Ok(ScopedDeliveryPage {
                stream: epoch,
                page: DeliveryPage {
                    items: Vec::new(),
                    next_cursor: after,
                },
            });
        }
        let mut items = Vec::new();
        let mut next_cursor = after;
        if let Some(entries) = c.mailboxes.get(&mailbox.selector) {
            for &(cursor, id) in entries {
                if cursor <= after {
                    continue;
                }
                if items.len() >= limit {
                    break;
                }
                if let Some(out) = c.records.get(&id) {
                    items.push(DeliveryItem {
                        cursor,
                        bytes: out.bytes.clone(),
                    });
                    next_cursor = cursor;
                }
            }
        }
        Ok(ScopedDeliveryPage {
            stream: epoch,
            page: DeliveryPage { items, next_cursor },
        })
    }
}

/// Audit R8-M12 / Codex R9-M10 / Codex R10-L08: single consistent full cache/epoch reset helper shared
/// by both explicit `rotate_stream_epoch()` AND automatic `u64::MAX` cursor rollover!
fn reset_cache_for_new_epoch(c: &mut LocalObjectCache) -> Id {
    let old = c.stream_epoch_id;
    loop {
        OsRng.fill_bytes(&mut c.stream_epoch_id);
        if c.stream_epoch_id != old {
            break;
        }
    }
    c.global_cursor_seq = 0;
    c.highest_acknowledged_cursor = 0;
    // Audit Neon R12-L04: brand-new random stream epoch starts with cursor 0 known to Coppice!
    c.cursor_aligned = true;
    c.records.clear();
    c.indexes.clear();
    c.mailboxes.clear();
    c.record_order.clear();
    c.record_cursors.clear();
    c.record_source.clear();
    c.earliest_evicted_ts_ms = None;
    c.cached_bytes = 0;
    c.seen_hash_gen = 0;
    c.seen_dispatch_hashes.clear();
    c.seen_hash_order.clear();
    for ts in &mut c.node_last_scan_ms {
        *ts = 0;
    }
    for cont in &mut c.node_pending_continuation_ms {
        *cont = None;
    }
    old
}

/// Audit Neon R9-H02 / Codex R9-M10 / Neon R10-H01 / Codex R10-M12:
/// When a cold transport instance starts over a persistent Coppice client that already persisted
/// `mailbox_cursors[stream_epoch_id] = after`, rebase local cursors whenever `after > global_cursor_seq`
/// OR this cold cache has not yet been aligned (`!c.cursor_aligned && after > 0`) — even if an earlier
/// `fetch()` or `put()` already ingested `>= after` records with cold cursors `1..=N`!
fn rebase_cursors_for_acknowledged(c: &mut LocalObjectCache, after: u64) {
    c.highest_acknowledged_cursor = c.highest_acknowledged_cursor.max(after);
    if after > c.global_cursor_seq || (!c.cursor_aligned && after > 0) {
        let mut to_renumber = 0u64;
        for entries in c.mailboxes.values() {
            for (cur, _) in entries {
                if *cur <= after {
                    to_renumber = to_renumber.saturating_add(1);
                }
            }
        }
        let base = c.global_cursor_seq.max(after);
        // Audit Codex R11-L10: if rebasing would hit/overflow u64::MAX (assigning duplicate max cursors),
        // rotate cleanly to a fresh stream epoch instead of saturating at u64::MAX!
        if base == u64::MAX || base.checked_add(to_renumber).is_none() {
            reset_cache_for_new_epoch(c);
            return;
        }
        c.global_cursor_seq = base;
        for entries in c.mailboxes.values_mut() {
            let mut renumbered = false;
            for (cur, id) in entries.iter_mut() {
                if *cur <= after {
                    c.global_cursor_seq += 1;
                    *cur = c.global_cursor_seq;
                    c.record_cursors.insert(*id, *cur);
                    renumbered = true;
                }
            }
            if renumbered {
                entries.sort_by_key(|(cur, _)| *cur);
            }
        }
    }
    c.cursor_aligned = true;
}

/// Bounded FIFO cache insertion enforcing both record count AND total byte ceilings,
/// while NEVER evicting unacknowledged mailbox records (Audit Neon M-06 / Codex M-03 / R8-M11 / Codex R10-M13).
/// Returns `false` if cache is full of unread mailbox records (signaling backpressure to caller).
fn ingest_publication_bounded(
    c: &mut LocalObjectCache,
    pub_rec: Publication,
    source_meta: Option<([u8; 32], u64)>,
) -> bool {
    let id = pub_rec.ciphertext;
    if c.records.contains_key(&id) {
        // Audit Codex R11-M12: attach Dispatch source metadata when a previously locally-flushed
        // record is later observed from Dispatch, so eviction can clear its dedup hash and rehydrate!
        if let Some(meta) = source_meta {
            c.record_source.entry(id).or_insert(meta);
        }
        return true;
    }
    let rec_len = pub_rec.bytes.len();
    if rec_len > MAX_CACHED_BYTES {
        return false;
    }
    while c.records.len() >= MAX_CACHED_RECORDS
        || c.cached_bytes.saturating_add(rec_len) > MAX_CACHED_BYTES
    {
        // Find oldest evictable record (either non-mailbox OR already acknowledged by Coppice!)
        let evict_pos = c.record_order.iter().position(|cid| {
            c.record_cursors
                .get(cid)
                .map(|&cur| cur <= c.highest_acknowledged_cursor)
                .unwrap_or(true)
        });
        let Some(pos) = evict_pos else {
            return false; // Backpressure: refuse to evict unread mailbox records!
        };
        let Some(oldest_id) = c.record_order.remove(pos) else {
            return false;
        };
        c.record_cursors.remove(&oldest_id);
        // Audit Codex R10-M13: clear obsolete bundle dedup marker and remember earliest evicted timestamp
        // so a later dependency `fetch()` can rehydrate evicted non-mailbox objects from Dispatch!
        if let Some((src_hash, src_ts)) = c.record_source.remove(&oldest_id) {
            c.seen_dispatch_hashes.remove(&src_hash);
            c.earliest_evicted_ts_ms = Some(
                c.earliest_evicted_ts_ms
                    .map_or(src_ts, |prev| prev.min(src_ts)),
            );
        }
        if let Some(evicted) = c.records.remove(&oldest_id) {
            c.cached_bytes = c.cached_bytes.saturating_sub(evicted.bytes.len());
            if let Some(set) = c.indexes.get_mut(&evicted.selector) {
                set.remove(&oldest_id);
                if set.is_empty() {
                    c.indexes.remove(&evicted.selector);
                }
            }
            if let Some(mb) = evicted.mailbox {
                if let Some(entries) = c.mailboxes.get_mut(&mb) {
                    entries.retain(|(_, eid)| *eid != oldest_id);
                    if entries.is_empty() {
                        c.mailboxes.remove(&mb);
                    }
                }
            }
        }
    }
    let selector = pub_rec.selector;
    let mailbox = pub_rec.mailbox;
    if mailbox.is_some() && c.global_cursor_seq == u64::MAX {
        // Audit R7-M09 / Codex R10-L08: full consistent epoch rollover before inserting new mailbox record!
        reset_cache_for_new_epoch(c);
    }
    c.indexes.entry(selector).or_default().insert(id);
    if let Some(mb) = mailbox {
        c.global_cursor_seq += 1;
        let next_cur = c.global_cursor_seq;
        c.record_cursors.insert(id, next_cur);
        let entries = c.mailboxes.entry(mb).or_default();
        if !entries.iter().any(|(_, eid)| *eid == id) {
            entries.push((next_cur, id));
        }
    }
    if let Some(meta) = source_meta {
        c.record_source.insert(id, meta);
    }
    c.cached_bytes = c.cached_bytes.saturating_add(rec_len);
    c.record_order.push_back(id);
    c.records.insert(id, pub_rec);
    true
}

fn lookup_in_cache(c: &LocalObjectCache, _group: Id, selector: Id) -> Vec<Vec<u8>> {
    if let Some(out) = c.records.get(&selector) {
        vec![out.bytes.clone()]
    } else {
        c.indexes
            .get(&selector)
            .into_iter()
            .flat_map(|ids| ids.iter())
            .filter_map(|id| c.records.get(id).map(|o| o.bytes.clone()))
            .collect()
    }
}

fn encode_bundle(items: &[PendingBundleItem]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(BUNDLE_MAGIC);
    out.extend_from_slice(&(items.len() as u16).to_be_bytes());
    for item in items {
        let (kind, data) = item.wire();
        out.push(kind);
        out.extend_from_slice(&(data.len() as u32).to_be_bytes());
        out.extend_from_slice(data);
    }
    out
}

fn decode_bundle(buf: &[u8]) -> Result<Vec<(u8, Vec<u8>)>> {
    if buf.len() < 6 || &buf[..4] != BUNDLE_MAGIC {
        return Err(Error::Malformed);
    }
    let count = u16::from_be_bytes([buf[4], buf[5]]) as usize;
    let max_possible = (buf.len() - 6) / 5;
    if count > max_possible {
        return Err(Error::Malformed);
    }
    let mut pos = 6usize;
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        let header_end = pos.checked_add(5).ok_or(Error::Malformed)?;
        if header_end > buf.len() {
            return Err(Error::Malformed);
        }
        let kind = buf[pos];
        let len = usize::try_from(u32::from_be_bytes([
            buf[pos + 1],
            buf[pos + 2],
            buf[pos + 3],
            buf[pos + 4],
        ]))
        .map_err(|_| Error::Malformed)?;
        pos = header_end;
        let item_end = pos.checked_add(len).ok_or(Error::Malformed)?;
        if item_end > buf.len() {
            return Err(Error::Malformed);
        }
        out.push((kind, buf[pos..item_end].to_vec()));
        pos = item_end;
    }
    // Audit R4-L02: reject trailing garbage bytes after declared item count!
    if pos != buf.len() {
        return Err(Error::Malformed);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use coppice_client::FetchKind;
    use std::collections::BTreeMap;

    #[test]
    fn quil_transport_rebases_cursor_after_restart_and_resets_cleanly_on_epoch_rotation() {
        let mut chat_addr = [0u8; 32];
        chat_addr[0] = 0x11;
        chat_addr[31] = 0x22;
        let node = DispatchNode::new(1_000_000);
        let group = [0x33u8; 32];
        let cfg = DeliveryConfig {
            group,
            control_capability: [0x99u8; 32],
            authority_key: vec![0x44u8; 32],
        };
        let mut t1 = QuilDispatchTransport::new(chat_addr, vec![node.clone()], cfg.clone()).unwrap();
        let epoch1 = t1.stream_epoch_id().unwrap();

        // Simulate cold restart where Coppice already persisted cursor = 5 for `epoch1`
        let mb_selector = [0x55u8; 32];
        let pub_rec = Publication {
            group,
            selector: [0x66u8; 32],
            mailbox: Some(mb_selector),
            ciphertext: [0x77u8; 32],
            dependencies: Vec::new(),
            retention: None,
            bytes: vec![1, 2, 3, 4],
        };
        let mut c = t1.cache.lock().unwrap();
        // Audit Neon R10-H01 / Codex R10-M12: simulate fetch() preloading 6 records (> after=5!)
        // BEFORE the first poll_scoped(after=5)! None of the 6 records may be skipped!
        for i in 1u8..=6u8 {
            let mut rec = pub_rec.clone();
            rec.ciphertext = [0x70u8 + i; 32];
            rec.bytes = vec![i, 2, 3, 4];
            assert!(ingest_publication_bounded(&mut c, rec, None));
        }
        assert_eq!(c.global_cursor_seq, 6);
        drop(c);

        let mb_fetch = Fetch {
            selector: mb_selector,
            authorization: [0u8; 32],
            kind: FetchKind::Object,
        };
        let mut cursors = BTreeMap::new();
        cursors.insert(epoch1, 5);
        // poll_scoped must rebase ALL 5 preloaded cold cursors (1..=5) above 6 so all 6 records are delivered!
        let page = t1.poll_scoped(&mb_fetch, &cursors, 10).unwrap();
        assert_eq!(page.stream, epoch1);
        assert_eq!(page.page.items.len(), 6);
        assert_eq!(page.page.items[0].cursor, 6);
        assert_eq!(page.page.items[5].cursor, 11);
        assert_eq!(page.page.next_cursor, 11);

        // Rotate epoch: must clear dedup hashes, indexes, and records cleanly
        let old_epoch = t1.rotate_stream_epoch().unwrap();
        assert_eq!(old_epoch, epoch1);
        assert_ne!(t1.stream_epoch_id().unwrap(), epoch1);
        let c2 = t1.cache.lock().unwrap();
        assert!(c2.records.is_empty());
        assert!(c2.mailboxes.is_empty());
        assert!(c2.seen_dispatch_hashes.is_empty());
        assert!(c2.seen_hash_order.is_empty());
        assert_eq!(c2.global_cursor_seq, 0);
    }

    #[test]
    fn quil_transport_first_scoped_poll_does_not_redeliver_and_bounds_seen_hash_queue() {
        let mut chat_addr = [0u8; 32];
        chat_addr[0] = 0x12;
        chat_addr[31] = 0x34;
        let node = DispatchNode::new(1_000_000);
        let group = [0x44u8; 32];
        let cfg = DeliveryConfig {
            group,
            control_capability: [0x88u8; 32],
            authority_key: vec![0x55u8; 32],
        };
        let mut transport =
            QuilDispatchTransport::new(chat_addr, vec![node.clone()], cfg.clone()).unwrap();
        let epoch = transport.stream_epoch_id().unwrap();
        let mb_selector = [0x66u8; 32];
        let mb_fetch = Fetch {
            selector: mb_selector,
            authorization: [0u8; 32],
            kind: FetchKind::Object,
        };

        // Preload 2 records on a brand-new stream (empty cursor map)
        {
            let mut c = transport.cache.lock().unwrap();
            for i in 1u8..=2u8 {
                let rec = Publication {
                    group,
                    selector: [0x70u8 + i; 32],
                    mailbox: Some(mb_selector),
                    ciphertext: [0x80u8 + i; 32],
                    dependencies: Vec::new(),
                    retention: None,
                    bytes: vec![i, 9, 8, 7],
                };
                assert!(ingest_publication_bounded(&mut c, rec, None));
            }
        }
        let empty_cursors = BTreeMap::new();
        let p1 = transport.poll_scoped(&mb_fetch, &empty_cursors, 10).unwrap();
        assert_eq!(p1.page.items.len(), 2);
        assert_eq!(p1.page.next_cursor, 2);

        // Audit Codex R11-M11: second poll with acknowledged cursor=2 must NOT redeliver!
        let mut acked = BTreeMap::new();
        acked.insert(epoch, p1.page.next_cursor);
        let p2 = transport.poll_scoped(&mb_fetch, &acked, 10).unwrap();
        assert!(p2.page.items.is_empty());
        assert_eq!(p2.page.next_cursor, 2);

        // Audit Codex R11-M12: duplicate ingestion of a locally flushed record attaches record_source
        let existing_id = [0x81u8; 32];
        {
            let mut c = transport.cache.lock().unwrap();
            assert!(!c.record_source.contains_key(&existing_id));
            let dup = Publication {
                group,
                selector: [0x71u8; 32],
                mailbox: Some(mb_selector),
                ciphertext: existing_id,
                dependencies: Vec::new(),
                retention: None,
                bytes: vec![1, 9, 8, 7],
            };
            assert!(ingest_publication_bounded(
                &mut c,
                dup,
                Some(([0xAAu8; 32], 1_000_500))
            ));
            assert_eq!(
                c.record_source.get(&existing_id),
                Some(&([0xAAu8; 32], 1_000_500))
            );
        }

        // Audit Neon R11-M01 / Codex R11-M13: sustained turnover > MAX_SEEN_HASHES + MAX_CACHED_RECORDS
        // keeps BOTH seen_dispatch_hashes and seen_hash_order strictly <= MAX_SEEN_HASHES!
        {
            let mut c = transport.cache.lock().unwrap();
            for seq in 0u64..(MAX_SEEN_HASHES as u64 + 5_000) {
                let mut id = [0u8; 32];
                id[..8].copy_from_slice(&seq.to_be_bytes());
                let mut hash = [0u8; 32];
                hash[..8].copy_from_slice(&seq.to_le_bytes());
                let rec = Publication {
                    group,
                    selector: id,
                    mailbox: None,
                    ciphertext: id,
                    dependencies: Vec::new(),
                    retention: None,
                    bytes: vec![1, 2, 3, 4],
                };
                assert!(ingest_publication_bounded(&mut c, rec, Some((hash, 1_000_000 + seq))));
                c.seen_hash_gen = c.seen_hash_gen.wrapping_add(1);
                let gen = c.seen_hash_gen;
                c.seen_dispatch_hashes.insert(hash, gen);
                c.seen_hash_order.push_back((gen, hash));
                while c.seen_dispatch_hashes.len() > MAX_SEEN_HASHES
                    || c.seen_hash_order.len() > MAX_SEEN_HASHES
                {
                    let Some((oldest_gen, oldest_hash)) = c.seen_hash_order.pop_front() else {
                        break;
                    };
                    if c.seen_dispatch_hashes.get(&oldest_hash) == Some(&oldest_gen) {
                        c.seen_dispatch_hashes.remove(&oldest_hash);
                    }
                }
            }
            assert!(c.seen_dispatch_hashes.len() <= MAX_SEEN_HASHES);
            assert!(c.seen_hash_order.len() <= MAX_SEEN_HASHES);
            assert!(c.records.len() <= MAX_CACHED_RECORDS);
        }

        // Audit Codex R11-L10: rebasing at u64::MAX rotates cleanly instead of duplicating u64::MAX
        {
            let mut c = transport.cache.lock().unwrap();
            let old_ep = c.stream_epoch_id;
            rebase_cursors_for_acknowledged(&mut c, u64::MAX);
            assert_ne!(c.stream_epoch_id, old_ep);
            assert_eq!(c.global_cursor_seq, 0);
        }
    }
}
