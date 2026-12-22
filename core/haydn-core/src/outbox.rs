//! Crash-safe checked DM outbox built over `coppice-client`.
//!
//! Enforces every mandatory send contract from `docs/HAYDN-UNIFIED-PLAN.md` §3 and Round-2 audits:
//! 1. Persist immutable encoded event bytes + positive monotonic `u64` sequence inside a
//!    ChaCha20-Poly1305 encrypted journal bound to `(device, group)` AAD with exclusive file lock
//!    and atomic candidate persistence before in-memory commit (Audit R2-M03, L-02).
//! 2. Separate `create_encrypted` vs `open_encrypted(..., min_generation)` so missing files never
//!    silently reset a sequence allocator and rollback below `min_generation` fails closed.
//! 3. Provide [`EgressFence`] + [`FencedTransport`] so once device revocation or audience conflict
//!    is learned, ALL outbound `put`/`register` calls — including already-prepared SDK ciphertexts
//!    flushed by `Driver::poll_delivery()` — are strictly blocked (Audit R2-C02).
//! 4. Retire ONLY fully resolved contiguous prefixes via `retire_sends_through` before the 4,096 cap.

use crate::constants::{
    COPPICE_MAX_UNRETIRED_SENDS, HAYDN_MAX_TRANSPORT_EVENT_BYTES, HAYDN_RETIRE_SOFT_LIMIT,
};
use crate::event::HaydnEvent;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};
use coppice_client::audience::{AccountMember, FixedAccounts};
use coppice_client::identity::AccountStatement;
use coppice_client::{
    Client, DeliveryPage, DeliveryRegistration, Driver, DriverOptions, DriverReport, Error, Fetch,
    FinalityCertificate, Id, MembershipService, Outbound, OwnerUpdatePage, Result as CoppiceResult,
    ScopedDeliveryPage, SendOperation, Store, Transport,
};
use rand_core::{OsRng, RngCore};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use thiserror::Error;
use zeroize::Zeroizing;

/// Shared revocation/conflict egress fence (Audit R2-C02, R4-H05).
/// Once engaged, [`FencedTransport`] rejects ALL transport operations —
/// preventing `Driver::poll()` / `Driver::poll_delivery()` from uploading already-prepared
/// ciphertexts to a revoked device! Clearing is restricted strictly to durable reconciliation
/// on [`OutboxJournal::reconcile_and_clear_fence`].
#[derive(Debug, Clone, Default)]
pub struct EgressFence {
    fenced: Arc<AtomicBool>,
}

impl EgressFence {
    pub(crate) fn new() -> Self {
        Self::default()
    }

    pub(crate) fn engage(&self) {
        self.fenced.store(true, Ordering::SeqCst);
    }

    pub fn is_fenced(&self) -> bool {
        self.fenced.load(Ordering::SeqCst)
    }

    pub(crate) fn clear_internal(&self) {
        self.fenced.store(false, Ordering::SeqCst);
    }
}

/// Transport wrapper enforcing [`EgressFence`] on EVERY `Transport` trait method (Audit R4-M01).
#[derive(Clone)]
pub struct FencedTransport<T> {
    inner: T,
    fence: EgressFence,
}

impl<T> FencedTransport<T> {
    pub(crate) fn new(inner: T, fence: EgressFence) -> Self {
        Self { inner, fence }
    }

    pub fn fence(&self) -> &EgressFence {
        &self.fence
    }

    pub fn inner(&self) -> &T {
        &self.inner
    }
}

impl<T: Transport> Transport for FencedTransport<T> {
    fn published_head(&mut self, request: &Fetch) -> CoppiceResult<Option<FinalityCertificate>> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.published_head(request)
    }

    fn stream_id(&mut self) -> CoppiceResult<Id> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.stream_id()
    }

    fn poll_scoped(
        &mut self,
        mailbox: &Fetch,
        cursors: &BTreeMap<Id, u64>,
        limit: usize,
    ) -> CoppiceResult<ScopedDeliveryPage> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.poll_scoped(mailbox, cursors, limit)
    }

    fn owner_updates(&mut self, request: &Fetch) -> CoppiceResult<Vec<Vec<u8>>> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.owner_updates(request)
    }

    fn owner_update_page(
        &mut self,
        request: &Fetch,
        previous: Id,
        limit: usize,
    ) -> CoppiceResult<OwnerUpdatePage> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.owner_update_page(request, previous, limit)
    }

    fn register(&mut self, registration: &DeliveryRegistration) -> CoppiceResult<()> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.register(registration)
    }

    fn put(&mut self, record: &Outbound) -> CoppiceResult<()> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.put(record)
    }

    fn fetch(&mut self, request: &Fetch) -> CoppiceResult<Vec<Vec<u8>>> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.fetch(request)
    }

    fn fetch_batch(&mut self, requests: &[Fetch]) -> CoppiceResult<Vec<Vec<Vec<u8>>>> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.fetch_batch(requests)
    }

    fn poll(&mut self, fetch: &Fetch, cursor: u64, limit: usize) -> CoppiceResult<DeliveryPage> {
        if self.fence.is_fenced() {
            return Err(Error::Unauthorized);
        }
        self.inner.poll(fetch, cursor, limit)
    }
}

/// Lifecycle state of a persisted outbound draft in Haydn's crash-safe outbox journal.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum OutboxStatus {
    /// Persisted locally before calling Coppice; not yet known to be committed.
    Queued,
    /// Coppice committed the immutable ciphertext (`message_id`), awaiting transport upload ack.
    PreparedPendingUpload { message_id: Id },
    /// Transport accepted the upload (NOT yet recipient delivery receipt).
    Uploaded { message_id: Id },
    /// Permanently abandoned prior to ciphertext commitment.
    Abandoned,
    /// Quarantined because the audience/device authorization failed (e.g., revoked device).
    /// Automatic flush MUST skip quarantined drafts until membership/keys are reconciled.
    Quarantined {
        reason: String,
        message_id: Option<Id>,
    },
}

