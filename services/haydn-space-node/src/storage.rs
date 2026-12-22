use crate::model::ChannelEvent;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct EventOverlay {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub edited_body: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub edited_at_ms: Option<u64>,
    #[serde(default)]
    pub deleted: bool,
    #[serde(default)]
    pub pinned: bool,
    #[serde(default)]
    pub reactions: BTreeMap<String, Vec<String>>,
    /// Monotonic local/replicated mutation timestamp for offline client reconciliation (H11).
    #[serde(default)]
    pub updated_at_ms: u64,
}

/// Immutable Segmented Append-Only Log (16 MiB segments, sparse byte-offset index,
/// crash-safe tail truncation, O(1) instant `unlink` expiry, compact per-block inverted
/// word search index, and atomic staged mutation overlay for edits/deletes/pins/reactions).
pub struct SegmentedChannelLog {
    dir: PathBuf,
    max_segment_bytes: u64,
    next_seq: u64,
    active_seg_id: u64,
    active_seg_bytes: u64,
    /// seg_id -> (min_seq, max_seq, max_created_at_ms, path)
    segments: BTreeMap<u64, SegmentMeta>,
    /// Persistent open append handle for the active segment.
    active_file: Option<(u64, File)>,
    /// seq -> (seg_id, file_byte_offset, payload_len)
    index: BTreeMap<u64, (u64, u64, u32)>,
    /// event_id -> seq for O(1) edit/delete/pin/react & idempotent retry deduplication (H12)
    event_id_to_seq: HashMap<String, u64>,
    /// Overlay mutations persisted atomically in `overlays.json` (segments stay immutable!)
    overlays: HashMap<String, EventOverlay>,
    /// Compact inverted word index: normalized token -> sorted block_ids (block = seq / 256)
    search_blocks: HashMap<String, BTreeSet<u64>>,
}

#[derive(Debug, Clone)]
struct SegmentMeta {
    min_seq: u64,
    max_seq: u64,
    max_created_at_ms: u64,
    path: PathBuf,
}

impl SegmentedChannelLog {
    pub fn open(dir: impl AsRef<Path>, max_segment_bytes: u64) -> io::Result<Self> {
        let dir = dir.as_ref().to_path_buf();
        fs::create_dir_all(&dir)?;
        let mut log = Self {
            dir,
            max_segment_bytes: max_segment_bytes.max(4096),
            next_seq: 1,
            active_seg_id: 1,
            active_seg_bytes: 0,
            segments: BTreeMap::new(),
            active_file: None,
            index: BTreeMap::new(),
            event_id_to_seq: HashMap::new(),
            overlays: HashMap::new(),
            search_blocks: HashMap::new(),
        };
        log.load_overlays();
        log.recover_from_disk()?;
        Ok(log)
    }

    fn segment_path(&self, seg_id: u64) -> PathBuf {
        self.dir.join(format!("seg-{seg_id:08}.log"))
    }

    fn overlays_path(&self) -> PathBuf {
        self.dir.join("overlays.json")
    }

    fn load_overlays(&mut self) {
        if let Ok(raw) = fs::read(self.overlays_path()) {
            if let Ok(map) = serde_json::from_slice::<HashMap<String, EventOverlay>>(&raw) {
                self.overlays = map;
            }
        }
    }

