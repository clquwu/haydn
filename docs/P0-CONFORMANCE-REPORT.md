# Haydn — P0 Technical Gate & Conformance Report

**Date:** 2026-12-17  
**Pinned SDK:** `QuilibriumNetwork/coppice-client` @ `af46f04547471926586cda20706bb0f470243fc6` (`core/vendor/coppice-client`)  
**Scope:** Android-first Beta (with KMP `mobile/shared` boundary ready for iOS later)

---

## Executive Summary

| Gate | Status | Key Verification Evidence |
|---|---|---|
| **P0.0 Pin & Namespace** | **PASS** | `engine-origin.json` verified (392 original files, 29 documented edits, 9 documented additions, 0 unexpected changes; vendored liboqs untouched). Frozen namespace `chat.haydn.account.v1` + SHA-256 deployment IDs in `core/COPPICE-PIN.md` and `haydn-core/src/constants.rs`. |
| **P0.1 `coppice-mobile` Android Build + KMP** | **PASS (Build)** / **Pending real phone tap** | Compiled & linked `libcoppice_mobile.so` + `libcoppice_mobile_jni.so` (16 KiB ELF page alignment, NDK API 28) for both `arm64-v8a` and `x86_64`. Scaffolded KMP `mobile/shared` (`HaydnCryptoEngine` boundary + `AndroidCoppiceEngine` single-writer + `CoppiceKeyStore`/`noBackupFilesDir` + `allowBackup="false"`). Wired P0.1 on-device self-test into `androidApp`. |
| **P0.2 Checked DM + Crash-Safe Outbox** | **PASS** | `haydn-core` (`tests/p0_2_crash_safe_dm.rs`): **108/108** crash/retry cycles across all 6 storage commit boundaries + pre/post upload network drops + full process restarts + prefix retirement passed with **0 duplicate bubbles** and **0 sends to revoked devices**. |
| **P0.3 Delivery Conformance Spike** | **DECIDED** | **Lock production transport to Replicated Operator Coppice Delivery Relays** (2+ independent operators), using Quilibrium Dispatch only for optional small wake/discovery hints — NOT as primary Coppice message/object storage. See evidence below. |
| **P0.4 Upstream Gates** | **BOTH GATED** | **(a) Local purge:** FAIL on `af46f045` (no delete/purge API on `SqliteStore.messages` → defer disappearing messages; label local removal **"Hide here"**). **(b) Seed-free browser create:** FAIL on `af46f045` (`DeviceAccount::create` & FFI `Mode::Create` require 64-byte seed → keep Haydn Web linking closed until upstream adds seed-free pending device creation). |

---

## P0.3 Delivery Conformance Evidence (Dispatch vs. Replicated Coppice Relay)

Tested in `core/haydn-core/tests/p0_3_delivery_conformance.rs` against a faithful simulator of Quilibrium Dispatch (`docs/private-chat-quil-client-spec.md` §3) and a two-operator `ReplicatedCoppiceMesh` (`coppice-client` `MemoryDelivery`):

| Criterion | Quilibrium Dispatch (`v2.1.0.26` spec) | Replicated Coppice Delivery (2 Operators) |
|---|---|---|
| **Wire limit** | Hard **65,536 B** encoded cap (~65,400 B payload). Rejects oversize control/directory records. | Supports Coppice's full bounded RPC records (measured `max_record_bytes = 24,583 B` for 3-device group; scales cleanly to 128 devices / up to 8 MiB). |
| **Server-side blinded proofs (`RosterProof` / `RosterSearch`)** | **Unsupported** (dumb time-ordered blob inbox). | **Native** (measured 40 object fetches, 13 discovery fetches, 3 blinded `RosterProof` assemblies in a 3-era test). |
| **Equal-timestamp paging** | **Fails (stuck millisecond):** >1,024 rows in 1 ms hit the 1,024-row read budget with no continuation cursor; inclusive `from_timestamp` loops forever. | **Passes:** monotonic, non-wrapping per-replica arrival cursor (`ScopedDeliveryPage`). |
| **Late older-timestamp arrival** | **Missed** by high-water-mark `from_timestamp` polling without expensive sliding re-scans. | **Delivered in arrival order** regardless of sender clock skew. |
| **7-day pruning & 8-day offline return** | **Fails:** Day-8 prune deletes all rows indiscriminately, destroying Coppice era setup/directory dependencies. | **Passes:** dependency-preserving GC retains transitive dependencies; Day-8 return across 2 membership changes decrypted cleanly after Operator 0 died. |
| **Single dead node failover** | No built-in node-to-node mailbox replication. | **Passes:** seamless failover from dead Operator 0 to Operator 1 using replica-scoped cursors. |

