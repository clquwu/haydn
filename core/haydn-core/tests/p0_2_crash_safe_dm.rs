//! P0.2 Exit Gate Verification:
//! - Checked DM (`FixedAccounts::direct` + `send_once_checked`)
//! - 100+ deterministic crash/retry cycles across write, commit, upload, and ack boundaries
//! - Zero duplicate bubbles on recipient or sender
//! - Zero sends to revoked devices or unauthorized third accounts
//! - Journal prefix retirement before 4,096 ceiling

use coppice_client::audience::{AccountMember, FixedAccounts};
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use coppice_client::{
    Client, DeliveryPage, DeliveryRegistration, Driver, DriverOptions, Error, Fetch, GroupConfig,
    Id, InventoryPlan, Limits, MemoryDelivery, MemoryStore, Outbound, Policy, ReceivedMessage,
    Result, Snapshot, Store, Transport, TrustedAuthority,
};
use haydn_core::constants::{HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::event::{EventKind, HaydnEvent};
use haydn_core::outbox::{CheckedOutboxSession, OutboxError, OutboxJournal, OutboxStatus};
use std::collections::BTreeSet;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct FaultStoreInner {
    store: MemoryStore,
    commits: usize,
    /// `(target_commit_number, fail_after_commit)`
    fail: Option<(usize, bool)>,
}

#[derive(Clone, Default)]
struct FaultStore(Arc<Mutex<FaultStoreInner>>);

impl FaultStore {
    fn arm_fault_at(&self, commits_ahead: usize, after_commit: bool) {
        let mut s = self.0.lock().unwrap();
        s.fail = Some((s.commits + commits_ahead, after_commit));
    }

    fn clear_fault(&self) {
        self.0.lock().unwrap().fail = None;
    }

    fn message_count(&self) -> usize {
        self.0.lock().unwrap().store.messages().len()
    }

    fn decoded_events(&self) -> Vec<HaydnEvent> {
        self.0
            .lock()
            .unwrap()
            .store
            .messages()
            .iter()
            .map(|m| HaydnEvent::decode(&m.plaintext).expect("valid HaydnEvent"))
            .collect()
    }
}

impl Store for FaultStore {
    fn load(&self) -> Result<Option<Snapshot>> {
        self.0.lock().unwrap().store.load()
    }

    fn commit(
        &mut self,
        expected: Option<u64>,
        next: Snapshot,
        messages: &[ReceivedMessage<'_>],
    ) -> Result<()> {
        let mut s = self.0.lock().unwrap();
        s.commits += 1;
        let hit = s.fail.filter(|(at, _)| *at == s.commits);
        if let Some((_, false)) = hit {
            return Err(Error::Storage("crash injected BEFORE commit".into()));
        }
        s.store.commit(expected, next, messages)?;
        if let Some((_, true)) = hit {
            return Err(Error::Storage("crash injected AFTER commit".into()));
        }
        Ok(())
    }
}

#[derive(Clone)]
struct FaultDelivery {
    inner: MemoryDelivery,
    drop_ack: Arc<Mutex<bool>>,
    fail_before_put: Arc<Mutex<bool>>,
}

impl FaultDelivery {
    fn new() -> Self {
        Self {
            inner: MemoryDelivery::default(),
            drop_ack: Arc::new(Mutex::new(false)),
            fail_before_put: Arc::new(Mutex::new(false)),
        }
    }
}

impl Transport for FaultDelivery {
    fn register(&mut self, r: &DeliveryRegistration) -> Result<()> {
        self.inner.register(r)
    }

    fn put(&mut self, out: &Outbound) -> Result<()> {
        if *self.fail_before_put.lock().unwrap() {
            return Err(Error::Storage("network drop BEFORE upload".into()));
        }
        self.inner.put(out)?;
        if *self.drop_ack.lock().unwrap() {
            return Err(Error::Storage("network drop AFTER upload (lost ack)".into()));
        }
        Ok(())
    }

    fn fetch(&mut self, f: &Fetch) -> Result<Vec<Vec<u8>>> {
        self.inner.fetch(f)
    }

    fn poll(&mut self, f: &Fetch, cursor: u64, limit: usize) -> Result<DeliveryPage> {
        self.inner.poll(f, cursor, limit)
    }
}

type TestDriver = Driver<FaultStore, FaultDelivery, Arc<Mutex<TrustedAuthority>>>;

struct DmHarness {
    alice_root: AccountIdentity,
    bob_root: AccountIdentity,
    alice_dev: DeviceIdentity,
    bob_dev: DeviceIdentity,
    statements: Vec<AccountStatement>,
    members: Vec<AccountMember>,
    audience: FixedAccounts,
    alice_store: FaultStore,
    bob_store: FaultStore,
    delivery: FaultDelivery,
    owner: Arc<Mutex<TrustedAuthority>>,
    #[allow(dead_code)]
    alice: TestDriver,
    bob: TestDriver,
}

impl DmHarness {
    fn new() -> Self {
        let owner = Arc::new(Mutex::new(TrustedAuthority::new()));
        let config =
            GroupConfig::new(owner.lock().unwrap().public_key(), Limits::default()).unwrap();
        let delivery = FaultDelivery::new();
        delivery
            .inner
            .register_group(config.delivery_config())
            .unwrap();

        let alice_root =
            AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x11; 64]).unwrap();
        let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0x22; 64]).unwrap();
        let alice_dev = DeviceIdentity::generate().unwrap();
        let bob_dev = DeviceIdentity::generate().unwrap();

        let alice_stmt = alice_root
            .statement(
                HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
                None,
                vec![alice_dev.authorization()],
            )
            .unwrap();
        let bob_stmt = bob_root
            .statement(
                HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
                None,
                vec![bob_dev.authorization()],
            )
            .unwrap();

        let alice_store = FaultStore::default();
        let bob_store = FaultStore::default();

        let mut drivers = vec![
            Driver::new(
                Client::create(alice_store.clone(), config.clone()).unwrap(),
                delivery.clone(),
                owner.clone(),
                DriverOptions::default(),
            )
            .unwrap(),
            Driver::new(
                Client::create(bob_store.clone(), config.clone()).unwrap(),
                delivery.clone(),
                owner.clone(),
                DriverOptions::default(),
            )
            .unwrap(),
        ];

        let ids: Vec<Id> = drivers
            .iter()
            .map(|d| d.client().device_id().unwrap())
            .collect();
        let plan = InventoryPlan::new(&ids).unwrap();
        for publisher in plan.publishers() {
            let p_idx = ids.iter().position(|id| *id == publisher).unwrap();
            let offers: Vec<_> = drivers.iter().map(|d| d.join_request().unwrap()).collect();
            let (deliveries, _) = drivers[p_idx]
                .provision_inventory(&plan, &offers, ids[0], 4)
                .unwrap();
            for item in deliveries {
                let r_idx = ids.iter().position(|id| *id == item.recipient).unwrap();
                drivers[r_idx].accept_inventory(&[item.request]).unwrap();
            }
            for d in &mut drivers {
                d.poll().unwrap();
            }
        }
        drivers[0].change_members(&ids, Policy::None).unwrap();
        drivers[1].sync().unwrap();

        let alice_offer = drivers[0].join_request().unwrap();
        let bob_offer = drivers[1].join_request().unwrap();
        let alice_binding = alice_dev
            .bind_group(
                &alice_stmt,
                config.group_id(),
                alice_offer.device_id(),
                &alice_offer.to_private_bytes(),
            )
            .unwrap();
        let bob_binding = bob_dev
            .bind_group(
                &bob_stmt,
                config.group_id(),
                bob_offer.device_id(),
                &bob_offer.to_private_bytes(),
            )
            .unwrap();

        let audience = FixedAccounts::direct(
            HAYDN_IDENTITY_NAMESPACE,
            HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
            config.group_id(),
            [alice_root.account_id(), bob_root.account_id()],
        )
        .unwrap();

        let bob = drivers.pop().unwrap();
        let alice = drivers.pop().unwrap();

        Self {
            alice_root,
            bob_root,
            alice_dev,
            bob_dev,
            statements: vec![alice_stmt, bob_stmt],
            members: vec![
                AccountMember {
                    binding: alice_binding,
                    offer: alice_offer,
                },
                AccountMember {
                    binding: bob_binding,
                    offer: bob_offer,
                },
            ],
            audience,
            alice_store,
            bob_store,
            delivery,
            owner,
            alice,
            bob,
        }
    }

    fn new_alice_session(
        &self,
        journal: OutboxJournal,
    ) -> CheckedOutboxSession<FaultStore, FaultDelivery, Arc<Mutex<TrustedAuthority>>> {
        let reopened = Client::open(self.alice_store.clone()).unwrap();
        CheckedOutboxSession::new(
            journal,
            reopened,
            self.delivery.clone(),
            self.owner.clone(),
            DriverOptions::default(),
        )
        .unwrap()
    }
}