    fn persist_overlays_map(&self, map: &HashMap<String, EventOverlay>) -> io::Result<()> {
        let bytes = serde_json::to_vec(map)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        let tmp = self.dir.join("overlays.json.tmp");
        {
            let mut f = File::create(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_data()?;
        }
        fs::rename(tmp, self.overlays_path())?;
        Ok(())
    }

    fn apply_overlay(&self, mut ev: ChannelEvent) -> ChannelEvent {
        if let Some(ov) = self.overlays.get(&ev.event_id) {
            if ov.deleted {
                ev.body.clear();
                ev.deleted = true;
                ev.pinned = false;
                ev.reactions.clear();
                ev.signature_verified = false;
                ev.author_signature_hex.clear();
            } else {
                if let Some(ref edited) = ov.edited_body {
                    ev.body = edited.clone();
                    // Audit H17: never display the original body's signature badge on edited content!
                    ev.signature_verified = false;
                    ev.author_signature_hex.clear();
                }
                ev.edited_at_ms = ov.edited_at_ms;
                ev.pinned = ov.pinned;
                ev.reactions = ov.reactions.clone();
            }
        }
        ev
    }

    fn recover_from_disk(&mut self) -> io::Result<()> {
        let mut seg_ids = Vec::new();
        for entry in fs::read_dir(&self.dir)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().to_string();
            if let Some(stem) = name.strip_prefix("seg-").and_then(|s| s.strip_suffix(".log")) {
                if let Ok(id) = stem.parse::<u64>() {
                    seg_ids.push(id);
                }
            }
        }
        seg_ids.sort_unstable();
        let last_seg_id = seg_ids.last().copied();
        for seg_id in seg_ids {
            let path = self.segment_path(seg_id);
            let mut file = OpenOptions::new().read(true).write(true).open(&path)?;
            let file_len = file.metadata()?.len();
            let mut pos = 0u64;
            let mut min_seq = u64::MAX;
            let mut max_seq = 0u64;
            let mut max_ts = 0u64;
            let mut valid_len = 0u64;
            let mut torn_tail_confirmed = false;

            while pos < file_len {
                if pos + 8 > file_len {
                    // Audit H07: incomplete 8-byte header at EOF -> confirmed torn tail!
                    torn_tail_confirmed = true;
                    break;
                }
                file.seek(SeekFrom::Start(pos))?;
                let mut hdr = [0u8; 8];
                if let Err(e) = file.read_exact(&mut hdr) {
                    if e.kind() == io::ErrorKind::UnexpectedEof {
                        torn_tail_confirmed = true;
                        break;
                    }
                    return Err(e);
                }
                let frame_len = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
                let expected_crc = u32::from_be_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
                if frame_len == 0 || frame_len > 1024 * 1024 {
                    if Some(seg_id) == last_seg_id && pos + 8 + 64 >= file_len {
                        torn_tail_confirmed = true;
                    }
                    break;
                }
                if pos + 8 + frame_len > file_len {
                    // Confirmed incomplete final frame at EOF!
                    torn_tail_confirmed = true;
                    break;
                }
                let mut payload = vec![0u8; frame_len as usize];
                if let Err(e) = file.read_exact(&mut payload) {
                    if e.kind() == io::ErrorKind::UnexpectedEof {
                        torn_tail_confirmed = true;
                        break;
                    }
                    return Err(e);
                }
                if crc32_simple(&payload) != expected_crc {
                    // Audit H07: only truncate if this is the very final frame of the active segment;
                    // never destructively truncate interior corruption!
                    if Some(seg_id) == last_seg_id && pos + 8 + frame_len == file_len {
                        torn_tail_confirmed = true;
                    }
                    break;
                }
                let Ok(ev) = serde_json::from_slice::<ChannelEvent>(&payload) else {
                    if Some(seg_id) == last_seg_id && pos + 8 + frame_len == file_len {
                        torn_tail_confirmed = true;
                    }
                    break;
                };
                min_seq = min_seq.min(ev.seq);
                max_seq = max_seq.max(ev.seq);
                max_ts = max_ts.max(ev.created_at_ms);
                self.next_seq = self.next_seq.max(ev.seq + 1);
                self.index
                    .insert(ev.seq, (seg_id, pos + 8, frame_len as u32));
                self.event_id_to_seq.insert(ev.event_id.clone(), ev.seq);
                let effective = self.apply_overlay(ev);
                if !effective.deleted {
                    self.index_event_words(&effective);
                }
                pos += 8 + frame_len;
                valid_len = pos;
            }
            // Audit H07: only truncate confirmed torn tail at EOF on the active segment.
            if torn_tail_confirmed && valid_len < file_len {
                file.set_len(valid_len)?;
                file.sync_data()?;
            }
            if max_seq > 0 {
                self.segments.insert(
                    seg_id,
                    SegmentMeta {
                        min_seq,
                        max_seq,
                        max_created_at_ms: max_ts,
                        path,
                    },
                );
                self.active_seg_id = seg_id;
                self.active_seg_bytes = valid_len;
            }
        }
        Ok(())
    }

