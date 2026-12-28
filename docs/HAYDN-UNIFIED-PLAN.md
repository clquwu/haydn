# Haydn — Unified Product, Architecture, Privacy, Accessibility & UI Plan

**Status:** Active unified plan (supersedes the scattered November drafts in `docs/private-chat-*.md`, incorporating the **2026-11-27 `QuilibriumNetwork/coppice-client` SDK release**, the **Codex plan step-up review** in `haydn/docs/plan-stepup-codex.md`, and the **locked Material 3 Expressive Dynamic-Color Android UI**).  
**Date:** 2026-12-17 · **Licence:** AGPL-3.0 (apps & services); `coppice-client` is dual MIT / Apache-2.0.


**Changed on 28 December 2026:** the rules are in [AGENTS.md](../AGENTS.md) and count more than this plan. The steps in section 4 are history. What is done and what comes next is in [START-HERE.md](START-HERE.md).

---

## 1. Product Thesis & Core Decisions

Haydn is a free, open-source, post-quantum private messenger built on Quilibrium that **an ordinary person can reply to in under 2 minutes without giving a phone number, creating a public profile, or sitting through a 24-word exam**.

| Area | Locked Decision |
|---|---|
| **Identity & payments** | Own separate 24-word chat identity (never shared with wallet/vault). **No phone number, email, or password.** **No payments in the app** — Haydn funds network writes, Sia, and operator relays directly. |
| **Encryption SDK** | **`QuilibriumNetwork/coppice-client`** (shipped 2026-11-27, MIT/Apache-2.0). Retires the old custom ML-DSA/ML-KEM account stack and MLS fallback. Pin an exact commit before writing product code. |
| **Onboarding & recovery** | **Invitation-first**: invited friend replies immediately via a single-use signed NTRU offer link/QR. Recovery is progressive (prompted *after* first two-way exchange) and clearly separates **account recovery** (24 words + optional v1.1 passkey-PRF/OS-cloud encrypted copy), **chat locators** (SDK recovery directory), and **message archive** (encrypted, on the user's own servers, on by default and easy to turn off). |
| **Everyday messenger scope** | **Text DMs + small groups, voice notes (tap-to-record/pause/review), quick replies & reactions, local encrypted search, offline crash-safe queue** ship before calls. Disappearing messages ship only after passing the local SDK purge gate. |
| **Accessibility** | **Release gate, not polish**: TalkBack, VoiceOver, WCAG 2.2 AA, 48×48dp targets, 200% font scaling, dynamic/OLED/high-contrast themes, non-panic audio/visual/QR verification without a camera, plain-language states. |
| **Delivery** | Private chats go over Quilibrium, and over two servers where that doesn't work. **Whenever possible one server is ours and the other belongs to another operator**, so that neither sees the full picture. Haydn has to keep working as far as possible without our servers. |
| **Files & calls** | Never store file bytes on Quilibrium. Direct P2P (`iroh`) first, operator relays when blocked (or when **Hide my IP from contacts** is on), self-run **Sia** renter for offline recipients (7-day expiry, random object names, client-side encryption). Calls (WebRTC P2P + operator TURN) follow after beta messaging is rock-solid. |
| **Platforms & UI** | **Android first** (Jetpack Compose + Material 3 Expressive `1.5.0`, Dynamic Phone Color, KMP shared mobile state + official `coppice-mobile` JNI bindings), then **linked PC browser PWA** (React + TypeScript + `coppice-client` WASM worker, gated on **seed-free browser pairing**), then **iPhone** (SwiftUI + official Swift bindings). |
| **Clean-room rules** | Never copy AGPL/GPL code from Quorum; never read or port Klearu. Never send traffic to public networks without explicit go-ahead. |

---

## 2. Locked Android Design System (Material 3 Expressive · Dynamic Color)

Implemented in `haydn/mobile/designSystem/src/main/java/chat/haydn/ui/haydn/` (`HaydnTheme`, `HaydnInboxScreen`, `HaydnThreadScreen`, `HaydnRecoveryScreen`, `HaydnContactDevicesScreen`):

- **Base layout:** **Lumen** across all 4 hero screens (`DM Sans` + `JetBrains Mono`, `MaterialExpressiveTheme` with `MotionScheme.expressive()`).
- **Color system:** **Phone Dynamic Color (Material You)** on Android 12+ (`dynamicDarkColorScheme(context)` / `dynamicLightColorScheme(context)`), with a clean neutral-graphite fallback on older Android versions and previews — no hardcoded brand green. High-contrast and light/dark follow OS settings cleanly.
- **Conversation List (`HaydnInboxScreen`):**
  - Lumen's docked M3 `SearchBar` (`Search chats & people` + profile monogram), quiet sync line, `"2 contact requests"` tonal pill, and `FilterChip` row (`All`, `Unread N`, `Groups`).
  - **Koto-style grouping:** dedicated **`Unread`** elevated container (`surfaceContainer`, `28dp` radius) above an **`Earlier`** segmented stack (`surfaceContainerLow`, `28dp` outer / `6dp` inner corners).
  - **Floating bottom bar:** standard **`HorizontalFloatingToolbar`** (`Chats`, `Contacts`, `You`) paired with a primary **`FloatingActionButton`** (`New chat`).
- **Conversation Thread (`HaydnThreadScreen`):**
  - Clean M3 top bar with verified `Cookie12Sided` badge + plain-language trust line, grouped asymmetric bubbles (`primaryContainer` outgoing / `surfaceContainerLow` incoming) with avatar gutter, subtle reaction pills, direct PDF card, Sia ZIP card with **`CircularWavyProgressIndicator`**, honest delivery status (`Delivered to Jonas's device · 09:47`).
  - **Floating pill composer** (`surfaceContainerHigh`, `32dp` radius) with **Attach (`+`)**, text input, **tap-to-record Voice Note (`Mic`)**, and **Send** `FilledIconButton`.
- **Recovery (`HaydnRecoveryScreen`):**
  - Lumen's **3×8 tap-to-reveal grid** (`01..09` revealed in `primaryContainer`, `10..24` concealed until tapped, `Reveal all` toggle, no copy button, `FLAG_SECURE`).
  - Plain-language note separating **account recovery** from **message backup** (on by default, can be turned off in Settings).
- **Contact Card & Linked Devices (`HaydnContactDevicesScreen`):**
  - Lumen's `"My card"` layout (name, `@handle`, `Share` invite + QR scanner + white QR plate), non-panic `"Check it's Amara"` safety-code card (5 mono chips, sending paused on root change), and `Linked devices` segmented cards with **15-pill dynamic-accent progress bar** + waiting-chats list worded around people + `"Link a browser"`.

---

## 3. Architecture & Technical Boundaries (With `coppice-client`)

```
Android (Compose M3E)          iOS (SwiftUI)               PC Browser (React + Vite PWA)
        │                            │                                  │
        └───── KMP shared state ─────┘                    coppice-client WASM worker (OPFS)
                      │                                                 │
         official coppice-mobile FFI                         haydn-core (WASM)
                      │                                                 │
                      └───────────── haydn-core (Rust) ─────────────────┘
           event rules · Quilibrium light client · routing · crash-safe outbox · Sia/iroh
```

### Mandatory Engineering Contracts
1. **Single SDK writer per protected store:** All mutations run serialized off the UI thread. Never wrap a second SDK instance through UniFFI.
2. **Crash-safe send contract:** Persist immutable encrypted event bytes + monotonic `u64` sequence before calling `send_once_checked` (`FixedAccounts::direct` for DMs; `sync_before_send = true` default for managed groups). Reconcile ambiguous sends via `send_operation_for(sequence, bytes)`. Quarantine affected outbound drafts on device revocation; retire prefixes before the 4,096-operation journal limit.
3. **Owner-loss continuity (never silent):** If a conversation's owner phone is permanently lost, show a clear **"Start a replacement chat · Review members"** flow that creates a fresh group with explicit per-member opt-in and places a read-only divider above the old local archive.
4. **Private first contact & spam control:** Default to **invitation-only** single-use links/QRs backed by `coppice-client` signed NTRU offers (24h default expiry, 512-byte text-only intro, link preview GET never consumes the offer). Optional handles are exact-match only with bounded pending slots and quiet decline/block.
5. **Privacy & metadata controls:**
   - One of our servers and one of another operator for each chat and each sealed request, whenever possible (replaces the earlier plan with day-6 custody).
   - Generic lockscreen notifications by default (no sender/body/avatar/inline reply while locked); `FLAG_SECURE` on recovery, verification, and locked chats; no personalized keyboard learning on secrets.
   - Local encrypted SQLite search (zero OS indexing, zero server search).
   - **Purge gate before shipping disappearing messages:** prove canonical local SDK rows, WAL, search index, quotes, and caches are actually purged on expiry; otherwise label local removal **"Hide here"** and defer timers until upstream purge lands.
   - **Browser linking gate:** prove a browser-generated key can receive phone-side root authorization **without the 24-word seed ever touching JS, WASM, or the pairing channel** before enabling Haydn Web.
6. **Honesty & audit discipline:** The app, the documents and the website only claim what is true today. Haydn starts as a beta that says openly that no outside expert has checked its encryption yet. The independent audit (pure-PQ NTRU-HPS-2048-677 + Falcon-padded-512, first contact, our own group key, sealed requests, vouchers, rollback/retry, mobile storage) comes after the first release.

---

## 4. What We Need to Do Right Now for a First Workable Beta

Ordered strictly by dependency — **nothing else should be built before P0 passes**.

> This is the plan as first written. [FEATURE-TRACKER.md](FEATURE-TRACKER.md) says what exists. Three things were built differently: files always go through servers instead of directly between phones (`iroh`), which would show IP addresses; phones hold a connection to the servers instead of using UnifiedPush; and the iPhone app comes after the Android launch.

### Step 0 — Repo & Toolchain Setup (1–2 days)
- [ ] Create the dedicated **`haydn`** git repository (AGPL-3.0) with `core/`, `mobile/` (moving our locked Compose `designSystem` + `androidApp`), `web/`, and `services/`.
- [ ] Pin exact commit of `QuilibriumNetwork/coppice-client` (record commit SHA + `engine-origin.json` verification).
- [ ] Finish remaining local dev tools (`rustup target add x86_64-linux-android wasm32-unknown-unknown`, `ANDROID_HOME` & `adb` on PATH, CMake/Ninja, `wasm-pack`, cap `.wslconfig` memory to `16GB`).
- [ ] Set a frozen Haydn ASCII identity namespace and distinct deployment ID before any test accounts are created.

### Step 1 — P0 Technical Gate: Real Crypto + Delivery Proof (Weeks 1–2)
**Exit gate:** Two real Android phones exchange end-to-end encrypted messages through crashes, a dead node, and 8 days offline with zero duplicate bubbles and zero sends to a revoked device.
- [ ] **P0.1 `coppice-mobile` Android build:** Compile `coppice-client` mobile JNI bindings (`arm64-v8a`) and call them from `androidApp` on a real Pixel/Android phone (verify Keystore-backed protected store, screen-lock change, process death, backup exclusion).
- [ ] **P0.2 Checked DM + crash-safe outbox:** Wire `haydn-core` event envelope + `FixedAccounts::direct` + `send_once_checked` + monotonic sequence journal; run 100 crash/retry cycles across write/upload/ack boundaries.
- [ ] **P0.3 Delivery conformance spike (Dispatch vs. Coppice Relay):** Drive two clients through a reference Coppice delivery relay vs. a Quilibrium Dispatch adapter (`private-chat-quil-client-spec.md`): test 65,536 B wire cap, equal-timestamp paging, late arrivals, 7-day pruning, and 8-day return after membership changes. Decide cleanly: *Dispatch for live messages* OR *replicated operator Coppice relays + Dispatch for lightweight wake/discovery hints*.
- [ ] **P0.4 Verify 2 upstream gates early:** (a) local message purge capability (for disappearing messages), and (b) seed-free browser device authorization (for Haydn Web). File upstream issues if either needs SDK support.

### Step 2 — Milestone 1: Android Two-Phone Alpha (Weeks 3–5)
**Exit gate:** 2 real Android phones run Haydn daily on private invitations with zero dummy payloads.
- [ ] **Wire locked Compose UI (`chat.haydn.ui.haydn`) to real `haydn-core` state** (replacing `FixtureState` with live KMP/Compose state flows, keeping dynamic phone colors, Koto `Unread`/`Earlier` grouping, floating toolbar, floating pill composer).
- [ ] **Invitation-first onboarding:** Static invite landing page + single-use NTRU offer QR/link + quiet `Requests` inbox + progressive 24-word recovery prompt *after* first two-way reply.
- [ ] **Core messaging:** 1-to-1 DMs + small groups (up to ~15–20 devices in beta), **tap-to-record voice notes** (Opus, pause/resume/review), **quick replies & reactions**, **local encrypted FTS search**, offline queue with honest delivery states, and **explicit owner-loss replacement chat flow**.
- [ ] **Files MVP:** Direct P2P (`iroh`) + single backup relay + client-side encrypted compression/EXIF strip + `CircularWavyProgressIndicator` download state.
- [ ] **Accessibility & privacy pass:** TalkBack semantics, 48dp targets, 200% font scale reflow, non-panic `"Check it's [Name]"` QR/digits/spoken verification, generic lockscreen alerts, `FLAG_SECURE` on sensitive screens.

### Step 3 — Milestone 2: First Workable Closed Beta (Weeks 6–8)
**Exit gate:** 10 real friend/family pairs complete invitation → first reply in <2 min unassisted (including assistive-tech checks), survive an offline week and a phone replacement, and survive disabling our own backup service without losing active chats.
- [ ] **Multi-day offline delivery:** 2 independent delivery operators + scheduled day-6 custody (opaque retrieval capabilities) + self-run **Sia** renter for 7-day offline files.
- [ ] **Account recovery & message backup:** Printable/numbered 24-word recovery card + SDK recovery directory for finding chats again + encrypted text archive on the user's own servers, on by default and easy to turn off.
- [ ] **Notifications & background sync:** Android WorkManager catch-up + UnifiedPush option + content-free wake-up relay (rotating per-contact capabilities, zero sender/group metadata).
- [ ] **Linked browser (if P0.4 seed-free pairing passes):** Chromium PWA running `coppice-client` WASM worker + blind-pipe WebSocket bridge + `12 of 15` per-chat admission checklist.
- [ ] **Closed beta validation:** Run 10-pair usability + TalkBack accessibility pilot, publish a plain-language **"Who can see what?"** screen, and track failure metrics locally before inviting external auditors or adding iOS/calls.