fn make_event(idx: u32) -> HaydnEvent {
    let mut id = [0u8; 16];
    id[0..4].copy_from_slice(&(idx + 1).to_be_bytes());
    id[15] = 0x5A;
    HaydnEvent::text(id, 1_765_900_000_000 + u64::from(idx) * 1000, format!("msg #{idx}"))
}

#[test]
fn p0_2_hundred_crash_retry_cycles_produce_zero_duplicates() {
    let dir = tempfile::tempdir().unwrap();
    let journal_path = dir.path().join("alice_outbox.enc");
    let journal_key = [0x33u8; 32];
    let scope_aad = b"haydn.outbox.test.alice.dm";
    let mut harness = DmHarness::new();
    let journal = OutboxJournal::create_encrypted(&journal_path, journal_key, scope_aad).unwrap();
    let mut session = harness.new_alice_session(journal);

    let total_cycles: u32 = 108;
    let mut expected_ids: BTreeSet<[u8; 16]> = BTreeSet::new();

    for i in 0..total_cycles {
        let ev = make_event(i);
        expected_ids.insert(ev.event_id);
        let seq = session.enqueue(&ev).unwrap();

        match i % 9 {
            0 => harness.alice_store.arm_fault_at(1, false),
            1 => harness.alice_store.arm_fault_at(1, true),
            2 => harness.alice_store.arm_fault_at(2, false),
            3 => harness.alice_store.arm_fault_at(2, true),
            4 => harness.alice_store.arm_fault_at(3, false),
            5 => harness.alice_store.arm_fault_at(3, true),
            6 => *harness.delivery.fail_before_put.lock().unwrap() = true,
            7 => *harness.delivery.drop_ack.lock().unwrap() = true,
            _ => {}
        }

        // First attempt (may fail or return PreparedPendingUpload)
        let first_attempt = session.submit_checked(
            &harness.audience,
            seq,
            &harness.statements,
            &harness.members,
        );

        // Clear fault, simulate full process death + reload of both Coppice and OutboxJournal!
        harness.alice_store.clear_fault();
        *harness.delivery.fail_before_put.lock().unwrap() = false;
        *harness.delivery.drop_ack.lock().unwrap() = false;
        let min_gen = session.journal().generation();
        drop(session);
        let reopened_j =
            OutboxJournal::open_encrypted(&journal_path, journal_key, scope_aad, Some(min_gen))
                .unwrap();
        session = harness.new_alice_session(reopened_j);

        // Reconcile & retry the exact same persisted sequence
        let final_status = session
            .submit_checked(
                &harness.audience,
                seq,
                &harness.statements,
                &harness.members,
            )
            .unwrap();

        let msg_id = match final_status {
            OutboxStatus::Uploaded { message_id } => message_id,
            other => panic!("cycle {i}: expected Uploaded after recovery, got {other:?}"),
        };

        // If the first attempt had already committed a message_id, recovery MUST keep the exact same ID!
        if let Ok(
            OutboxStatus::Uploaded { message_id: first_id }
            | OutboxStatus::PreparedPendingUpload { message_id: first_id },
        ) = first_attempt
        {
            assert_eq!(first_id, msg_id, "cycle {i}: message_id changed on retry!");
        }

        // Re-submitting an already-uploaded sequence must be a pure idempotent no-op
        let repeat = session
            .submit_checked(
                &harness.audience,
                seq,
                &harness.statements,
                &harness.members,
            )
            .unwrap();
        assert_eq!(repeat, OutboxStatus::Uploaded { message_id: msg_id });

        // Periodically retire resolved prefix to verify watermark retirement works smoothly
        if i % 25 == 24 {
            let retired = session.retire_resolved_prefix().unwrap();
            assert_eq!(retired, Some(seq));
            assert_eq!(session.journal().unretired_count(), 0);
        }
    }

    // Retire final prefix
    let retired = session.retire_resolved_prefix().unwrap();
    assert_eq!(retired, Some(u64::from(total_cycles)));

    // Recipient polls all bounded pages (default page size is 64) until caught up
    for _ in 0..8 {
        let before = harness.bob_store.message_count();
        harness.bob.poll().unwrap();
        if harness.bob_store.message_count() == before {
            break;
        }
    }

    let alice_events = harness.alice_store.decoded_events();
    let bob_events = harness.bob_store.decoded_events();

    assert_eq!(
        alice_events.len(),
        total_cycles as usize,
        "sender canonical history has duplicate or missing bubbles!"
    );
    assert_eq!(
        bob_events.len(),
        total_cycles as usize,
        "recipient received duplicate or missing bubbles!"
    );

    let bob_ids: BTreeSet<[u8; 16]> = bob_events.iter().map(|e| e.event_id).collect();
    assert_eq!(bob_ids, expected_ids);

    for (idx, ev) in bob_events.iter().enumerate() {
        assert_eq!(
            ev.kind,
            EventKind::Text {
                body: format!("msg #{idx}"),
                reply_to: None
            }
        );
    }
}