    pub fn latest_seq(&self) -> u64 {
        self.next_seq.saturating_sub(1)
    }

    pub fn append(&mut self, mut event: ChannelEvent) -> io::Result<ChannelEvent> {
        // Audit H12: idempotent retry deduplication by client-provided `event_id`!
        if let Some(existing) = self.get_by_event_id(&event.event_id)? {
            return Ok(existing);
        }
        let seq = self.next_seq;
        event.seq = seq;
        self.append_with_exact_seq(event)
    }

    /// Used by both local appends and Phase 5 hub-to-hub standby replication.
    pub fn append_with_exact_seq(&mut self, event: ChannelEvent) -> io::Result<ChannelEvent> {
        let seq = event.seq;
        if let Some(&(s_id, off, len)) = self.index.get(&seq) {
            if let Some(existing) = self.read_record(s_id, off, len)? {
                return Ok(existing);
            }
            return Ok(event);
        }
        let payload = serde_json::to_vec(&event)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        let frame_total = 8 + payload.len() as u64;

        if self.active_seg_bytes > 0 && self.active_seg_bytes + frame_total > self.max_segment_bytes
        {
            self.active_seg_id += 1;
            self.active_seg_bytes = 0;
            self.active_file = None;
        }
        let seg_id = self.active_seg_id;
        let path = self.segment_path(seg_id);
        let need_open = self.active_file.as_ref().is_none_or(|(id, _)| *id != seg_id);
        if need_open {
            let f = OpenOptions::new().create(true).read(true).append(true).open(&path)?;
            self.active_file = Some((seg_id, f));
        }
        let file = &mut self.active_file.as_mut().unwrap().1;
        // Audit H06: capture pre-append file length and roll back on any write/sync failure!
        let pre_len = file.metadata()?.len();
        let offset = pre_len;
        let crc = crc32_simple(&payload);
        let mut hdr = [0u8; 8];
        hdr[..4].copy_from_slice(&(payload.len() as u32).to_be_bytes());
        hdr[4..8].copy_from_slice(&crc.to_be_bytes());
        if let Err(err) = file
            .write_all(&hdr)
            .and_then(|_| file.write_all(&payload))
            .and_then(|_| file.sync_data())
        {
            let _ = file.set_len(pre_len);
            let _ = file.sync_data();
            self.active_file = None;
            return Err(err);
        }

        self.active_seg_bytes = pre_len + frame_total;
        self.next_seq = self.next_seq.max(seq + 1);
        self.index
            .insert(seq, (seg_id, offset + 8, payload.len() as u32));
        self.event_id_to_seq.insert(event.event_id.clone(), seq);
        self.segments
            .entry(seg_id)
            .and_modify(|m| {
                m.max_seq = m.max_seq.max(seq);
                m.max_created_at_ms = m.max_created_at_ms.max(event.created_at_ms);
            })
            .or_insert(SegmentMeta {
                min_seq: seq,
                max_seq: seq,
                max_created_at_ms: event.created_at_ms,
                path,
            });
        let effective = self.apply_overlay(event);
        if !effective.deleted {
            self.index_event_words(&effective);
        }
        Ok(effective)
    }

    pub fn get_by_event_id(&self, event_id: &str) -> io::Result<Option<ChannelEvent>> {
        let Some(&seq) = self.event_id_to_seq.get(event_id) else {
            return Ok(None);
        };
        let Some(&(seg_id, offset, len)) = self.index.get(&seq) else {
            return Ok(None);
        };
        self.read_record(seg_id, offset, len)
    }

