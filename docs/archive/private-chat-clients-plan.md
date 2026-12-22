# Private chat app: client apps plan (PC web app, Android, iPhone)

Written 2026-11-20. Companion to `docs/private-chat-plan.md` (network design, costs, operator relays). This document covers how the three clients are built. Tool statuses were checked on the web that day; items marked **[check]** still need a hands-on test.

## 1. Decisions

| Date | Decision (user's words where useful) |
|---|---|
| 2026-11-20 | Clients: **a web app on PC**, **mobile with Kotlin Multiplatform**, **Swift for the iPhone UI**. |
| 2026-11-20 | This plan is for **the chat app**. Wallet and vault keep their own plan. |
| 2026-11-20 | PC: **browser only**, no installed PC build. |
| 2026-11-20 | Web UI technology: "the easiest to work with" → **TypeScript + React**, standard web tooling. |
| 2026-11-20 | The web app is **linked from the phone** (scan a code); no account creation or 24 words in the browser. |
| 2026-11-20 | The web app **works without the phone**: the browser is a real linked device with its own keys and connection, not a screen for the phone. |
| 2026-11-20 | **Android first**, then the web app, then iPhone (kept compiling from the start). Test devices available: Android phone, iPhone, Mac. |
| 2026-11-20 | Encryption: **wait for Quilibrium's Coppice SDK** ("coppice should come soon so let's wait for it"). No MLS work. Everything that does not depend on encryption is prepared and built first; delivery is tested with dummy payloads, with no stand-in encryption. |
| 2026-11-20 | The chat app has **its own 24 words**, separate from the wallet and vault. |
| 2026-11-20 | First public version: **groups up to ~50**; people find each other by **name, link or QR code**. |
| 2026-11-20 | For now: **documents and read-only checks only**; no test network started, nothing sent to the network. |
| 2026-11-21 | **Preliminary tests may run now; the real build starts once Coppice is out** ("start preliminary tests we start real work once coppice is out"). Results: `private-chat-spikes.md` section 5. |
| 2026-11-21 | Licence: **AGPL-3.0**. |

Consequence: the phone app comes first. The web app cannot be used without a phone.

## 2. Shape

```
 PC browser                     Android                     iPhone
 ┌────────────────────┐   ┌──────────────────┐   ┌──────────────────┐
 │ React + TypeScript │   │ Jetpack Compose  │   │ SwiftUI          │
 │ (screens, state)   │   ├──────────────────┴───┴──────────────────┤
 │                    │   │ Kotlin Multiplatform shared layer:        │
 │                    │   │ screen state, navigation, platform glue   │
 ├────────────────────┤   ├───────────────────────────────────────────┤
 │ core as WebAssembly│   │ core as native library (UniFFI bindings)  │
 └─────────┬──────────┘   └─────────────────────┬─────────────────────┘
           └──────── one Rust core: the engine ─┘
   keys · encryption (MLS) · mailboxes · sync · storage · file transfer · receipts
```

**One engine, three thin apps.** Kotlin Multiplatform cannot share code with a TypeScript web app in a practical way, so everything that must behave identically everywhere lives in the Rust core: keys, encryption, the Quilibrium client, message send/receive, sync, storage, file chunking. The Kotlin shared layer (Android + iPhone) and the TypeScript layer (web) only hold screen state and platform glue. Otherwise the logic would be written three times.

The core's interface is the same on all platforms: commands in (send message, link device, fetch file), events out (conversation list changed, message arrived, transfer progress). The core owns the database.

## 3. Rust core

| Area | Choice | Notes |
|---|---|---|
| Quilibrium client | Our own light client: PQNoise handshake (sntrup761, ChaCha20-Poly1305), Falcon identity, gRPC to nodes' inbox and read services | Shared with the wallet's light client. On native: TCP to nodes. In the browser: through a bridge (section 5). |
| Encryption | **Behind one interface, not built yet.** First choice: Quilibrium's Coppice SDK when it ships (their founder's advice, 2026-11-20). Fallback: MLS (RFC 9420) with OpenMLS | See `private-chat-plan.md` section 5.1. The Coppice research code builds only on desktop (no Android, iPhone or WebAssembly, no bindings), identities cannot be restored from backup, and each conversation has an owner device: these reshape device linking, recovery and the web app. OpenMLS has a hybrid post-quantum suite (X-Wing); the IETF's post-quantum MLS suites are still a draft (draft-ietf-mls-pq-ciphersuites-06, July 2026). |
| Sealed sender, mailbox addresses | Ours | Random mailbox per contact; stored messages carry no sender. |
| Storage | SQLite behind one interface; SQLCipher on phones; in the browser SQLite on the browser's private file system, encrypted by the core **[check]** | |
| File transfer | iroh 1.x (direct QUIC, resumable, verified) on phones; relay-only in browsers | iroh's own docs: browser connections always go through a relay over WebSocket, still end-to-end encrypted. |
| Sia | HTTPS to our renter; direct-from-host later | |
| Bindings | UniFFI for Kotlin and Swift; wasm-bindgen for TypeScript (generates the TypeScript types) | |
| Build targets | `aarch64-linux-android` (+ x86_64 emulator), `aarch64-apple-ios` (+ simulator), `wasm32-unknown-unknown` | sntrup761 is C code from PQClean: builds with the Android NDK and Xcode; WebAssembly build **[check]**. |
| Not in the core | Payment proofs | Users never pay; our service does the paid writes. The chat app does not need Quilibrium's proof engine. |

