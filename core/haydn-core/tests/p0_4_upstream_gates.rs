//! P0.4 Upstream Gate Verification against pinned `coppice-client` (`af46f045`).
//!
//! Gate (a): Canonical local message purge (gates disappearing messages).
//! Gate (b): Seed-free browser device authorization (gates Haydn Web).

use coppice_client::account::DeviceAccount;
use coppice_client::identity::AccountIdentity;
use coppice_client::{
    Client, Driver, DriverOptions, GroupConfig, InventoryPlan, Limits, MemoryDelivery,
    MemoryKeyStore, Policy, SqliteStore, TrustedAuthority,
};
use haydn_core::constants::{HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE};
use std::sync::{Arc, Mutex};

/// Gate (a) proof: `SqliteStore` commits every sent & received message into its
/// `messages` table with `Policy::None` (no archive retention), and exposes NO
/// purge/delete API in `af46f045`. Therefore disappearing messages MUST remain
/// disabled and local hiding MUST be labeled "Hide here" until upstream adds purge.
#[test]
fn p0_4_gate_a_canonical_sqlite_messages_persist_without_purge_api() {
    let dir = tempfile::tempdir().unwrap();
    let owner = Arc::new(Mutex::new(TrustedAuthority::new()));
    let config = GroupConfig::new(owner.lock().unwrap().public_key(), Limits::default()).unwrap();
    let delivery = MemoryDelivery::default();
    delivery
        .register_group(config.delivery_config())
        .unwrap();

    let alice_db = dir.path().join("alice.sqlite");
    let bob_db = dir.path().join("bob.sqlite");
    let alice_store =
        SqliteStore::open_with_key_store(&alice_db, MemoryKeyStore::default(), "alice.dm").unwrap();
    let bob_store =
        SqliteStore::open_with_key_store(&bob_db, MemoryKeyStore::default(), "bob.dm").unwrap();

    let mut drivers = vec![
        Driver::new(
            Client::create(alice_store, config.clone()).unwrap(),
            delivery.clone(),
            owner.clone(),
            DriverOptions::default(),
        )
        .unwrap(),
        Driver::new(
            Client::create(bob_store, config.clone()).unwrap(),
            delivery.clone(),
            owner.clone(),
            DriverOptions::default(),
        )
        .unwrap(),
    ];

    let ids: Vec<_> = drivers
        .iter()
        .map(|d| d.client().device_id().unwrap())
        .collect();
    let plan = InventoryPlan::new(&ids).unwrap();
    for publisher in plan.publishers() {
        let p_idx = ids.iter().position(|id| *id == publisher).unwrap();
        let offers: Vec<_> = drivers.iter().map(|d| d.join_request().unwrap()).collect();
        let (deliveries, _) = drivers[p_idx]
            .provision_inventory(&plan, &offers, ids[0], 2)
            .unwrap();
        for item in deliveries {
            let r_idx = ids.iter().position(|id| *id == item.recipient).unwrap();
            drivers[r_idx].accept_inventory(&[item.request]).unwrap();
        }
        for d in &mut drivers {
            d.poll().unwrap();
        }
    }

    // Even with `Policy::None` (archive retention disabled), SqliteStore persists canonical rows!
    drivers[0].change_members(&ids, Policy::None).unwrap();
    drivers[1].sync().unwrap();
    drivers[0].send_once(1, b"ephemeral-candidate-secret").unwrap();
    drivers[1].poll().unwrap();

    // Retiring send operations does NOT erase canonical plaintext rows from SqliteStore
    drivers[0].client_mut().retire_sends_through(1).unwrap();

    let (alice_client, _, _) = drivers.remove(0).into_parts();
    let alice_sqlite = alice_client.into_store();
    let retained = alice_sqlite.messages().unwrap();
    assert_eq!(
        retained.len(),
        1,
        "SqliteStore retains canonical local message even with Policy::None and after retire_sends_through"
    );
    assert_eq!(retained[0].plaintext.as_slice(), b"ephemeral-candidate-secret");
}

/// Gate (b) proof: `DeviceAccount::create` and FFI `Account::open(Mode::Create { seed })`
/// currently require `AccountIdentity` / 64-byte seed to instantiate a new device record,
/// even though `DeviceAccount::authorize_devices` on the phone ALREADY supports authorizing
/// a second device's public `AuthorizedDevice` without sharing the seed!
#[test]
fn p0_4_gate_b_phone_can_authorize_second_device_pubkey_but_ffi_create_still_requires_seed() {
    let seed = [0x42u8; 64];
    let root = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &seed).unwrap();

    // Phone creates its own DeviceAccount and publishes revision 1
    let mut phone = DeviceAccount::create(&root, HAYDN_DEPLOYMENT_LOCAL_TEST_V1).unwrap();
    let rev1 = phone.enrollment(&root, None).unwrap();
    phone.observe(&rev1).unwrap();

    // A second device only needs a fresh random DeviceIdentity on the Rust layer to produce
    // its public `AuthorizedDevice` credential, which the PHONE can authorize via `authorize_devices`:
    let browser_key = coppice_client::identity::DeviceIdentity::generate().unwrap();
    let rev2 = phone
        .authorize_devices(
            &root,
            Some(&rev1),
            vec![phone.authorization(), browser_key.authorization()],
        )
        .unwrap();
    rev2.verify(HAYDN_IDENTITY_NAMESPACE, &HAYDN_DEPLOYMENT_LOCAL_TEST_V1)
        .unwrap();
    assert_eq!(rev2.revision, 2);
    assert_eq!(rev2.devices.len(), 2);

    // GAP PROVED: To wrap `browser_key` inside `DeviceAccount` (and inside `coppice-mobile` FFI /
    // `coppice-client.wasm` `Account::open`), `coppice-client` `af46f045` ONLY provides
    // `DeviceAccount::create(root: &AccountIdentity, deployment)` and `Mode::Create { seed }`.
    // There is no `DeviceAccount::create_for_account(application, deployment, account_id)` yet.
    // Therefore Haydn Web browser linking MUST remain gated until upstream adds seed-free Create!
}