    /// Audit H08: stage overlay clone, persist atomically to disk FIRST, then publish to memory!
    fn commit_overlay_mutation<F>(&mut self, event_id: &str, mutate: F) -> io::Result<Option<ChannelEvent>>
    where
        F: FnOnce(&mut EventOverlay),
    {
        let Some(existing) = self.get_by_event_id(event_id)? else {
            return Ok(None);
        };
        let mut staged = self.overlays.clone();
        let ov = staged.entry(event_id.to_string()).or_default();
        mutate(ov);
        self.persist_overlays_map(&staged)?;
        self.overlays = staged;
        let updated = self.apply_overlay(existing);
        if !updated.deleted {
            self.index_event_words(&updated);
        }
        Ok(Some(updated))
    }

    pub fn edit_event(
        &mut self,
        event_id: &str,
        new_body: String,
        edited_at_ms: u64,
    ) -> io::Result<Option<ChannelEvent>> {
        let Some(existing) = self.get_by_event_id(event_id)? else {
            return Ok(None);
        };
        if existing.deleted {
            return Ok(None);
        }
        self.commit_overlay_mutation(event_id, |ov| {
            ov.edited_body = Some(new_body);
            ov.edited_at_ms = Some(edited_at_ms);
            ov.updated_at_ms = edited_at_ms;
        })
    }

    pub fn delete_event(&mut self, event_id: &str, now_ms: u64) -> io::Result<Option<ChannelEvent>> {
        self.commit_overlay_mutation(event_id, |ov| {
            ov.deleted = true;
            ov.pinned = false;
            ov.edited_body = None;
            ov.reactions.clear();
            ov.updated_at_ms = now_ms;
        })
    }

    pub fn toggle_pin(&mut self, event_id: &str, pinned: bool, now_ms: u64) -> io::Result<Option<ChannelEvent>> {
        let Some(existing) = self.get_by_event_id(event_id)? else {
            return Ok(None);
        };
        if existing.deleted {
            return Ok(None);
        }
        self.commit_overlay_mutation(event_id, |ov| {
            ov.pinned = pinned;
            ov.updated_at_ms = now_ms;
        })
    }

    pub fn toggle_reaction(
        &mut self,
        event_id: &str,
        emoji: &str,
        account_id_hex: &str,
        now_ms: u64,
    ) -> io::Result<Option<ChannelEvent>> {
        let Some(existing) = self.get_by_event_id(event_id)? else {
            return Ok(None);
        };
        if existing.deleted {
            return Ok(None);
        }
        self.commit_overlay_mutation(event_id, |ov| {
            if !ov.reactions.contains_key(emoji) && ov.reactions.len() >= 32 {
                return;
            }
            let reactors = ov.reactions.entry(emoji.to_string()).or_default();
            if let Some(pos) = reactors.iter().position(|a| a == account_id_hex) {
                reactors.remove(pos);
                if reactors.is_empty() {
                    ov.reactions.remove(emoji);
                }
            } else {
                reactors.push(account_id_hex.to_string());
            }
            ov.updated_at_ms = now_ms;
        })
    }

    pub fn export_overlays(&self) -> HashMap<String, EventOverlay> {
        self.overlays.clone()
    }

    /// Audit H04: reconcile replicated edits/deletes/pins/reactions onto standby hubs!
    pub fn merge_overlays(&mut self, incoming: HashMap<String, EventOverlay>) -> io::Result<()> {
        let mut staged = self.overlays.clone();
        let mut changed = false;
        for (eid, ov) in incoming {
            let replace = match staged.get(&eid) {
                None => true,
                Some(prev) => ov.updated_at_ms >= prev.updated_at_ms || (ov.deleted && !prev.deleted),
            };
            if replace {
                staged.insert(eid, ov);
                changed = true;
            }
        }
        if !changed {
            return Ok(());
        }
        self.persist_overlays_map(&staged)?;
        self.overlays = staged;
        let ids: Vec<String> = self.overlays.keys().cloned().collect();
        for eid in ids {
            if let Ok(Some(ev)) = self.get_by_event_id(&eid) {
                if !ev.deleted {
                    self.index_event_words(&ev);
                }
            }
        }
        Ok(())
    }