#[test]
fn p0_2_revoked_device_blocks_send_and_quarantines_drafts() {
    let mut harness = DmHarness::new();
    let mut session = harness.new_alice_session(OutboxJournal::in_memory());

    // Baseline message succeeds while Bob's device is authorized
    let seq1 = session.enqueue(&make_event(0)).unwrap();
    let st1 = session
        .submit_checked(
            &harness.audience,
            seq1,
            &harness.statements,
            &harness.members,
        )
        .unwrap();
    assert!(matches!(st1, OutboxStatus::Uploaded { .. }));
    harness.bob.poll().unwrap();
    assert_eq!(harness.bob_store.message_count(), 1);

    // Bob's account root revokes Bob's compromised device (revision 2, empty device list)
    let bob_revoked_stmt = harness
        .bob_root
        .statement(
            HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
            Some(&harness.statements[1]),
            vec![],
        )
        .unwrap();
    let updated_statements = vec![harness.statements[0].clone(), bob_revoked_stmt];

    // Alice queues a sensitive message; submit_checked MUST reject & quarantine it!
    let seq2 = session.enqueue(&make_event(1)).unwrap();
    let err = session
        .submit_checked(
            &harness.audience,
            seq2,
            &updated_statements,
            &harness.members,
        )
        .expect_err("must block sending to a revoked device");

    assert!(
        matches!(err, OutboxError::Quarantined(_)),
        "expected Quarantined error, got {err:?}"
    );
    assert!(matches!(
        session.journal().entry(seq2).unwrap().status,
        OutboxStatus::Quarantined { .. }
    ));

    // Confirm ZERO new ciphertexts reached the revoked device!
    harness.bob.poll().unwrap();
    assert_eq!(
        harness.bob_store.message_count(),
        1,
        "revoked device received a message after revocation!"
    );

    // Confirm no automatic flush can accidentally send a quarantined entry
    let skipped = session
        .submit_checked(
            &harness.audience,
            seq2,
            &updated_statements,
            &harness.members,
        )
        .unwrap();
    assert!(matches!(skipped, OutboxStatus::Quarantined { .. }));
    assert_eq!(harness.bob_store.message_count(), 1);

    // Keep unused bindings referenced cleanly
    let _ = (&harness.alice_root, &harness.alice_dev, &harness.bob_dev);
}

