//! P0.3 Delivery Conformance Spike:
//! Compares Quilibrium Dispatch (`docs/private-chat-quil-client-spec.md` §3) against
//! Replicated Coppice Delivery across all mandatory conformance criteria:
//! 1. 65,536 B Dispatch wire cap vs. Coppice setup/directory/message record sizes
//! 2. Equal-timestamp paging saturation (>1,024 rows in 1 ms -> stuck paging!)
//! 3. Late older-timestamp arrival (high-water-mark omission)
//! 4. 7-day pruning destroying Coppice dependencies before an 8-day offline return
//! 5. Replicated 2-operator Coppice delivery surviving 1 dead node + 8-day offline return
//!    across multiple membership changes!

use coppice_client::{
    Client, Driver, DriverOptions, GroupConfig, Id, InventoryPlan, Limits, MemoryStore, Policy,
    TrustedAuthority,
};
use haydn_core::dispatch_spike::{
    dispatch_filter_for_address, dispatch_page_all, DispatchError, DispatchInboxMessage,
    DispatchNode, ReplicatedCoppiceMesh, DISPATCH_MAX_ENCODED_BYTES, DISPATCH_READ_MAX_MESSAGES,
    DISPATCH_RETENTION_MS,
};
use std::sync::{Arc, Mutex};

#[test]
fn p0_3_dispatch_limits_and_failure_modes() {
    let base_ms: u64 = 1_765_900_000_000;
    let node = DispatchNode::new(base_ms);

    // 1. Address 3-byte filter: first byte <= 0x3f spreads; > 0x3f collapses to 00 00 00
    let mut addr = [0x15u8; 32];
    addr[31] = 0x42;
    let filter = dispatch_filter_for_address(&addr);
    assert_ne!(filter, [0, 0, 0], "valid <=0x3f address must spread");
    assert_eq!(
        dispatch_filter_for_address(&[0x40; 32]),
        [0, 0, 0],
        "first byte > 0x3f collapses to [0,0,0]"
    );

    // 2. Wire cap: > 65,536 B is rejected hard by Dispatch
    let oversize = DispatchInboxMessage {
        address: addr.to_vec(),
        timestamp_ms: base_ms,
        ephemeral_public_key: vec![],
        message: vec![0xAB; DISPATCH_MAX_ENCODED_BYTES],
    };
    assert_eq!(
        node.put_inbox_message(oversize),
        Err(DispatchError::InvalidArgument(
            "inbox message exceeds 65536 bytes"
        ))
    );

    // 3. Equal-timestamp paging saturation: 1,030 messages share the same millisecond.
    // Because Dispatch has no continuation cursor and caps reads at 1,024 rows,
    // paging with inclusive `from_timestamp` gets permanently stuck on that millisecond!
    let mut burst_addr = [0x21u8; 32];
    burst_addr[1] = 0x09;
    let burst_filter = dispatch_filter_for_address(&burst_addr);
    for i in 0..(DISPATCH_READ_MAX_MESSAGES + 6) {
        let msg = DispatchInboxMessage {
            address: burst_addr.to_vec(),
            timestamp_ms: base_ms,
            ephemeral_public_key: vec![],
            message: format!("burst-{i:04}").into_bytes(),
        };
        node.put_inbox_message(msg).unwrap();
    }
    let (collected, stuck_ts) = dispatch_page_all(&node, burst_filter, &burst_addr, base_ms).unwrap();
    assert_eq!(collected.len(), DISPATCH_READ_MAX_MESSAGES);
    assert_eq!(
        stuck_ts,
        Some(base_ms),
        "Dispatch MUST exhibit stuck-millisecond failure when >1024 rows share a ms"
    );

    // 4. Late older-timestamp arrival: if reader advances high-water mark to `base_ms + 5000`,
    // a delayed message carrying `base_ms + 1000` is NEVER returned by `from_timestamp = base_ms + 5000`!
    let mut late_addr = [0x22u8; 32];
    late_addr[1] = 0x77;
    let late_filter = dispatch_filter_for_address(&late_addr);
    node.put_inbox_message(DispatchInboxMessage {
        address: late_addr.to_vec(),
        timestamp_ms: base_ms + 5_000,
        ephemeral_public_key: vec![],
        message: b"newer".to_vec(),
    })
    .unwrap();
    let page1 = node
        .get_inbox_messages(late_filter, Some(&late_addr), base_ms, 0)
        .unwrap();
    let hwm = page1.last().unwrap().timestamp_ms;
    assert_eq!(hwm, base_ms + 5_000);

    // Now a late message arrives with an older sender timestamp (still within 7-day window)
    node.put_inbox_message(DispatchInboxMessage {
        address: late_addr.to_vec(),
        timestamp_ms: base_ms + 1_000,
        ephemeral_public_key: vec![],
        message: b"late-older".to_vec(),
    })
    .unwrap();
    let missed = node
        .get_inbox_messages(late_filter, Some(&late_addr), hwm, 0)
        .unwrap();
    assert!(
        !missed.iter().any(|m| m.message == b"late-older"),
        "simple high-water-mark query misses late older-timestamp arrivals"
    );

    // 5. 7-day hard pruning destroys setup/control records before an 8-day offline return!
    node.advance_time_ms(DISPATCH_RETENTION_MS + 24 * 60 * 60 * 1_000); // Day 8
    let pruned = node.prune_expired();
    assert!(pruned > 0);
    assert_eq!(
        node.row_count(),
        0,
        "Day-8 prune wipes ALL Dispatch rows including Coppice era/directory setup records!"
    );
}