/// One immutable outbound draft record persisted before submission.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OutboxEntry {
    /// Positive, strictly increasing application sequence unique per device/group.
    pub sequence: u64,
    /// Immutable encoded `HaydnEvent` bytes.
    pub payload_bytes: Vec<u8>,
    /// Current durable state.
    pub status: OutboxStatus,
}

/// On-disk durable state of Haydn's monotonic sequence allocator, egress fence, and outbound draft journal.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct PersistedJournal {
    generation: u64,
    next_sequence: u64,
    retired_through: u64,
    #[serde(default)]
    bound_group_id: Option<Id>,
    #[serde(default)]
    bound_device_id: Option<Id>,
    /// Audit R8-M09: durable intended retirement watermark persisted BEFORE native `retire_sends_through`
    /// so a crash between native retirement and local watermark commit replays cleanly on reopen!
    #[serde(default)]
    pending_retire_through: Option<u64>,
    #[serde(default)]
    egress_fenced: bool,
    #[serde(default)]
    fence_reason: Option<String>,
    entries: BTreeMap<u64, OutboxEntry>,
}

/// Summary returned by [`CheckedOutboxSession::resolve_quarantined_entries`] (Audit R7-M11).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QuarantineResolution {
    /// Quarantined entries confirmed already uploaded prior to quarantine.
    pub reconciled_uploaded: usize,
    /// Unprepared quarantined entries explicitly abandoned (clearing prefix retirement).
    pub abandoned: usize,
    /// Prepared quarantined entries with committed `message_id` that cannot be cancelled in `coppice-client`;
    /// when `> 0`, this session MUST remain permanently fenced and be replaced with a fresh chat.
    pub uncancellable_prepared: usize,
}

/// Errors returned by the crash-safe outbox coordinator.
#[derive(Debug, Error)]
pub enum OutboxError {
    /// Local durable journal I/O, lock, or rollback violation failed.
    #[error("outbox persistence error: {0}")]
    Persistence(String),
    /// Event validation failed before queueing.
    #[error("invalid event: {0}")]
    InvalidEvent(#[from] crate::event::EventError),
    /// Journal reached the 4,096 unretired operation ceiling; retire resolved prefix first.
    #[error("outbox capacity reached ({COPPICE_MAX_UNRETIRED_SENDS} unretired operations)")]
    CapacityPaused,
    /// Draft bytes conflicted with an already-committed Coppice operation at the same sequence.
    #[error("send sequence {0} conflicted with different payload bytes")]
    PayloadConflict(u64),
    /// Audience check failed (e.g., revoked device or unauthorized third account); draft quarantined.
    #[error("send quarantined due to audience/authorization failure: {0}")]
    Quarantined(String),
    /// Underlying Coppice SDK error.
    #[error("coppice error: {0:?}")]
    Coppice(Error),
}

struct ExclusiveLockFile {
    file: File,
}

impl ExclusiveLockFile {
    /// OS-kernel exclusive lock (`File::try_lock`), automatically released by the kernel on crash/SIGKILL
    /// so stale `.lock` files NEVER deadlock restart recovery (Audit R3-M03 / M-04).
    fn acquire(journal_path: &Path) -> Result<Self, OutboxError> {
        let lock_path = journal_path.with_extension("lock");
        let mut opts = OpenOptions::new();
        opts.create(true).read(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600).custom_flags(libc_o_nofollow_cloexec());
        }
        let file = opts
            .open(&lock_path)
            .map_err(|e| OutboxError::Persistence(format!("open journal lock failed: {e}")))?;
        file.try_lock()
            .map_err(|e| OutboxError::Persistence(format!("exclusive journal lock held: {e}")))?;
        Ok(Self { file })
    }
}

#[cfg(unix)]
fn libc_o_nofollow_cloexec() -> i32 {
    // Audit Neon R5-M01: use target-accurate libc constants (ARM/arm64 O_NOFOLLOW is 0x8000, not x86_64 0x20000!)
    libc::O_NOFOLLOW | libc::O_CLOEXEC
}

impl Drop for ExclusiveLockFile {
    fn drop(&mut self) {
        let _ = self.file.unlock();
    }
}

/// Durable, ChaCha20-Poly1305 encrypted atomic-rename backed outbox journal (single writer per device/group).
pub struct OutboxJournal {
    path: Option<PathBuf>,
    key: Option<Zeroizing<[u8; 32]>>,
    aad: Vec<u8>,
    _lock: Option<ExclusiveLockFile>,
    fence: EgressFence,
    /// Set if a post-rename parent-directory sync failed; writer MUST NOT continue from stale state (Audit R4-H04).
    commit_uncertain: bool,
    state: PersistedJournal,
}

/// Controlled session binding one [`OutboxJournal`] and one [`Driver`] wrapped in a single immutable
/// [`FencedTransport`] (Audit R4-H05). Callers cannot bypass the egress fence or pass an unfenced transport.
pub struct CheckedOutboxSession<S: Store, T: Transport, A: MembershipService> {
    journal: OutboxJournal,
    driver: Driver<S, FencedTransport<T>, A>,
}

