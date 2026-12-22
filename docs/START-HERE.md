# Haydn — Start Here (Fresh Conversation Entry Point)

**Updated:** 2026-12-17 · **Licence:** AGPL-3.0 (apps & services); `QuilibriumNetwork/coppice-client` is dual MIT / Apache-2.0.

Read this file first, then [HAYDN-UNIFIED-PLAN.md](HAYDN-UNIFIED-PLAN.md).

**Two repositories:** this one holds the apps. The servers and their Rust code (`core/haydn-core`, `core/haydn-quil-client`, `services/`) are in `haydn-nodes`, expected next to this folder.

## Current Project State

| Workstream | Status | Location |
|---|---|---|
| **Master Plan & Beta Roadmap** | **Unified & locked** (incorporates `coppice-client` release + Codex ease-of-use/accessibility/privacy review) | [docs/HAYDN-UNIFIED-PLAN.md](HAYDN-UNIFIED-PLAN.md) · [docs/plan-stepup-codex.md](plan-stepup-codex.md) |
| **Coppice PQ E2EE SDK** | **Pinned (`d26be6f1`) & verified** in `core/vendor/coppice-client` (392/392 `engine-origin.json` hashes verified; `arm64-v8a` + `x86_64` `libcoppice_mobile.so` & `libcoppice_mobile_jni.so` built with NDK API 28 + 16 KiB ELF alignment) | [core/COPPICE-PIN.md](../core/COPPICE-PIN.md) · `core/vendor/coppice-client` |
| **Android UI Design System** | **Locked & compiling** (`Material 3 Expressive 1.5.0`, Lumen base + Android 12+ Dynamic Phone Color + Koto `Unread`/`Earlier` grouping + `HorizontalFloatingToolbar` + floating pill composer with Voice Note & reactions, WCAG AA + Paparazzi tested) | `mobile/designSystem/src/main/java/chat/haydn/ui/haydn/` · renders in `docs/design/` |
| **KMP Shared Engine (`mobile/shared`)** | **Built & tested (M1/Beta Android)** — BIP39 24-word seed, `AndroidHaydnBetaController` single-writer Coppice JNI (`CoppiceAccount`/`Owner`/`Bootstrap`/`Endpoint`), multi-operator `HttpRelayClient`, `AndroidEncryptedStateStore` (`noBackupFilesDir`), `AndroidVoiceRecorder` (tap-to-record/pause/review), `SafetyCode`, `OutboxCoordinator` | `mobile/shared/` · `mobile/androidApp/` · [docs/BETA-QUICKSTART.md](BETA-QUICKSTART.md) |
| **Rust Core (`core/haydn-core`)** | **P0.2, P0.3, P0.4 PASS** — 108/108 crash-retry DM cycles (0 dupes, 0 revoked sends), Dispatch vs. Replicated Coppice Relay conformance decided, upstream purge & seed-free browser gates verified | haydn-nodes: `core/haydn-core/` · `docs/P0-CONFORMANCE-REPORT.md` |
| **Beta Relay (`services/haydn-relay`)** | **Built & E2E HTTP PQ tested** — SQLite-backed Coppice `ReplicaServer`, Falcon `AccountStatement` registry, single-use zero-preview-consumption invite landing `/i/{token}`, sealed owner RPC bridge, 7-day encrypted media blobs | haydn-nodes: `services/haydn-relay/` |
| **Web PWA (`web/`)** | **Gated on P0.4(b) seed-free browser create upstream in `coppice-client`** | `web/` |

## Immediate Project Assignment (What to Build Right Now for First Workable Beta)

Start strictly at **P0** before wiring UI or scaling features:

1. **P0.0 — Pin & Namespace**
   - Pin an exact commit of `QuilibriumNetwork/coppice-client` (verify `engine-origin.json`).
   - Freeze Haydn's ASCII identity namespace and distinct deployment ID.
   - Verify local Android Rust build tools (`rustup target add aarch64-linux-android x86_64-linux-android`, `cargo-ndk`, `ANDROID_NDK_ROOT`, CMake/Ninja).
2. **P0.1 — `coppice-mobile` on Real Android**
   - Build `coppice-mobile` for `arm64-v8a` and call it from `mobile/androidApp` on a real Android phone.
   - Verify Android Keystore protected store across process death, screen-lock changes, and backup exclusion.
3. **P0.2 — `haydn-core` Checked DM + Crash-Safe Outbox**
   - Scaffold `core/` Rust workspace with encrypted event envelope, monotonic `u64` send sequence journal, `FixedAccounts::direct`, and `send_once_checked`.
   - Pass 100 crash/retry cycles across write/upload/ack boundaries with zero duplicate bubbles and zero sends to revoked devices.
4. **P0.3 — Delivery Conformance Spike (Dispatch vs. Replicated Coppice Relay)**
   - Compare Quilibrium Dispatch (haydn-nodes: `docs/private-chat-quil-client-spec.md`) against a reference Coppice delivery relay across 65,536 B limits, equal-timestamp paging, 7-day pruning, one dead node, and 8-day offline return.
   - Lock the production transport decision before building M1 Android Alpha.
5. **P0.4 — Early Upstream Gates**
   - Verify (a) canonical local message purge in `coppice-client` (gates disappearing messages) and (b) seed-free browser device authorization (gates Haydn Web). **Both are open since SDK `d26be6f`, and Haydn uses both.**

Then proceed to **M1 (Android Two-Phone Alpha)** → **M2 (First Workable Closed Beta)** per [HAYDN-UNIFIED-PLAN.md §4](HAYDN-UNIFIED-PLAN.md#4-what-we-need-to-do-right-now-for-a-first-workable-beta).

## Local Quilibrium Test Network Reference
- The local Quilibrium test-network launcher scripts remain in `C:\Users\clq\Documents\GitHub\filestoragequil\tools\quil-node\` (run in WSL with `.wslconfig` memory capped to `16GB`).