### Locked Architecture Decision (P0.3)
1. **Primary delivery for Android Beta:** Run **replicated Coppice delivery relays across 2+ independent Quilibrium operators** (using `coppice-client`'s native `DeliveryConfig`, `DeliveryRegistration`, `ReplicatedDelivery`, and replica-scoped arrival cursors).
2. **Role of Quilibrium Dispatch:** Reserve Dispatch strictly for small, stateless, content-free wake or discovery hints where 7-day expiry and 65 KiB limits are harmless.
3. **Files & Offline Custody:** Never place file bytes on Quilibrium or delivery relays (`iroh` direct P2P → operator relay when IP-hidden/blocked → self-run Sia renter with 7-day expiry).

---

## P0.4 Upstream Gate Verification & Required Upstream Issues

Verified in `core/haydn-core/tests/p0_4_upstream_gates.rs` against pinned commit `af46f045`:

### Gate (a) — Canonical Local Message Purge (Gates Disappearing Messages)
- **Observed behavior:** `SqliteStore` creates `messages(id, historical, revision, nonce, ciphertext)` with `PRAGMA secure_delete=ON`, commits every sent and received message even under `Policy::None`, and keeps rows after `retire_sends_through`. Neither `SqliteStore` nor `ffi/src/endpoint.rs` exposes a message purge/delete operation.
- **Haydn Beta rule:** Do **not** ship disappearing message timers or claim secure deletion yet. Label local removal **"Hide here"**.
- **Upstream issue to file on `QuilibriumNetwork/coppice-client`:** Add `SqliteStore::purge_messages(&mut self, ids: &[Id])` and FFI `Command::PurgeMessages { ids }` deleting canonical plaintext rows under `PRAGMA secure_delete=ON` while keeping replay tombstones in the protocol snapshot.

### Gate (b) — Seed-Free Browser Device Authorization (Gates Haydn Web)
- **Observed behavior:** `DeviceAccount::authorize_devices` on the phone ALREADY authorizes any second device's public `AuthorizedDevice` credential cleanly. However, `DeviceAccount::create(&AccountIdentity, deployment)` and FFI `Account::open(Mode::Create { seed })` (`ffi/src/account.rs:32`) require the 64-byte root seed even though only `application` and public `account_id` are stored!
- **Haydn Beta rule:** Keep Haydn Web browser linking gated/closed (Android Beta is completely unaffected since Android phones hold the user's seed during onboarding).
- **Upstream issue to file on `QuilibriumNetwork/coppice-client`:** Add `DeviceAccount::create_pending(application, deployment, account_id)` and FFI `Mode::CreatePending { account: Identifier }` so a secondary device/browser can generate its fresh `DeviceIdentity` locally and present its public `AuthorizedDevice` to the phone for root authorization without the 24-word seed ever entering JS/WASM.

---

## Remaining On-Device Manual Check to Close P0.1 Completely
Connect a real Android phone (API 28+, `arm64-v8a`) via USB (`adb devices`), install `mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk`, tap **"Run P0.1 Check"**, and confirm green `PASS` across process kill, screen lock/unlock, and reinstall.