impl<S: Store, T: Transport, A: MembershipService> CheckedOutboxSession<S, T, A> {
    pub fn new(
        mut journal: OutboxJournal,
        mut client: Client<S>,
        transport: T,
        authority: A,
        options: DriverOptions,
    ) -> Result<Self, OutboxError> {
        // Audit R7-H08 / R8-M08: cryptographically bind journal to exact (group_id, device_id) of native Client!
        // Refuse auto-binding any already-populated or previously-used unbound journal.
        let client_group = client.group_id().map_err(OutboxError::Coppice)?;
        let client_device = client.device_id().map_err(OutboxError::Coppice)?;
        match (journal.state.bound_group_id, journal.state.bound_device_id) {
            (Some(g), Some(d)) => {
                if g != client_group || d != client_device {
                    return Err(OutboxError::Persistence(
                        "outbox journal bound to a different (group_id, device_id) than native Coppice client".into(),
                    ));
                }
            }
            (None, None) => {
                if !journal.state.entries.is_empty()
                    || journal.state.next_sequence != 1
                    || journal.state.retired_through != 0
                {
                    return Err(OutboxError::Persistence(
                        "refusing to auto-bind a populated or previously-used unbound outbox journal; use create_encrypted_bound".into(),
                    ));
                }
                let mut candidate = journal.state.clone();
                candidate.bound_group_id = Some(client_group);
                candidate.bound_device_id = Some(client_device);
                journal.commit_state(candidate)?;
            }
            _ => {
                return Err(OutboxError::Persistence(
                    "corrupted partial (group_id, device_id) binding in outbox journal".into(),
                ));
            }
        }
        // Audit R8-M09: replay any interrupted durable retirement intent idempotently BEFORE inspecting operations!
        if let Some(pending_through) = journal.state.pending_retire_through {
            if pending_through > journal.state.retired_through {
                client
                    .retire_sends_through(pending_through)
                    .map_err(OutboxError::Coppice)?;
            }
            let mut candidate = journal.state.clone();
            candidate.retired_through = candidate.retired_through.max(pending_through);
            candidate.pending_retire_through = None;
            candidate
                .entries
                .retain(|&seq, _| seq > candidate.retired_through);
            journal.commit_state(candidate)?;
        }
        let fenced = FencedTransport::new(transport, journal.egress_fence());
        let driver =
            Driver::new(client, fenced, authority, options).map_err(OutboxError::Coppice)?;
        Ok(Self { journal, driver })
    }

    pub fn journal(&self) -> &OutboxJournal {
        &self.journal
    }

    pub fn into_journal(self) -> OutboxJournal {
        self.journal
    }

    pub fn enqueue(&mut self, event: &HaydnEvent) -> Result<u64, OutboxError> {
        self.journal.enqueue(event)
    }