    /// Audit H11: return events whose overlay mutated after `since_ms` for offline reconciliation.
    pub fn events_mutated_since(&self, since_ms: u64, limit: usize) -> io::Result<Vec<ChannelEvent>> {
        let cap = limit.clamp(1, 200);
        let mut out = Vec::new();
        for (eid, ov) in &self.overlays {
            if ov.updated_at_ms > since_ms {
                if let Some(ev) = self.get_by_event_id(eid)? {
                    out.push(ev);
                    if out.len() >= cap {
                        break;
                    }
                }
            }
        }
        out.sort_by_key(|e| e.seq);
        Ok(out)
    }

    /// Audit H03: read ALL events in this channel for complete standby replication (no 200-msg truncation!).
    pub fn read_all(&self) -> io::Result<Vec<ChannelEvent>> {
        let mut out = Vec::with_capacity(self.index.len());
        let mut handles: HashMap<u64, File> = HashMap::new();
        for (&_seq, &(seg_id, offset, len)) in &self.index {
            if let Some(ev) = self.read_record_cached(seg_id, offset, len, &mut handles)? {
                out.push(ev);
            }
        }
        Ok(out)
    }

    pub fn pinned_events(&self) -> io::Result<Vec<ChannelEvent>> {
        let mut pinned_ids: Vec<String> = self
            .overlays
            .iter()
            .filter(|(_, ov)| ov.pinned && !ov.deleted)
            .map(|(id, _)| id.clone())
            .collect();
        pinned_ids.sort();
        let mut out = Vec::new();
        for id in pinned_ids {
            if let Some(ev) = self.get_by_event_id(&id)? {
                out.push(ev);
            }
        }
        out.sort_by_key(|e| e.seq);
        Ok(out)
    }

    pub fn read_after(&self, after_seq: u64, limit: usize) -> io::Result<Vec<ChannelEvent>> {
        let cap = limit.clamp(1, 200);
        let mut out = Vec::with_capacity(cap);
        let mut handles: HashMap<u64, File> = HashMap::new();
        for (&_seq, &(seg_id, offset, len)) in self.index.range((after_seq + 1)..).take(cap) {
            if let Some(ev) = self.read_record_cached(seg_id, offset, len, &mut handles)? {
                out.push(ev);
            }
        }
        Ok(out)
    }

    /// Paginate older history strictly before `before_seq` (returned in ascending `seq` order).
    pub fn read_before(&self, before_seq: u64, limit: usize) -> io::Result<Vec<ChannelEvent>> {
        if before_seq <= 1 {
            return Ok(Vec::new());
        }
        let cap = limit.clamp(1, 200);
        let mut out = Vec::with_capacity(cap);
        let mut handles: HashMap<u64, File> = HashMap::new();
        for (&_seq, &(seg_id, offset, len)) in self.index.range(..before_seq).rev().take(cap) {
            if let Some(ev) = self.read_record_cached(seg_id, offset, len, &mut handles)? {
                out.push(ev);
            }
        }
        out.reverse();
        Ok(out)
    }

    pub fn latest_event(&self) -> io::Result<Option<ChannelEvent>> {
        let Some((&_seq, &(seg_id, offset, len))) = self.index.iter().next_back() else {
            return Ok(None);
        };
        self.read_record(seg_id, offset, len)
    }