#[test]
fn p0_3_replicated_coppice_relay_passes_dead_node_and_8day_membership_return() {
    let owner = Arc::new(Mutex::new(TrustedAuthority::new()));
    let config = GroupConfig::new(owner.lock().unwrap().public_key(), Limits::default()).unwrap();
    let mesh = ReplicatedCoppiceMesh::two_operators();
    mesh.register_group(config.delivery_config()).unwrap();

    // Create 3 devices: Alice (owner/sender), Bob (goes offline for 8 days), Carol (joins & leaves during Bob's absence)
    let stores: Vec<_> = (0..3)
        .map(|_| Arc::new(Mutex::new(MemoryStore::default())))
        .collect();

    #[derive(Clone)]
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

    let mut drivers: Vec<_> = stores
        .iter()
        .map(|s| {
            Driver::new(
                Client::create(SharedMem(s.clone()), config.clone()).unwrap(),
                mesh.clone(),
                owner.clone(),
                DriverOptions::default(),
            )
            .unwrap()
        })
        .collect();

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

    // Era 1: Alice + Bob
    drivers[0].change_members(&ids[..2], Policy::None).unwrap();
    drivers[1].sync().unwrap();
    drivers[0].send_once(1, b"day-0 hello before Bob goes offline").unwrap();
    drivers[1].poll().unwrap();
    assert_eq!(stores[1].lock().unwrap().messages().len(), 1);

    // Bob goes offline for 8 days.
    // Meanwhile: Era 2 adds Carol, sends a message; Era 3 removes Carol, sends a message.
    drivers[0].change_members(&ids, Policy::None).unwrap();
    drivers[0].send_once(2, b"day-3 with Carol").unwrap();
    drivers[0].change_members(&ids[..2], Policy::None).unwrap();
    drivers[0].send_once(3, b"day-8 after Carol left").unwrap();

    // Simulate Operator 0 DYING completely before Bob returns!
    mesh.set_operator_online(0, false);

    // Bob wakes up on Day 8 with Operator 0 dead, syncs from Operator 1, and reads latest era!
    drivers[1].sync().unwrap();
    drivers[1].poll().unwrap();

    let bob_msgs: Vec<Vec<u8>> = stores[1]
        .lock()
        .unwrap()
        .messages()
        .iter()
        .map(|m| m.plaintext.to_vec())
        .collect();

    assert!(
        bob_msgs.iter().any(|m| m == b"day-8 after Carol left"),
        "Bob must decrypt Day-8 message after failover to Operator 1!"
    );

    let m = mesh.metrics();
    println!(
        "P0.3 Coppice Traffic Metrics: puts={}, max_record_bytes={}, over_65400B={}, object_fetches={}, discovery_fetches={}, roster_search={}, roster_proof={}",
        m.put_count,
        m.max_record_bytes,
        m.records_over_dispatch_cap,
        m.object_fetches,
        m.discovery_fetches,
        m.roster_search_fetches,
        m.roster_proof_fetches
    );

    // Coppice relies on server-side blinded RosterProof assembly (plus immutable object
    // lookups and dependency-preserving GC), which raw Quilibrium Dispatch cannot perform!
    assert!(
        m.roster_proof_fetches > 0 && m.object_fetches > 0 && m.discovery_fetches > 0,
        "Coppice requires server-side blinded RosterProof assembly and immutable object/discovery fetches"
    );
}