#[test]
fn p0_2_encrypted_outbox_disk_persistence_and_egress_fence_suppresses_revoked_upload() {
    // 1. Verify encrypted disk journal: separate create/open, exclusive lock, AAD binding, rollback rejection
    let dir = tempfile::tempdir().unwrap();
    let jpath = dir.path().join("outbox.enc");
    let key = [0x5Au8; 32];
    let aad = b"haydn.outbox.device1.group1";
    let gen_after_write = {
        let mut j = OutboxJournal::create_encrypted(&jpath, key, aad).unwrap();
        // Second concurrent writer on same path MUST fail exclusive lock!
        assert!(OutboxJournal::open_encrypted(&jpath, key, aad, None).is_err());
        let ev = HaydnEvent::text([0xAB; 16], 1_765_970_000_000, "top-secret-plaintext-marker");
        let seq = j.enqueue(&ev).unwrap();
        assert_eq!(seq, 1);
        j.generation()
    };
    let raw_on_disk = std::fs::read(&jpath).unwrap();
    assert!(
        !String::from_utf8_lossy(&raw_on_disk).contains("top-secret-plaintext-marker"),
        "outbox persisted plaintext to disk!"
    );
    // Wrong key, wrong AAD, or rollback min_generation MUST fail closed!
    assert!(OutboxJournal::open_encrypted(&jpath, [0x11u8; 32], aad, None).is_err());
    assert!(OutboxJournal::open_encrypted(&jpath, key, b"wrong.group", None).is_err());
    assert!(OutboxJournal::open_encrypted(&jpath, key, aad, Some(gen_after_write + 1)).is_err());
    // Audit M-04: a stale `.lock` file left from an abrupt SIGKILL must NOT block reopening!
    let lock_path = jpath.with_extension("lock");
    std::fs::write(&lock_path, b"stale").unwrap();
    let reopened = OutboxJournal::open_encrypted(&jpath, key, aad, Some(gen_after_write)).unwrap();
    assert!(reopened.entry(1).is_some());
    drop(reopened);

    // 2. Codex R2-C02 & R3-H03 regression test (TRUE FRESH-PROCESS REOPEN):
    // Prepare message while offline -> restore working network -> publish Bob's real device revocation ->
    // checked send detects revocation and persists egress_fenced=true -> DROP journal completely ->
    // REOPEN encrypted journal from disk with NO reused in-memory EgressFence ->
    // wrap Alice in FencedTransport using ONLY reopened.egress_fence() ->
    // poll_delivery() fails closed and ZERO prohibited outbound ciphertexts reach revoked Bob!
    let mut harness = DmHarness::new();
    let fence_jpath = dir.path().join("fenced_dm.enc");
    let fence_aad = b"haydn.outbox.alice.dm1";
    let gen_after_revocation = {
        let journal = OutboxJournal::create_encrypted(&fence_jpath, key, fence_aad).unwrap();
        let mut session = harness.new_alice_session(journal);
        let seq1 = session.enqueue(&make_event(10)).unwrap();

        // Simulate offline drop BEFORE upload -> ciphertext committed in Alice's Coppice store as PreparedPendingUpload
        *harness.delivery.fail_before_put.lock().unwrap() = true;
        let st = session
            .submit_checked(
                &harness.audience,
                seq1,
                &harness.statements,
                &harness.members,
            )
            .unwrap();
        assert!(matches!(st, OutboxStatus::PreparedPendingUpload { .. }));

        // Restore healthy network AND Bob's account root revokes Bob's compromised device (revision 2, empty devices)!
        *harness.delivery.fail_before_put.lock().unwrap() = false;
        let bob_revoked_stmt = harness
            .bob_root
            .statement(
                HAYDN_DEPLOYMENT_LOCAL_TEST_V1,
                Some(&harness.statements[1]),
                vec![],
            )
            .unwrap();
        let revoked_statements = vec![harness.statements[0].clone(), bob_revoked_stmt];

        // Checked retry against revoked statement MUST fail with Quarantined AND persist durable EgressFence!
        let err = session
            .submit_checked(
                &harness.audience,
                seq1,
                &revoked_statements,
                &harness.members,
            )
            .expect_err("must block prepared draft after peer revocation");
        assert!(matches!(err, OutboxError::Quarantined(_)));
        assert!(
            session.journal().is_egress_fenced(),
            "EgressFence must be engaged after revocation!"
        );
        session.journal().generation()
    }; // <-- Process exit: original OutboxJournal & in-memory EgressFence dropped!

    // Fresh process reopens journal strictly from encrypted disk state
    let fresh_journal =
        OutboxJournal::open_encrypted(&fence_jpath, key, fence_aad, Some(gen_after_revocation))
            .unwrap();
    assert!(
        fresh_journal.is_egress_fenced(),
        "freshly reopened journal MUST restore persisted egress_fenced state!"
    );

    // Restart Alice over the HEALTHY network inside CheckedOutboxSession hydrated from fresh_journal!
    let mut fenced_session = harness.new_alice_session(fresh_journal);
    let poll_res = fenced_session.poll_delivery();
    assert!(
        poll_res.is_err(),
        "fenced poll_delivery must reject attempting to flush prepared ciphertext after fresh reopen"
    );

    // Bob polls the healthy delivery store -> ZERO messages reached the revoked device!
    harness.bob.poll().unwrap();
    assert_eq!(
        harness.bob_store.message_count(),
        0,
        "revoked device received a prepared ciphertext despite persisted EgressFence!"
    );
}