    /// Block-level inverted search (`seq / 256` blocks) avoiding SQLite FTS5 bloat.
    pub fn search(&self, query: &str, limit: usize) -> io::Result<Vec<ChannelEvent>> {
        let tokens = tokenize_words(query);
        if tokens.is_empty() {
            return Ok(Vec::new());
        }
        let mut candidate_blocks: Option<BTreeSet<u64>> = None;
        for tok in &tokens {
            let Some(blocks) = self.search_blocks.get(tok) else {
                return Ok(Vec::new());
            };
            candidate_blocks = Some(match candidate_blocks {
                None => blocks.clone(),
                Some(prev) => prev.intersection(blocks).copied().collect(),
            });
        }
        let Some(blocks) = candidate_blocks else {
            return Ok(Vec::new());
        };
        let needle = query.trim().to_lowercase();
        let cap = limit.clamp(1, 100);
        let mut hits = Vec::new();
        let mut handles: HashMap<u64, File> = HashMap::new();
        for blk in blocks.into_iter().rev() {
            let start = blk * 256;
            let end = start + 255;
            for (&_seq, &(seg_id, offset, len)) in self.index.range(start..=end).rev() {
                if let Some(ev) = self.read_record_cached(seg_id, offset, len, &mut handles)? {
                    if !ev.deleted && ev.body.to_lowercase().contains(&needle) {
                        hits.push(ev);
                        if hits.len() >= cap {
                            return Ok(hits);
                        }
                    }
                }
            }
        }
        Ok(hits)
    }

    /// O(1) rolling segment expiration via `fs::remove_file` (zero SQLite `VACUUM` stall!).
    pub fn expire_segments_older_than(&mut self, cutoff_ms: u64) -> io::Result<usize> {
        let expired: Vec<u64> = self
            .segments
            .iter()
            .filter(|(&seg_id, meta)| {
                seg_id != self.active_seg_id && meta.max_created_at_ms < cutoff_ms
            })
            .map(|(&seg_id, _)| seg_id)
            .collect();
        let mut dropped = 0usize;
        for seg_id in expired {
            if let Some(meta) = self.segments.remove(&seg_id) {
                let _ = fs::remove_file(&meta.path);
                for seq in meta.min_seq..=meta.max_seq {
                    self.index.remove(&seq);
                }
                dropped += 1;
            }
        }
        Ok(dropped)
    }

    pub fn segment_count(&self) -> usize {
        self.segments.len()
    }

    fn read_record_cached(
        &self,
        seg_id: u64,
        offset: u64,
        len: u32,
        handles: &mut HashMap<u64, File>,
    ) -> io::Result<Option<ChannelEvent>> {
        let file = match handles.entry(seg_id) {
            std::collections::hash_map::Entry::Occupied(e) => e.into_mut(),
            std::collections::hash_map::Entry::Vacant(e) => {
                let Some(meta) = self.segments.get(&seg_id) else {
                    return Ok(None);
                };
                e.insert(File::open(&meta.path)?)
            }
        };
        file.seek(SeekFrom::Start(offset))?;
        let mut buf = vec![0u8; len as usize];
        file.read_exact(&mut buf)?;
        let ev = serde_json::from_slice::<ChannelEvent>(&buf)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        Ok(Some(self.apply_overlay(ev)))
    }

    fn read_record(&self, seg_id: u64, offset: u64, len: u32) -> io::Result<Option<ChannelEvent>> {
        let mut handles = HashMap::new();
        self.read_record_cached(seg_id, offset, len, &mut handles)
    }

    fn index_event_words(&mut self, ev: &ChannelEvent) {
        let block = ev.seq / 256;
        for tok in tokenize_words(&ev.body) {
            self.search_blocks.entry(tok).or_default().insert(block);
        }
    }
}

fn tokenize_words(text: &str) -> Vec<String> {
    text.split(|c: char| !c.is_alphanumeric())
        .map(|s| s.trim().to_lowercase())
        .filter(|s| s.len() >= 2)
        .collect()
}

fn crc32_simple(bytes: &[u8]) -> u32 {
    let mut crc: u32 = 0xFFFF_FFFF;
    for &b in bytes {
        crc ^= b as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}