    pub fn submit_checked(
        &mut self,
        audience: &FixedAccounts,
        sequence: u64,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<OutboxStatus, OutboxError> {
        self.journal
            .submit_checked_internal(audience, &mut self.driver, sequence, statements, members)
    }

    pub fn retire_resolved_prefix(&mut self) -> Result<Option<u64>, OutboxError> {
        self.journal.retire_resolved_prefix_internal(&mut self.driver)
    }

    pub fn quarantine_all_pending(&mut self, reason: impl Into<String>) -> Result<usize, OutboxError> {
        self.journal.quarantine_all_pending(reason)
    }

    /// Audit R7-M11: reconcile quarantined journal entries against native `coppice-client` state so
    /// confirmed uploads and unprepared drafts no longer deadlock contiguous retirement or polling.
    /// Any prepared entry with an uncancellable pending upload stays quarantined and keeps the fence engaged.
    pub fn resolve_quarantined_entries(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<QuarantineResolution, OutboxError> {
        if self.journal.commit_uncertain {
            self.journal.fence.engage();
            return Err(OutboxError::Persistence(
                "cannot resolve quarantined entries after uncertain commit; reopen encrypted journal".into(),
            ));
        }
        let (_checkpoint, roster) = self
            .driver
            .client()
            .verified_audience()
            .map_err(OutboxError::Coppice)?;
        let group_id = self
            .driver
            .client()
            .group_id()
            .map_err(OutboxError::Coppice)?;
        if let Err(err) = audience.check(group_id, &roster, statements, members) {
            self.journal.fence.engage();
            return Err(OutboxError::Quarantined(format!(
                "cannot resolve quarantined entries while audience authorization is rejected ({err:?})"
            )));
        }

        let mut candidate = self.journal.state.clone();
        let mut res = QuarantineResolution {
            reconciled_uploaded: 0,
            abandoned: 0,
            uncancellable_prepared: 0,
        };
        let quarantined_seqs: Vec<u64> = candidate
            .entries
            .iter()
            .filter_map(|(&seq, e)| matches!(e.status, OutboxStatus::Quarantined { .. }).then_some(seq))
            .collect();

        for seq in quarantined_seqs {
            let payload_bytes = candidate.entries[&seq].payload_bytes.clone();
            match self
                .driver
                .client()
                .send_operation_for(seq, &payload_bytes)
                .map_err(OutboxError::Coppice)?
            {
                Some(op) if op.abandoned => {
                    candidate.entries.get_mut(&seq).unwrap().status = OutboxStatus::Abandoned;
                    res.abandoned += 1;
                }
                Some(op) if op.message_id.is_some() && !op.upload_pending => {
                    candidate.entries.get_mut(&seq).unwrap().status = OutboxStatus::Uploaded {
                        message_id: op.message_id.unwrap(),
                    };
                    res.reconciled_uploaded += 1;
                }
                Some(op) if op.message_id.is_some() && op.upload_pending => {
                    res.uncancellable_prepared += 1;
                }
                Some(_) => {
                    // Unprepared native operation (no committed message_id yet) -> abandon cleanly!
                    self.driver
                        .client_mut()
                        .abandon_send(seq)
                        .map_err(OutboxError::Coppice)?;
                    candidate.entries.get_mut(&seq).unwrap().status = OutboxStatus::Abandoned;
                    res.abandoned += 1;
                }
                None => {
                    // Never reached native SDK -> abandon cleanly in journal!
                    candidate.entries.get_mut(&seq).unwrap().status = OutboxStatus::Abandoned;
                    res.abandoned += 1;
                }
            }
        }
        if res.reconciled_uploaded > 0 || res.abandoned > 0 {
            self.journal.commit_state(candidate)?;
        }
        Ok(res)
    }

    /// Audit R5-H02 / R7-H08 / R7-M11: durable fence clearance ONLY after verifying:
    /// 1. `commit_uncertain` is NOT set,
    /// 2. current audience authorization passes (`audience.check`),
    /// 3. ZERO unresolved `Quarantined` entries remain (must call `resolve_quarantined_entries` first),
    /// 4. ZERO unresolved native prepared pending uploads exist in journal entries, AND
    /// 5. ZERO native mailbox-notified application uploads remain pending in `client.outbox()`!
    pub fn reconcile_and_clear_fence(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<(), OutboxError> {
        if self.journal.commit_uncertain {
            self.journal.fence.engage();
            return Err(OutboxError::Persistence(
                "cannot clear fence after uncertain commit; reopen encrypted journal".into(),
            ));
        }
        let (_checkpoint, roster) = self
            .driver
            .client()
            .verified_audience()
            .map_err(OutboxError::Coppice)?;
        let group_id = self
            .driver
            .client()
            .group_id()
            .map_err(OutboxError::Coppice)?;
        if let Err(err) = audience.check(group_id, &roster, statements, members) {
            self.journal.fence.engage();
            return Err(OutboxError::Quarantined(format!(
                "cannot clear egress fence: audience authorization still rejected ({err:?})"
            )));
        }
        // Audit R7-H08: inspect native SDK outbox directly so mismatched/truncated journals cannot hide pending uploads!
        let native_outbox = self
            .driver
            .client()
            .outbox()
            .map_err(OutboxError::Coppice)?;
        if native_outbox.iter().any(|o| o.mailbox.is_some()) {
            self.journal.fence.engage();
            return Err(OutboxError::Quarantined(
                "cannot clear egress fence: native Coppice outbox still contains pending application uploads; retire session and start replacement chat".into(),
            ));
        }
        for (&seq, entry) in &self.journal.state.entries {
            if matches!(entry.status, OutboxStatus::Quarantined { .. }) {
                self.journal.fence.engage();
                return Err(OutboxError::Quarantined(format!(
                    "cannot clear egress fence: sequence {seq} is still quarantined; call resolve_quarantined_entries first"
                )));
            }
            match self
                .driver
                .client()
                .send_operation_for(seq, &entry.payload_bytes)
            {
                Ok(Some(op)) if op.message_id.is_some() && op.upload_pending && !op.abandoned => {
                    self.journal.fence.engage();
                    return Err(OutboxError::Quarantined(format!(
                        "cannot clear egress fence: sequence {seq} has an unresolved native prepared upload; retire session and start replacement chat"
                    )));
                }
                Ok(_) => {}
                Err(e) => {
                    self.journal.fence.engage();
                    return Err(OutboxError::Coppice(e));
                }
            }
        }
        self.journal.clear_fence_internal()
    }

    fn verify_flush_preconditions(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<(), OutboxError> {
        if self.journal.is_egress_fenced() {
            return Err(OutboxError::Quarantined(
                self.journal
                    .state
                    .fence_reason
                    .clone()
                    .unwrap_or_else(|| "egress fenced pending reconciliation".into()),
            ));
        }
        let (_checkpoint, roster) = self
            .driver
            .client()
            .verified_audience()
            .map_err(OutboxError::Coppice)?;
        let group_id = self
            .driver
            .client()
            .group_id()
            .map_err(OutboxError::Coppice)?;
        if let Err(err) = audience.check(group_id, &roster, statements, members) {
            let reason = format!(
                "audience authorization rejected before flush-capable operation ({err:?})"
            );
            let _ = self.journal.fence_and_quarantine_atomically(&reason, None);
            return Err(OutboxError::Quarantined(reason));
        }
        Ok(())
    }

    /// Egress-gated & audience-checked delivery poll (Audit R5-H02 / SDK-02).
    pub fn poll_delivery_checked(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<DriverReport, OutboxError> {
        self.verify_flush_preconditions(audience, statements, members)?;
        self.driver.poll_delivery().map_err(OutboxError::Coppice)
    }

    /// Egress-gated & audience-checked full poll (Audit R5-H02 / SDK-02).
    pub fn poll_checked(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<DriverReport, OutboxError> {
        self.verify_flush_preconditions(audience, statements, members)?;
        self.driver.poll().map_err(OutboxError::Coppice)
    }

    /// Egress-gated & audience-checked sync (Audit R5-H02 / SDK-02).
    pub fn sync_checked(
        &mut self,
        audience: &FixedAccounts,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<DriverReport, OutboxError> {
        self.verify_flush_preconditions(audience, statements, members)?;
        self.driver.sync().map_err(OutboxError::Coppice)
    }

    /// Egress-gated delivery poll: fails closed if fenced OR if any prepared pending send exists without checked auth.
    pub fn poll_delivery(&mut self) -> Result<DriverReport, OutboxError> {
        self.guard_unchecked_flush()?;
        self.driver.poll_delivery().map_err(OutboxError::Coppice)
    }

    /// Egress-gated full poll: fails closed if fenced OR if any prepared pending send exists without checked auth.
    pub fn poll(&mut self) -> Result<DriverReport, OutboxError> {
        self.guard_unchecked_flush()?;
        self.driver.poll().map_err(OutboxError::Coppice)
    }

    pub fn sync(&mut self) -> Result<DriverReport, OutboxError> {
        self.guard_unchecked_flush()?;
        self.driver.sync().map_err(OutboxError::Coppice)
    }

    fn guard_unchecked_flush(&mut self) -> Result<(), OutboxError> {
        if self.journal.is_egress_fenced() {
            return Err(OutboxError::Quarantined(
                self.journal
                    .state
                    .fence_reason
                    .clone()
                    .unwrap_or_else(|| "egress fenced pending reconciliation".into()),
            ));
        }
        // Audit R5-H02 / R7-H08: inspect BOTH native `client.outbox()` AND journal entries so untracked
        // or prepared/quarantined native application uploads force caller through `*_checked`!
        let native_outbox = self
            .driver
            .client()
            .outbox()
            .map_err(OutboxError::Coppice)?;
        if native_outbox.iter().any(|o| o.mailbox.is_some()) {
            return Err(OutboxError::Quarantined(
                "native Coppice outbox contains pending application uploads; checked audience verification required before poll/sync".into(),
            ));
        }
        for (&seq, entry) in &self.journal.state.entries {
            if matches!(
                entry.status,
                OutboxStatus::PreparedPendingUpload { .. } | OutboxStatus::Quarantined { .. }
            ) {
                return Err(OutboxError::Quarantined(format!(
                    "sequence {seq} requires checked audience verification before flush-capable poll/sync"
                )));
            }
            // Audit Neon R6-L01: fail closed on any send_operation_for error instead of silently ignoring!
            match self
                .driver
                .client()
                .send_operation_for(seq, &entry.payload_bytes)
            {
                Ok(Some(op)) if op.message_id.is_some() && op.upload_pending && !op.abandoned => {
                    return Err(OutboxError::Quarantined(format!(
                        "native prepared upload at sequence {seq} requires checked audience verification before poll/sync"
                    )));
                }
                Ok(_) => {}
                Err(e) => return Err(OutboxError::Coppice(e)),
            }
        }
        Ok(())
    }
}

impl OutboxJournal {
    /// Create an in-memory journal (for deterministic unit/crash tests).
    pub fn in_memory() -> Self {
        Self {
            path: None,
            key: None,
            aad: b"haydn.outbox.v1".to_vec(),
            _lock: None,
            fence: EgressFence::new(),
            commit_uncertain: false,
            state: PersistedJournal {
                generation: 1,
                next_sequence: 1,
                retired_through: 0,
                bound_group_id: None,
                bound_device_id: None,
                pending_retire_through: None,
                egress_fenced: false,
                fence_reason: None,
                entries: BTreeMap::new(),
            },
        }
    }

    /// Access the immutable [`EgressFence`] shared with [`CheckedOutboxSession`] (automatically hydrated from disk!).
    pub fn egress_fence(&self) -> EgressFence {
        self.fence.clone()
    }

    /// True if durable or in-memory revocation egress fencing (or uncertain commit) is active.
    pub fn is_egress_fenced(&self) -> bool {
        self.commit_uncertain || self.state.egress_fenced || self.fence.is_fenced()
    }

    /// Restricted crate-internal fence clearance called ONLY by `CheckedOutboxSession::reconcile_and_clear_fence`
    /// AFTER verifying audience authorization and zero native prepared uploads (Audit R5-H02).
    pub(crate) fn clear_fence_internal(&mut self) -> Result<(), OutboxError> {
        let mut candidate = self.state.clone();
        candidate.egress_fenced = false;
        candidate.fence_reason = None;
        self.commit_state(candidate)?;
        self.fence.clear_internal();
        Ok(())
    }

    /// Create a NEW AEAD-encrypted journal explicitly bound to `(group_id, device_id)` (Audit R8-M08).
    pub fn create_encrypted_bound(
        path: impl AsRef<Path>,
        key: [u8; 32],
        scope_aad: &[u8],
        group_id: Id,
        device_id: Id,
    ) -> Result<Self, OutboxError> {
        let path = path.as_ref().to_path_buf();
        let lock = ExclusiveLockFile::acquire(&path)?;
        if path.exists() {
            return Err(OutboxError::Persistence(
                "journal already exists; call open_encrypted instead".into(),
            ));
        }
        let zero_key = Zeroizing::new(key);
        let initial = PersistedJournal {
            generation: 1,
            next_sequence: 1,
            retired_through: 0,
            bound_group_id: Some(group_id),
            bound_device_id: Some(device_id),
            pending_retire_through: None,
            egress_fenced: false,
            fence_reason: None,
            entries: BTreeMap::new(),
        };
        let committed =
            persist_candidate(&path, &zero_key, scope_aad, initial).map_err(|e| e.into_outbox())?;
        Ok(Self {
            path: Some(path),
            key: Some(zero_key),
            aad: scope_aad.to_vec(),
            _lock: Some(lock),
            fence: EgressFence::new(),
            commit_uncertain: false,
            state: committed,
        })
    }

    /// Create a NEW AEAD-encrypted journal (fails if file already exists; binds on first empty session open).
    /// Acquires the OS exclusive lock BEFORE checking journal existence (Audit M-04).
    pub fn create_encrypted(
        path: impl AsRef<Path>,
        key: [u8; 32],
        scope_aad: &[u8],
    ) -> Result<Self, OutboxError> {
        let path = path.as_ref().to_path_buf();
        let lock = ExclusiveLockFile::acquire(&path)?;
        if path.exists() {
            return Err(OutboxError::Persistence(
                "journal already exists; call open_encrypted instead".into(),
            ));
        }
        let zero_key = Zeroizing::new(key);
        let initial = PersistedJournal {
            generation: 1,
            next_sequence: 1,
            retired_through: 0,
            bound_group_id: None,
            bound_device_id: None,
            pending_retire_through: None,
            egress_fenced: false,
            fence_reason: None,
            entries: BTreeMap::new(),
        };
        let committed = persist_candidate(&path, &zero_key, scope_aad, initial).map_err(|e| e.into_outbox())?;
        Ok(Self {
            path: Some(path),
            key: Some(zero_key),
            aad: scope_aad.to_vec(),
            _lock: Some(lock),
            fence: EgressFence::new(),
            commit_uncertain: false,
            state: committed,
        })
    }

    /// Reopen an EXISTING AEAD-encrypted journal (fails closed if missing, corrupted, wrong AAD/key,
    /// or rolled back below `min_generation`). Automatically restores persisted [`EgressFence`] state!
    pub fn open_encrypted(
        path: impl AsRef<Path>,
        key: [u8; 32],
        scope_aad: &[u8],
        min_generation: Option<u64>,
    ) -> Result<Self, OutboxError> {
        let path = path.as_ref().to_path_buf();
        let lock = ExclusiveLockFile::acquire(&path)?;
        if !path.exists() {
            return Err(OutboxError::Persistence(
                "encrypted outbox file missing; refusing to reset sequence allocator".into(),
            ));
        }
        let zero_key = Zeroizing::new(key);
        let raw = fs::read(&path).map_err(|e| OutboxError::Persistence(e.to_string()))?;
        if raw.len() < 12 + 16 {
            return Err(OutboxError::Persistence("corrupted encrypted outbox".into()));
        }
        let cipher = ChaCha20Poly1305::new(Key::from_slice(zero_key.as_ref()));
        let nonce = Nonce::from_slice(&raw[..12]);
        let plain = Zeroizing::new(
            cipher
                .decrypt(
                    nonce,
                    Payload {
                        msg: &raw[12..],
                        aad: scope_aad,
                    },
                )
                .map_err(|_| OutboxError::Persistence("outbox AEAD authentication failed".into()))?,
        );
        let state: PersistedJournal =
            serde_json::from_slice(&plain).map_err(|e| OutboxError::Persistence(e.to_string()))?;
        if state.next_sequence == 0 || state.generation == 0 {
            return Err(OutboxError::Persistence(
                "corrupted journal: invalid sequence or generation".into(),
            ));
        }
        if let Some(min_gen) = min_generation {
            if state.generation < min_gen {
                return Err(OutboxError::Persistence(format!(
                    "outbox rollback detected (gen {} < expected >= {min_gen})",
                    state.generation
                )));
            }
        }
        let fence = EgressFence::new();
        if state.egress_fenced {
            fence.engage();
        }
        Ok(Self {
            path: Some(path),
            key: Some(zero_key),
            aad: scope_aad.to_vec(),
            _lock: Some(lock),
            fence,
            commit_uncertain: false,
            state,
        })
    }

    /// Current monotonic persistence generation counter (store externally as high-water witness).
    pub fn generation(&self) -> u64 {
        self.state.generation
    }

    /// Persist a new immutable event draft and allocate the next monotonic `u64` sequence.
    /// Commits to disk BEFORE mutating in-memory state (Audit R2-M03 / L-02).
    pub fn enqueue(&mut self, event: &HaydnEvent) -> Result<u64, OutboxError> {
        if self.unretired_count() >= COPPICE_MAX_UNRETIRED_SENDS {
            return Err(OutboxError::CapacityPaused);
        }
        let payload_bytes = event.encode()?;
        if payload_bytes.len() > HAYDN_MAX_TRANSPORT_EVENT_BYTES {
            return Err(OutboxError::Persistence(format!(
                "encoded event ({} B) exceeds transport ceiling ({HAYDN_MAX_TRANSPORT_EVENT_BYTES} B)",
                payload_bytes.len()
            )));
        }
        let seq = self.state.next_sequence;
        let next_seq = seq
            .checked_add(1)
            .ok_or_else(|| OutboxError::Persistence("sequence overflow".into()))?;
        let mut candidate = self.state.clone();
        candidate.next_sequence = next_seq;
        candidate.entries.insert(
            seq,
            OutboxEntry {
                sequence: seq,
                payload_bytes,
                status: OutboxStatus::Queued,
            },
        );
        self.commit_state(candidate)?;
        Ok(seq)
    }

    pub fn unretired_count(&self) -> usize {
        self.state.entries.len()
    }

    pub fn retired_through(&self) -> u64 {
        self.state.retired_through
    }

    pub fn entry(&self, sequence: u64) -> Option<&OutboxEntry> {
        self.state.entries.get(&sequence)
    }

    /// Reconcile a single persisted sequence against `coppice-client` and execute a checked DM send.
    /// Enforces `FixedAccounts::check` BEFORE attempting even `PreparedPendingUpload` retries and
    /// automatically engages any attached [`EgressFence`] on revocation/authorization failure (Audit R2-C02).
    fn submit_checked_internal<S, T, A>(
        &mut self,
        audience: &FixedAccounts,
        driver: &mut Driver<S, FencedTransport<T>, A>,
        sequence: u64,
        statements: &[AccountStatement],
        members: &[AccountMember],
    ) -> Result<OutboxStatus, OutboxError>
    where
        S: Store,
        T: Transport,
        A: MembershipService,
    {
        let entry = self
            .state
            .entries
            .get(&sequence)
            .cloned()
            .ok_or_else(|| OutboxError::Persistence(format!("unknown sequence {sequence}")))?;

        match &entry.status {
            OutboxStatus::Uploaded { .. }
            | OutboxStatus::Abandoned
            | OutboxStatus::Quarantined { .. } => return Ok(entry.status.clone()),
            OutboxStatus::Queued | OutboxStatus::PreparedPendingUpload { .. } => {}
        }

        // Audit R3-H03: refuse submission immediately if durable or live egress fence is active!
        if self.is_egress_fenced() {
            let reason = self
                .state
                .fence_reason
                .clone()
                .unwrap_or_else(|| "conversation egress fenced pending reconciliation".into());
            return Err(OutboxError::Quarantined(reason));
        }

        // Audit R2-C02 & R3-H03: check local verified audience BEFORE reconciling/retrying ANY prepared draft!
        // Match ALL Err(e) exhaustively so malformed/crypto/limit errors NEVER fall through to prepared upload!
        let (_checkpoint, roster) = driver
            .client()
            .verified_audience()
            .map_err(OutboxError::Coppice)?;
        let group_id = driver.client().group_id().map_err(OutboxError::Coppice)?;
        if let Err(err) = audience.check(group_id, &roster, statements, members) {
            self.fence.engage();
            let existing_msg_id = match driver
                .client()
                .send_operation_for(sequence, &entry.payload_bytes)
            {
                Ok(Some(op)) => op.message_id,
                _ => None,
            };
            let reason = format!(
                "audience authorization rejected ({err:?}: revoked device, conflict, or invalid statement)"
            );
            self.fence_and_quarantine_atomically(&reason, Some((sequence, existing_msg_id)))?;
            return Err(OutboxError::Quarantined(reason));
        }

        // Step 1: Reconcile any prior ambiguous crash using `send_operation_for(sequence, bytes)`.
        match driver
            .client()
            .send_operation_for(sequence, &entry.payload_bytes)
        {
            Ok(Some(op)) => {
                let reconciled = status_from_operation(&op);
                if matches!(reconciled, OutboxStatus::Uploaded { .. } | OutboxStatus::Abandoned) {
                    self.update_status(sequence, reconciled.clone())?;
                    return Ok(reconciled);
                }
                if let OutboxStatus::PreparedPendingUpload { message_id } = reconciled {
                    self.update_status(
                        sequence,
                        OutboxStatus::PreparedPendingUpload { message_id },
                    )?;
                }
            }
            Ok(None) => {}
            Err(Error::Conflict) => return Err(OutboxError::PayloadConflict(sequence)),
            // Audit R4-M01: NEVER interpret Error::Replay alone as proof of upload!
            Err(Error::Replay) => return Err(OutboxError::Coppice(Error::Replay)),
            Err(e) => return Err(OutboxError::Coppice(e)),
        }

        // Step 2: Execute the checked send (`FixedAccounts::send` -> `send_once_checked`).
        match audience.send(
            driver,
            sequence,
            &entry.payload_bytes,
            statements,
            members,
        ) {
            Ok(attempt) => {
                let message_id = attempt.operation.message_id.ok_or_else(|| {
                    OutboxError::Persistence(
                        "send_once_checked succeeded without committed message_id".into(),
                    )
                })?;
                let next_status = if attempt.upload.is_ok() && !attempt.operation.upload_pending {
                    OutboxStatus::Uploaded { message_id }
                } else {
                    OutboxStatus::PreparedPendingUpload { message_id }
                };
                self.update_status(sequence, next_status.clone())?;
                Ok(next_status)
            }
            Err(Error::Unauthorized) | Err(Error::Conflict) => {
                self.fence.engage();
                let existing_msg_id = match driver
                    .client()
                    .send_operation_for(sequence, &entry.payload_bytes)
                {
                    Ok(Some(op)) => op.message_id,
                    _ => None,
                };
                let reason = "audience authorization rejected (revoked device, conflict, or unpinned account)"
                    .to_string();
                self.fence_and_quarantine_atomically(&reason, Some((sequence, existing_msg_id)))?;
                Err(OutboxError::Quarantined(reason))
            }
            Err(e) => Err(OutboxError::Coppice(e)),
        }
    }

    /// Atomically engage durable + live [`EgressFence`] and quarantine all pending/prepared drafts
    /// in a single disk commit (Audit R3-H03 / M-03).
    fn fence_and_quarantine_atomically(
        &mut self,
        reason: &str,
        override_seq_msg_id: Option<(u64, Option<Id>)>,
    ) -> Result<usize, OutboxError> {
        self.fence.engage();
        let mut candidate = self.state.clone();
        candidate.egress_fenced = true;
        candidate.fence_reason = Some(reason.to_string());
        let mut count = 0usize;
        for (&seq, entry) in candidate.entries.iter_mut() {
            let explicit_id = override_seq_msg_id
                .and_then(|(s, id)| if s == seq { Some(id) } else { None });
            match entry.status {
                OutboxStatus::Queued => {
                    entry.status = OutboxStatus::Quarantined {
                        reason: reason.to_string(),
                        message_id: explicit_id.flatten(),
                    };
                    count += 1;
                }
                OutboxStatus::PreparedPendingUpload { message_id } => {
                    entry.status = OutboxStatus::Quarantined {
                        reason: reason.to_string(),
                        message_id: explicit_id.flatten().or(Some(message_id)),
                    };
                    count += 1;
                }
                OutboxStatus::Uploaded { .. }
                | OutboxStatus::Abandoned
                | OutboxStatus::Quarantined { .. } => {}
            }
        }
        self.commit_state(candidate)?;
        Ok(count)
    }

    /// Quarantine all non-terminal outbound drafts and persist durable [`EgressFence`] atomically.
    pub fn quarantine_all_pending(&mut self, reason: impl Into<String>) -> Result<usize, OutboxError> {
        let reason = reason.into();
        self.fence_and_quarantine_atomically(&reason, None)
    }

    pub fn should_retire(&self) -> bool {
        self.unretired_count() >= HAYDN_RETIRE_SOFT_LIMIT
    }

    fn retire_resolved_prefix_internal<S, T, A>(
        &mut self,
        driver: &mut Driver<S, FencedTransport<T>, A>,
    ) -> Result<Option<u64>, OutboxError>
    where
        S: Store,
        T: Transport,
        A: MembershipService,
    {
        let mut watermark: Option<u64> = None;
        for (&seq, entry) in &self.state.entries {
            match entry.status {
                OutboxStatus::Uploaded { .. } | OutboxStatus::Abandoned => {
                    watermark = Some(seq);
                }
                OutboxStatus::Queued
                | OutboxStatus::PreparedPendingUpload { .. }
                | OutboxStatus::Quarantined { .. } => break,
            }
        }

        if let Some(through) = watermark {
            if through > self.state.retired_through {
                // Audit R8-M09: persist durable `pending_retire_through` BEFORE native `retire_sends_through`
                // so a crash between native retirement and local commit replays idempotently on reopen!
                let mut intent = self.state.clone();
                intent.pending_retire_through = Some(through);
                self.commit_state(intent)?;

                driver
                    .client_mut()
                    .retire_sends_through(through)
                    .map_err(OutboxError::Coppice)?;

                let mut candidate = self.state.clone();
                candidate.retired_through = through;
                candidate.pending_retire_through = None;
                candidate.entries.retain(|&seq, _| seq > through);
                self.commit_state(candidate)?;
                return Ok(Some(through));
            }
        }
        Ok(None)
    }

    fn update_status(&mut self, sequence: u64, status: OutboxStatus) -> Result<(), OutboxError> {
        let mut candidate = self.state.clone();
        let entry = candidate
            .entries
            .get_mut(&sequence)
            .ok_or_else(|| OutboxError::Persistence(format!("unknown sequence {sequence}")))?;
        entry.status = status;
        self.commit_state(candidate)
    }

    fn commit_state(&mut self, mut candidate: PersistedJournal) -> Result<(), OutboxError> {
        // Audit R4-H04: refuse any mutation after an uncertain post-rename commit; require reopen!
        if self.commit_uncertain {
            self.fence.engage();
            return Err(OutboxError::Persistence(
                "journal writer invalidated after uncertain commit; reopen encrypted journal required".into(),
            ));
        }
        if let (Some(path), Some(key)) = (&self.path, &self.key) {
            match persist_candidate(path, key, &self.aad, candidate) {
                Ok(committed) => {
                    candidate = committed;
                }
                Err(PersistFailure::BeforeRename(err)) => return Err(err),
                Err(PersistFailure::AfterRename(err)) => {
                    self.commit_uncertain = true;
                    self.fence.engage();
                    return Err(err);
                }
            }
        } else {
            candidate.generation = candidate.generation.saturating_add(1);
        }
        self.state = candidate;
        Ok(())
    }
}

enum PersistFailure {
    BeforeRename(OutboxError),
    #[allow(dead_code)]
    AfterRename(OutboxError),
}

impl PersistFailure {
    fn into_outbox(self) -> OutboxError {
        match self {
            Self::BeforeRename(e) | Self::AfterRename(e) => e,
        }
    }
}

fn persist_candidate(
    path: &Path,
    key: &Zeroizing<[u8; 32]>,
    aad: &[u8],
    mut candidate: PersistedJournal,
) -> Result<PersistedJournal, PersistFailure> {
    candidate.generation = candidate.generation.saturating_add(1);
    let plain = Zeroizing::new(
        serde_json::to_vec(&candidate)
            .map_err(|e| PersistFailure::BeforeRename(OutboxError::Persistence(e.to_string())))?,
    );
    let mut nonce_bytes = [0u8; 12];
    OsRng.fill_bytes(&mut nonce_bytes);
    let cipher = ChaCha20Poly1305::new(Key::from_slice(key.as_ref()));
    let ct = cipher
        .encrypt(
            Nonce::from_slice(&nonce_bytes),
            Payload {
                msg: plain.as_slice(),
                aad,
            },
        )
        .map_err(|_| {
            PersistFailure::BeforeRename(OutboxError::Persistence(
                "outbox AEAD encryption failed".into(),
            ))
        })?;
    let mut blob = Vec::with_capacity(12 + ct.len());
    blob.extend_from_slice(&nonce_bytes);
    blob.extend_from_slice(&ct);

    let mut suffix = [0u8; 8];
    OsRng.fill_bytes(&mut suffix);
    let tmp = path.with_extension(format!("tmp.{}", hex::encode(suffix)));
    let write_res = (|| -> Result<(), OutboxError> {
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut f = opts
            .open(&tmp)
            .map_err(|e| OutboxError::Persistence(e.to_string()))?;
        f.write_all(&blob)
            .map_err(|e| OutboxError::Persistence(e.to_string()))?;
        f.sync_all()
            .map_err(|e| OutboxError::Persistence(e.to_string()))?;
        Ok(())
    })();
    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(PersistFailure::BeforeRename(e));
    }
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(PersistFailure::BeforeRename(OutboxError::Persistence(
            e.to_string(),
        )));
    }
    #[cfg(unix)]
    {
        // Audit R4-H04: normalize empty parent to "." and mark commit uncertain if parent sync fails!
        let parent = match path.parent() {
            Some(p) if !p.as_os_str().is_empty() => p,
            _ => Path::new("."),
        };
        let dir = fs::File::open(parent)
            .map_err(|e| PersistFailure::AfterRename(OutboxError::Persistence(e.to_string())))?;
        dir.sync_all()
            .map_err(|e| PersistFailure::AfterRename(OutboxError::Persistence(e.to_string())))?;
    }
    Ok(candidate)
}

fn status_from_operation(op: &SendOperation) -> OutboxStatus {
    if op.abandoned {
        return OutboxStatus::Abandoned;
    }
    match op.message_id {
        Some(message_id) if !op.upload_pending => OutboxStatus::Uploaded { message_id },
        Some(message_id) => OutboxStatus::PreparedPendingUpload { message_id },
        None => OutboxStatus::Queued,
    }
}