A command-line build of the core serves as the test harness on PC.

## 4. Mobile: Kotlin Multiplatform + Compose (Android) + SwiftUI (iPhone)

**Shared Kotlin layer** (`shared`):
- Screen state (view models as state flows), navigation, formatting, settings.
- Rust core reached through **Gobley** (UniFFI bindings for Kotlin Multiplatform: Android, JVM and Kotlin/Native are supported; no WebAssembly target, which is fine since the web app uses TypeScript).
- `expect/actual` for platform services: secure key storage, notifications, background work, camera/QR, file pickers, call integration.

**Android** (`androidApp`): Jetpack Compose; Android Keystore (StrongBox where present) wraps the database key; WorkManager for periodic mailbox checks, UnifiedPush as an option for instant delivery; a foreground service for long transfers and calls; Telecom integration for calls; `cargo-ndk` builds the core.

**iPhone** (`iosApp`): SwiftUI over the shared layer exported as an XCFramework with **SKIE** (makes Kotlin flows, suspend functions and sealed classes pleasant in Swift; Kotlin's own Swift export is not production-ready yet, so Objective-C export + SKIE is the current recommendation); Keychain and Secure Enclave; a **Notification Service Extension** that wakes on our content-free push, fetches from the mailbox and shows the decrypted message (about 30 seconds and ~24 MB of memory allowed: the core must fit **[check]**); PushKit + CallKit for calls; big transfers only while the app is open (Sia covers the rest).

Needs: a Mac for iPhone builds, Apple developer account ($99/year), Google Play account ($25 once).

## 5. PC web app (browser only, linked from the phone)

**Stack**: TypeScript, React, Vite; the core runs as WebAssembly in a Web Worker so the screen never freezes; installable as a PWA from the browser (own window, works with Web Push), still a browser app.

**Linking**:
1. The browser creates its own device keys and shows a code (its public key and a one-time meeting mailbox).
2. The phone scans it, shows a short code to compare, and signs "this browser belongs to my account".
3. The phone sends, sealed to the browser's key: contacts, groups, mailbox addresses; recent history follows as a transfer.
4. The phone publishes the updated device list; contacts' apps start encrypting to the browser too (each device is its own member in MLS).
5. The phone can unlink it at any time; a browser unused for 30 days is unlinked automatically. The 24 words never reach the browser.

**Reaching Quilibrium from a browser**: browsers cannot open raw connections, so the web app talks to nodes through a **bridge**: a small WebSocket-to-node pipe.
- Preferred: a **blind pipe**. The PQNoise handshake runs inside the browser (in the core), so the bridge only forwards ciphertext and cannot read or alter anything. This needs HTTP/2 gRPC running inside WebAssembly over our own stream **[check: the main technical risk of the web app]**.
- Fallback: a bridge that talks to the node itself and offers a simple API. It would see which mailboxes a browser asks for (what a node sees anyway); message content stays end-to-end encrypted, and contact keys come from the phone, not from the bridge.
- Bridges run in the **operators' relay package** (plus one of ours as backup). A side effect: mailbox nodes see the bridge's address, not the browser's.
- Each relay/bridge needs a hostname and a TLS certificate (browsers require it, and iroh relays do too): we give each operator a subdomain of ours and the package obtains certificates automatically.

**Files**: download and upload through an operator relay (iroh relay-only mode) or Sia. Direct browser-to-device transfer over WebRTC data channels can come later to cut relay traffic.

**Calls**: WebRTC is built into browsers.

**Notifications**: while a tab is open, the app polls through the bridge; when closed, Web Push through our wake-up relay shows "New message" without content.

**Local storage**: database in the browser's private file system, encrypted with a key the browser keeps non-exportable; optional passkey or passphrase lock.

**The honest weakness of a browser-only PC app**: the app's code is delivered by a web server on every visit, so whoever controls that server could ship altered code to one person. Mitigations: static files only, strict content security policy, no third-party scripts, a service worker that pins the installed version and asks before updating, reproducible builds, and each release's fingerprint fixed on Quilibrium so anyone can compare. Damage is bounded because the browser is a linked device: it never holds the 24 words and can be unlinked from the phone. An installed PC build would remove this weakness and is not planned (decision above).

**Hosting**: static files on any static host under our domain (Quilibrium Inc's QStorage can host static sites: an option to test).

## 6. Repository layout (proposal)

```
core/            Rust workspace: chat-core, quil-light (shared with the wallet), ffi-uniffi, ffi-wasm, cli
mobile/shared    Kotlin Multiplatform module
mobile/androidApp
mobile/iosApp    Xcode project (SwiftUI)
web/             React + TypeScript + Vite
services/        wake-up relay, parking + Sia permission service, release fingerprints
relay-package/   file relay, call relay, web bridge, auto-TLS (for operators)
```
A new repository; the Quilibrium test-network tools stay in this one (`tools/quil-node/`).

Build: Gradle (with Gobley's plugin and cargo-ndk), Xcode, Vite + wasm-pack. CI builds all three targets on every change (a macOS runner for the iPhone build), so the iPhone side never falls behind.

Tests: core tests against the local Quilibrium test network; protocol test vectors shared by all platforms; shared-layer unit tests; Playwright for the web app; real devices for notifications, background limits and calls.

## 7. Phases

0. **Spikes** (each ends in yes/no):
   1. The core skeleton builds for Android, iPhone and WebAssembly, including sntrup761 and Falcon.
   2. Native: PQNoise + mailbox put/get against the local test network and a mainnet node.
   3. Browser: the same through a WebSocket bridge as a blind pipe; otherwise the fallback bridge.
   4. Gobley into the shared layer; SwiftUI through SKIE; one message shown on both phones.
   5. Encryption layer: run the Coppice research code on desktop through our interface (2 devices, 1-to-1 and a small group; measure message and membership sizes against the 64 KiB mailbox limit); keep OpenMLS (and its WebAssembly build) as the fallback test.
   6. Browser storage (SQLite on the private file system) with the core.
   7. iPhone notification extension: fetch and decrypt within its time and memory limits.
1. **Core engine + Android text**: accounts (24 words), contacts by name/link/QR, 1-to-1 text, parking, history backup.
2. **Web app, linked device**: linking, text, notifications, bridges (ours first).
3. **iPhone text**: SwiftUI screens, notification extension, wake-up relay.
4. **Files**: direct transfers on phones, relay and Sia on all three; operator relay pilot including bridges and hostnames.
5. **Calls**: 1-to-1, then small-group mesh; CallKit and Telecom.
6. **Groups hardening and privacy routing** (onion route-building client on phones).
7. **Security review, audit, store releases.**

## 7.1 Prototype: servers and setup

**Prototype scope**: two Android phones (or one phone and an emulator) exchanging text through Quilibrium mailboxes, accounts from 24 words, contacts added by QR code; then the PC web app linked from the phone through a bridge. No files, calls, operators, Sia or iPhone yet.

**Encryption in the prototype**: none of our own. The user chose to wait for the Coppice SDK, so the prototype exercises accounts, mailboxes, linking and screens with dummy payloads behind the encryption interface; it is not a usable messenger until the SDK is integrated. In parallel the Coppice research code is studied on desktop.

**Stage A: everything on this PC (€0)**

| Piece | What | Notes |
|---|---|---|
| Quilibrium network | The local test network already scripted in `tools/quil-node/` (1 archive + 3 nodes in WSL) | Cap WSL memory first (`.wslconfig`: `memory=16GB`); it grew to 33 GB before. Mailboxes are free and need no QUIL. |
| Web bridge | Our small WebSocket-to-node program, on localhost | Browsers accept an unencrypted `ws://localhost` from a page on localhost, so no certificate yet. |
| Web app | Vite dev server on localhost | |
| Phones | Android emulator (reaches the PC at `10.0.2.2`) or a real phone on the same Wi-Fi | For a real phone, expose the WSL ports to the network (WSL mirrored networking or a port proxy). |

**Stage B: the real network, one small server (~€5–10 a month + a domain at ~€10 a year)**

| Piece | What | Notes |
|---|---|---|
| Mailboxes | Mainnet Quilibrium nodes, used directly | By the node code any authenticated peer may use a node's inbox; the first spike confirms it on mainnet. Tell the Quilibrium team we are testing. |
| One small server (2 vCPU, 4 GB) | Web bridge with a real certificate, static hosting of the web app; later the wake-up relay and the parking service | Browsers need `wss://` with a valid certificate, hence the domain. |
| Our Quilibrium node | Only for paid writes (history backup, parking, anchoring keys and names) | Not needed for the first prototype: contacts by QR, history kept locally. The node on this PC can be restarted when needed (~0.01 QUIL was enough for a test write). |

**Not needed for the prototype**: operator relays, Sia, call relays, the iPhone wake-up relay, app-store accounts.

**Tools to install on this PC**: Rust (1.89+ for the Coppice test) with the Android targets, Android Studio with the SDK and NDK, `cargo-ndk`, JDK 17+, Node.js with `wasm-pack`, CMake and clang (for the C crypto code), Gradle with the Gobley plugin.

**Later, when the iPhone work starts**: a Mac with Xcode; an Apple developer account ($99 a year, required for push notifications and for installs lasting more than 7 days); a wake-up relay with an Apple push key. Google Play ($25 once) only at release; test builds install directly.

**Accounts and keys to create**: a new git repository; a domain; one server; no QUIL or Siacoin until paid writes and files.

## 8. Costs added by the web app **[est]**

Bridges carry text only (negligible traffic, part of operator relays), a DNS zone and static hosting (~€0–20 a month), Web Push (free). No change to the per-user figures in `private-chat-plan.md`.

## 9. Risks

- gRPC inside PQNoise inside WebSocket in WebAssembly (web app's blind pipe).
- Browser-delivered code (section 5).
- iPhone background limits and the notification extension's memory limit.
- Three UI codebases (Compose, SwiftUI, React): kept thin by the Rust core, but still three.
- Multi-device with MLS: each device is a group member, so linking and unlinking touch every conversation.
- Dependence on young tools: Gobley, SKIE, iroh in browsers, post-quantum MLS suites still in draft.

## 10. Open decisions

0. How the Coppice SDK runs in a browser (the decision is a full browser device; the research code has no WebAssembly build and needs a rollback witness a browser cannot really provide): to settle with Quilibrium when the SDK ships.
1. New repository name and the app's name.
2. Blind-pipe or fallback bridge (after spike 3).
3. Whether to add an installed PC build later (not planned).

Detailed design: `docs/private-chat-design.md`. Setup checklist, spikes and work breakdown: `docs/private-chat-spikes.md`. Quilibrium mailbox protocol: `docs/private-chat-quil-client-spec.md`.

## Sources checked 2026-11-20

- Gobley (UniFFI for Kotlin Multiplatform; Android, JVM, Kotlin/Native; no WebAssembly): https://lib.rs/crates/gobley-uniffi-bindgen , https://github.com/gobley/gobley
- iroh in browsers (relay-only over WebSocket, end-to-end encrypted): https://docs.iroh.computer/deployment/wasm-browser-support
- OpenMLS post-quantum suite (X-Wing): https://cryspen.com/post/pq-openmls/ ; IETF draft: https://www.ietf.org/archive/id/draft-ietf-mls-pq-ciphersuites-06.html
- SKIE and Kotlin's Swift export status: https://skie.touchlab.co/intro , https://touchlab.co/the-future-of-kmps-ios-interop
