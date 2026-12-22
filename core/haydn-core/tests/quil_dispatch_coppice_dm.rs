//! End-to-End Quilibrium-First Integration Test:
//! Proves TWO real post-quantum Coppice `FixedAccounts::direct` clients (Alice & Bob)
//! complete setup, membership finalization, encrypted DM text messaging, and encrypted
//! WebRTC CallOffer signaling **100% directly over 3 Quilibrium Dispatch nodes** using
//! `QuilDispatchTransport` (client-side `coppice::answer_fetch` + `HQB1` 64 KiB bundling
//! + 3-byte filter reads + dead Quilibrium node failover — ZERO custom Coppice relay server!).

use coppice_client::audience::{AccountMember, FixedAccounts};
use coppice_client::identity::{AccountIdentity, DeviceIdentity};
use coppice_client::{
    Client, Driver, DriverOptions, GroupConfig, Id, InventoryPlan, MemoryStore, Policy,
    TrustedAuthority,
};
use haydn_core::constants::{HAYDN_DEPLOYMENT_BETA_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_core::dispatch_spike::{DispatchNode, DISPATCH_MAX_PAYLOAD_BYTES};
use haydn_core::event::{EventKind, HaydnEvent};
use haydn_core::quil_transport::{
    haydn_quil_dm_limits, QuilDispatchTransport, HAYDN_QUIL_TICKETS,
};
use std::sync::{Arc, Mutex};

#[derive(Clone, Default)]
struct SharedMem(Arc<Mutex<MemoryStore>>);
impl coppice_client::Store for SharedMem {
    fn load(&self) -> coppice_client::Result<Option<coppice_client::Snapshot>> {
        self.0.lock().unwrap().load()
    }
    fn commit(
        &mut self,
        expected: Option<u64>,
        next: coppice_client::Snapshot,
        messages: &[coppice_client::ReceivedMessage<'_>],
    ) -> coppice_client::Result<()> {
        self.0.lock().unwrap().commit(expected, next, messages)
    }
}

#[test]
fn quil_dispatch_carries_full_coppice_pq_dm_and_call_signaling_with_dead_node_failover() {
    let base_ms = 1_765_960_000_000u64;
    // 3 independent Quilibrium Dispatch nodes (no built-in replication -> client fans out!)
    let nodes = vec![
        DispatchNode::new(base_ms),
        DispatchNode::new(base_ms),
        DispatchNode::new(base_ms),
    ];

    // Random 32-byte chat address with addr[0] <= 0x3f
    let mut chat_addr = [0x2Au8; 32];
    chat_addr[31] = 0x7F;

    let owner = Arc::new(Mutex::new(TrustedAuthority::new()));
    let config =
        GroupConfig::new(owner.lock().unwrap().public_key(), haydn_quil_dm_limits()).unwrap();

    // Alice and Bob each have their OWN independent local QuilDispatchTransport & cache!
    let alice_transport =
        QuilDispatchTransport::new(chat_addr, nodes.clone(), config.delivery_config())
            .unwrap()
            .with_deferred_control_batching(true);
    let bob_transport =
        QuilDispatchTransport::new(chat_addr, nodes.clone(), config.delivery_config())
            .unwrap()
            .with_deferred_control_batching(true);

    let alice_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xA1; 64]).unwrap();
    let bob_root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &[0xB2; 64]).unwrap();
    let alice_dev = DeviceIdentity::generate().unwrap();
    let bob_dev = DeviceIdentity::generate().unwrap();
    let alice_stmt = alice_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![alice_dev.authorization()])
        .unwrap();
    let bob_stmt = bob_root
        .statement(HAYDN_DEPLOYMENT_BETA_V1, None, vec![bob_dev.authorization()])
        .unwrap();

    let alice_store = SharedMem::default();
    let bob_store = SharedMem::default();

    let mut alice = Driver::new(
        Client::create(alice_store.clone(), config.clone()).unwrap(),
        alice_transport.clone(),
        owner.clone(),
        DriverOptions::default(),
    )
    .unwrap();
    let mut bob = Driver::new(
        Client::create(bob_store.clone(), config.clone()).unwrap(),
        bob_transport.clone(),
        owner.clone(),
        DriverOptions::default(),
    )
    .unwrap();

    let ids: Vec<Id> = vec![
        alice.client().device_id().unwrap(),
        bob.client().device_id().unwrap(),
    ];
    let plan = InventoryPlan::new(&ids).unwrap();
    let offers = vec![alice.join_request().unwrap(), bob.join_request().unwrap()];

    for publisher in plan.publishers() {
        let (deliveries, _) = if publisher == ids[0] {
            alice
                .provision_inventory(&plan, &offers, ids[0], HAYDN_QUIL_TICKETS)
                .unwrap()
        } else {
            bob.provision_inventory(&plan, &offers, ids[0], HAYDN_QUIL_TICKETS)
                .unwrap()
        };
        alice_transport.flush_bundle().unwrap();
        bob_transport.flush_bundle().unwrap();

        for item in deliveries {
            if item.recipient == ids[0] {
                alice.accept_inventory(&[item.request]).unwrap();
            } else {
                bob.accept_inventory(&[item.request]).unwrap();
            }
        }
        alice.poll().unwrap();
        bob.poll().unwrap();
    }

    alice.change_members(&ids, Policy::None).unwrap();
    alice_transport.flush_bundle().unwrap();

    // Kill Quilibrium node 0 before Bob even syncs — Bob MUST succeed via nodes 1 & 2!
    nodes[0].set_online(false);
    bob.sync().unwrap();

    let members = vec![
        AccountMember {
            binding: alice_dev
                .bind_group(
                    &alice_stmt,
                    config.group_id(),
                    offers[0].device_id(),
                    &offers[0].to_private_bytes(),
                )
                .unwrap(),
            offer: offers[0].clone(),
        },
        AccountMember {
            binding: bob_dev
                .bind_group(
                    &bob_stmt,
                    config.group_id(),
                    offers[1].device_id(),
                    &offers[1].to_private_bytes(),
                )
                .unwrap(),
            offer: offers[1].clone(),
        },
    ];
    let direct = FixedAccounts::direct(
        HAYDN_IDENTITY_NAMESPACE,
        HAYDN_DEPLOYMENT_BETA_V1,
        config.group_id(),
        [alice_root.account_id(), bob_root.account_id()],
    )
    .unwrap();

    // 1. Alice sends an encrypted text DM directly over Quilibrium Dispatch!
    let ev1 = HaydnEvent::text([0x11; 16], base_ms + 1_000, "Hello directly over Quilibrium Dispatch!");
    let res1 = direct
        .send(
            &mut alice,
            1,
            &ev1.encode().unwrap(),
            &[alice_stmt.clone(), bob_stmt.clone()],
            &members,
        )
        .unwrap();
    assert!(res1.upload.is_ok());

    // 2. Alice sends an encrypted WebRTC CallOffer over Quilibrium Dispatch!
    let ev2 = HaydnEvent {
        version: 1,
        event_id: [0x22; 16],
        created_at_ms: base_ms + 2_000,
        expires_at_ms: None,
        kind: EventKind::CallOffer {
            call_id: [0x99; 16],
            video: true,
            relay_only: true,
            sdp: "v=0\r\no=haydn 1 1 IN IP4 0.0.0.0\r\n".into(),
        },
    };
    let res2 = direct
        .send(
            &mut alice,
            2,
            &ev2.encode().unwrap(),
            &[alice_stmt, bob_stmt],
            &members,
        )
        .unwrap();
    assert!(res2.upload.is_ok());

    // Bob polls from surviving Quilibrium nodes (using 3-byte filter only!) and decrypts both!
    bob.poll().unwrap();
    let bob_msgs = bob_store.0.lock().unwrap();
    assert_eq!(bob_msgs.messages().len(), 2);
    let mut decoded: Vec<HaydnEvent> = bob_msgs
        .messages()
        .iter()
        .map(|m| HaydnEvent::decode(&m.plaintext).unwrap())
        .collect();
    decoded.sort_by_key(|e| e.created_at_ms);
    assert_eq!(decoded, vec![ev1, ev2]);

    let am = alice_transport.metrics();
    let bm = bob_transport.metrics();
    println!(
        "QUIL-FIRST METRICS: coppice_puts={}, dispatch_bundles_sent={}, max_single_record={} B, max_bundle={} B, bob_client_side_answer_fetches={}",
        am.coppice_puts,
        am.dispatch_bundles_sent,
        am.max_single_record_bytes,
        am.max_bundle_bytes,
        bm.client_side_answer_fetches
    );
    assert!(am.max_single_record_bytes <= DISPATCH_MAX_PAYLOAD_BYTES);
    assert!(am.max_bundle_bytes <= DISPATCH_MAX_PAYLOAD_BYTES);
    assert!(
        am.dispatch_bundles_sent < am.coppice_puts,
        "Bundling MUST compress multiple small Coppice puts into fewer Dispatch calls!"
    );
    assert!(bm.client_side_answer_fetches > 0);
}
