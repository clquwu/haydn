# Haydn — Feature & Roadmap Tracker

> Last updated: 2026-12-28. What nobody has tried on real screens yet: [UNTESTED.md](UNTESTED.md)

A living checklist of what is built, verified, and live in Haydn today, and what is queued next.

---

## Built & Verified

### 1. Post-Quantum Messaging, Small Groups & Identity (`coppice-client`, `haydn-core`, `mobile/shared`)
- [x] **Zero-phone-number onboarding:** Required display name + optional public `@username`, 24-word BIP39 identity derived on-device (`Falcon-512` account statements, `NTRU` via pinned `coppice-client`).
- [x] **Private single-use invites (zero plaintext display names):** NTRU-sealed invitations with `haydn://invite/...` direct-to-app QR deep links, `#a=<acct>&o=<offerSha>&n=<base64urlName>` client-only fragment pins, joiner name sealed inside NTRU v2 payload, and non-consuming preview.
- [x] **End-to-end encrypted exact-match public usernames:** Opt-in `@username` publishes a Falcon-signed X25519 sealed-intro public key (zero plaintext display name on relay); senders encrypt `{display_name, intro_text}` into fixed-size 1 KiB AES-256-GCM ciphertexts before POSTing so username servers cannot read requests even before acceptance.
- [x] **Post-quantum 1:1 DMs:** Real Coppice E2E encryption, crash-safe transactional outbox with contiguous-prefix retirement, strict FIFO async send, active-chat fast-path polling (`1.5s` active / `350ms` enrollment burst / `3s` idle / `5–8s` offline backoff), fail-closed device revocation & egress fencing.
- [x] **Small Encrypted Groups (2–8 people):** Owner-managed small groups tunneled over pairwise verified post-quantum Coppice channels (zero relay group-roster leakage, verified per-sender attribution, text/reactions/voice notes/files, and fail-closed read-only archiving on owner loss with zero silent group recreation). Members who never met are connected automatically: one makes a one-time invite for exactly the other account and the owner passes it on. The chat it opens is hidden and only carries group messages and calls.
- [x] **Live WebRTC Audio & Video Calls:** Real `io.github.webrtc-sdk:android` media streams wired over Coppice-encrypted `CallOffer`/`CallAnswer`/`CallIce`/`CallEnd` signaling + strict TURN `RELAY_ONLY` enforcement when IP hiding is enabled (zero direct-IP fallback):
  - **1:1 chats:** Live encrypted **Audio & Video** calls with fullscreen remote `SurfaceViewRenderer` + rounded local PiP preview and camera/mute/speaker controls.
  - **Group chats:** Live encrypted calls. They start with sound only. Up to 4 people at a time can turn their camera on, and the others are heard.
- [x] **Rich messaging & fixed-size bucket padding:** Replies, emoji reactions, voice notes, photos & file attachments (in-app Photo Picker + file picker, automatic EXIF/GPS stripping, SHA-256 verification). All `HaydnEvent` payloads are padded (`HPD1`) to fixed buckets (`512 B`, `2 KiB`, `8 KiB`, `32 KiB`) across Rust & Kotlin, and encrypted media blobs are padded (`HMB1`) to coarse buckets (`64 KiB`–`7.8 MB`). Long-press opens a small bar at the message, and voice notes play at 1x, 1.5x or 2x.
- [x] **Unlinkable capability-token enrollment mailboxes:** New chats mint opaque `cap-<64hex>` channels registered via `POST /v1/mailbox/caps` and authenticated strictly via `X-Haydn-Mailbox-Cap` (zero account IDs or group IDs on mailbox POST/GET).
- [x] **New display names reach everybody you already chat with**, encrypted in each chat, with a small note there. Spaces keep the old one.
- [x] **Disappearing messages:** Off, 1 hour, 1 day or 7 days per chat, in private chats and groups. Everyone sees the change. Each phone deletes the message, quotes of it and its SDK row on time, also offline, and backups skip it. The encrypted file on the relay still lasts up to 7 days, but its key is gone.
- [x] **Answers from an alert:** the alert of an unlocked phone shows the message, and it can be answered or marked as read there. On a locked phone, or with “Messages in alerts” off, it says nothing.
- [x] **Typing indicator:** only to somebody who was in the chat a moment ago, with a switch, on by default.
- [x] **Several photos and words:** up to 10 photos go together, words come in the same bubble as their photo.
- [x] **View once:** a photo opens one time, in a window that can't be captured. It is gone from the phone before it is shown, and never in a backup.
- [x] **Notes to self:** text, photos, files and voice notes that stay on this phone. Text is in the message backup.
- [x] **Unified Inbox search:** Searches chats, local message history (paginated + jump-to-message), and offers 1-tap `@username` / invite-link start-chat shortcuts.

### 2. Multi-Device & Seed-Free Browser Linking (`AGENTS.md §2.6`)
- [x] **Seed-free phone-authorized device/browser linking:** Phone generates a short-lived (5-minute) single-use `haydn://link/<session>?r=<origin>#k=<ephemeralKey>&a=<acct>` QR/code (**24-word seed never leaves the phone or touches the browser**). Companion devices/browsers submit their own local public device key over AES-256-GCM `/v1/pairing/{session_id}`, phone approves via `CoppiceAccount.change_devices` rev `N+1`, and users can view & revoke linked devices (up to 15) in 1 tap under **You → Linked devices & browsers**.
- [x] **Linked browser (`web/`):** Reads and sends chats through the phone while Haydn is open on it. The browser holds its own Coppice device key, the phone approves it, and messages travel over a sealed in-memory relay channel (`/v1/companion`). See `web/README.md`. Hidden in the first version: `-Phaydn.linkedBrowser=true` shows it.

### 3. 3-Layer Privacy-Preserving Backup & Restore
- [x] **Layer 1 — `.haydn-backup` Identity Key Backup:** Pure KMP RFC 9106 Argon2id (32 MiB) + AES-256-GCM export/import + Passkey-PRF hook, SAF UI, and RAM zeroization.
- [x] **Layer 2 — Zero-Knowledge Encrypted Recovery Directory:** HKDF-derived `dirKey` + deterministic slot ID, padded contact/chat locator on `/v1/backup/slots/{slot_id}` with monotonic anti-rollback protection. The first page always has 16 KiB. A long list goes on in up to three further pages of 32,740 bytes each. When all are full, the oldest groups and archived chats are left out, and the backup settings say how many.
- [x] **Layer 3 — Encrypted Message Archive (Default ON, opt-out in Settings):** Fixed 64 KiB padded text chunks with random object IDs on strictly owner-only `/v1/backup/chunks/{object_id}`, full server wipe on toggle OFF, and automatic restore on recovery.

### 4. Provable No-Log Relays, IP-Hiding Transport & Standalone `haydn-node`
- [x] **TEE Remote Attestation (`GET /v1/attestation`):** Honest hardware enclave quote endpoint (AWS Nitro Enclave / AMD SEV-SNP / Intel TDX, or explicit `"software_unattested"` dev mode — never faked!) + client `RelayAttestationVerifier` + pinned PCR0 verification UI.
- [x] **Hiding the IP address (two servers, sealed requests):** with two or more servers in its list, the app seals each request for the server it is meant for and hands it to another one, which can't read it (`/v1/forward` to `/v1/sealed`). If no server can pass a request on, it fails and never goes directly. A SOCKS5 proxy can be used too. It only hides something once two different operators run the servers, and the app says so.
- [x] **A chat on two servers (on by default):** the owner's phone registers the chat on a second one of its servers, from another operator if there is one, and tells the other person inside the chat. The servers pass encrypted messages on to each other (`mirror.rs`), and the app uses the second when the first doesn’t answer. One switch in the settings turns it off.
- [x] **Usernames on other servers:** `@name@server` finds somebody who shares no server with you. The app asks before it uses a server you don't know.
- [x] **New accounts cost a second of computing** (scrypt, `work.rs` and `AccountWork.kt`), against mass sign-ups. Each server sets how much.
- [x] **Privacy notice:** [PRIVACY.md](PRIVACY.md) says what servers store and what they can still see.
- [x] **Package for running a server (`haydn-nodes` repository, `services/haydn-node/`):** one signed release with optional parts (Spaces hub, large voice channels, backups, watching other servers), `setup.sh` for new operators, updates that go back if the new version doesn't work, and `harden.sh` for the server itself. The programs log only what went wrong, by kind.

### 5. Android UI, Security Audits, Tests & Benchmarks
- [x] **Screen Lock + Optional Hardware Passkey Gate:** Real `BiometricPrompt` unlock with fingerprint, PIN, pattern or password (plus optional `AndroidKeyStore` ECDSA P-256 hardware passkey, which replaces it with one check that only takes a fingerprint, under **Settings -> Passkey for login & linking**) required for app unlock (cold start + >30s background), account restore, and all device/browser linking actions (start link, approve, revoke), with fail-closed lock screen (`FLAG_SECURE`) and zero em dashes in app copy.
- [x] **Material 3 Expressive (`1.5.0`)** + Android 12+ Dynamic Phone Color, `DM Sans` + `JetBrains Mono`, WCAG AA contrast, 200% font-scale reflow, `FLAG_SECURE` on secret/pairing/lock screens, updated `"Who can see what?"` transparency notice.
- [x] **17 rounds of parallel security audits:** Zero Critical/High findings remaining across Haydn + upstream `coppice-client` fixes.
- [x] **Automated test & benchmark coverage (168 tests passing):**
  - 49 Rust workspace tests (including metadata reduction, TEE attestation, cap-mailboxes, 2-hop OHTTP + SSRF rejection, pairing channel, backup slots/chunks, and real-app mirrored benchmarks).
  - 119 Android/KMP tests (76 `:shared:jvmTest`, 21 `:designSystem` [14 Paparazzi + 3 WCAG contrast + 4 UI state], 22 `:androidApp` unit tests including `AuthRequirementPolicy`, 30s lock timeout, signature rejection, and automated zero-em-dash copy scan).

### 6. Haydn Spaces (Discord-Style Communities — Zero-SPOF Multi-Hub, Audio-Only VC & Coppice Private Vaults)
- [x] **Phase 1 — Falcon-512 Auth, Live WebSockets & Invite Deep Links:** Post-quantum Falcon-512 `AccountStatement` + origin-bound `RequestProof` authentication (`/v1/session`, anti-replay nonces, persisted statement anti-rollback), mandatory Falcon-signed `PublicSigned` messages (`signature_verified`), zero-dependency RFC 6455 foreground WebSocket streaming (`/v1/streams`), `haydn://space/...` QR + deep links, and admin invite code rotation.
- [x] **Phase 2 — Live Audio-Only Voice Channels (Audio VC):** Real server-synced voice presence (`GET /v1/spaces/{id}/voice` + WS `voice_join`/`voice_mute`/`voice_leave` with automatic disconnect cleanup), audio-only WebRTC mesh signaling (`SpaceVoiceController.kt`, strictly zero video tracks + server-side `m=video` rejection + fail-closed TURN `RELAY_ONLY` when IP hiding is on).
- [x] **Phase 3 — True Coppice PQ E2EE Private Vault Channels:** `PrivateVault` channels activate and route through genuine `coppice-client` post-quantum groups (`activateSpacePrivateVault`), setting `privacyClaims = true` ONLY when backed by a real enrolled Coppice group.
- [x] **Phase 4 — Rich Discord-Style Messaging, Roles & Moderation:** Replies, emoji reactions, author edits, author/mod tombstone deletions, pinned messages, older history `before=` pagination, server-enforced per-channel slow mode (`429`), channel settings/delete, custom role upsert & member role assignment, Kick/Ban/Unban, Owner transfer, and Leave Space — all inside the Discord-style swipe-right UI with our top Space strip. Messages show their date. `GET /v1/spaces/{id}/search` finds text and author names in one channel or in every channel the member can read, reading at most 5,000 messages per search.
- [x] **Phase 5 — Zero-SPOF Hub-to-Hub Standby Replication & 1-Click Self-Host:** Merkle-verified standby snapshot replication (`GET/POST /v1/spaces/{id}/replicate`) with monotonic anti-rollback (`409`), merged by message ID so nothing sent during an outage is lost. An admin's phone copies the Space between its hubs by itself, about a minute after a change, and everyone returns to the first hub once it answers and has the posts from the meantime, or after a day. Plus 1-click Docker/systemd deployment bundle (`services/haydn-space-node/deploy/`).
- [x] **Phase 6 — Scale Benchmarks, Storage Optimization & Dual-Agent Security Hardening:** 1,000-member Merkle tree build in `0.35ms` (`9.4us` proof verify), 5,000-message Block-Roaring search in `12.67ms` (6x speedup via cached segment read handles), and 50-message history pagination in `0.13ms`. Followed by a full dual-agent (Gemini + Codex High) audit fixing all **5 Critical + 18 High** findings across `haydn-space-node`, `mobile/shared`, and `mobile/androidApp` (device-revocation session kill, replication auth & path-traversal hardening, lock-free timed WebSocket writes, strict `m=audio`-only SDP parsing, RBAC escalation prevention, length-prefixed Merkle `v2` leaves, crash-safe `sync_data()` persistence, mic mute persistence across lazy WebRTC tracks, strict `RELAY_ONLY` enforcement with zero localhost-prefix bypass, RFC 6455 fragmentation & mid-frame timeout handling, `KEY_CHANGED` Private Vault gating, and read-only announcement composers) — **152/152** Kotlin/Android/Paparazzi tests + **6/6** Rust Space tests passing.
- [x] **Phase 7 — Large Audio Stages (SFU Bridge + Speaker/Listener/Hand-Raise) & Quilibrium L1 `SpaceManifest` Anchoring:** Added `VoiceStageRole` (`Speaker`/`Listener`), `hand_raised`/`muted_by_mod` stage moderation (`voice_raise_hand`, `voice_set_role`, `voice_mod_mute`, up to 1,000 listeners / 8 speakers), optional audio-only LiveKit/Str0m SFU HS256 JWT grant bridge (`POST /v1/spaces/{id}/voice/{cid}/sfu-token`, strictly `canPublishSources: ["microphone"]`, `canPublishData: false`, `can_publish_video: false`) + Docker `--profile sfu` sidecar, and Falcon-signed Quilibrium L1 `SpaceManifestAnchor` checkpoints (`GET/POST /v1/spaces/{id}/anchor`, deterministic length-prefixed `haydn.space.anchor.v1|` SHA-256 verified byte-for-byte across Rust & KMP, exact 3-byte SHAKE256 Dispatch bloom filter + `InboxMessagePut` protobuf frame encoding without dialing mainnet, durable `anchor.json` persistence & standby replication). Android UI (via Codex High) adds Stage status/role/hand-raise/mod controls and the Quilibrium anchor verification card — **156/156** Kotlin/Android/Paparazzi tests (`83` shared, `28` designSystem with all 16 goldens byte-identical, `45` androidApp) + **7/7** Rust Space tests + `clippy -D warnings` passing.
- [x] **Mentions and notifications in Spaces:** `@name` picks a member, the message shows it, and the phone of that member alerts, also while Haydn is closed. Each Space can be muted.

---

## Remaining / Future Roadmap

### Missing next to Discord and Signal (checked in the code, 27 December 2026)
Before launch, in this order: the basics everywhere and in the list of chats, then Spaces with mentions and files, then editing messages and managing groups, then pictures, icons and categories. Left out for now: bots and own emoji.
Everywhere:
- [x] Links in messages open with a tap
- [x] Copy the text of a message
- [x] Forward a message, and share into Haydn from other apps
- [x] Profile pictures: made small on the phone and sent encrypted in each chat. In Spaces only if somebody wants that, because the hub sees them
- [x] Files and voice notes straight from phone to phone in chats between two people, while both phones are there. Otherwise, or while somebody hides their IP address, over the servers
- [ ] Files straight from Sia to the phone, with a "Hide from Sia nodes" switch, off from the start, that fetches them through our server. Built on 28 December 2026 and tested with a local stand-in. The live servers don't give phones the tickets for it until that is approved
- [x] Bold, italic and code in messages

Spaces:
- [x] Mentions, notifications and mute, see section 6
- [x] Photos, GIFs, files and voice notes in channels
- [x] Icon for a Space, categories for channels, another order of channels
- [x] Private channels for some roles only, and the "Manage roles" and "Admin" permissions in the app
- [x] Timeouts, a log of what moderators did, reporting a message, invites that end
- [ ] Threads, polls, events, a list of public Spaces
- [ ] Sound in large stages, and video or screen sharing in voice channels

Chats and groups:
- [x] Edit a message, and delete it for everybody
- [x] Mute a chat, pin it to the top, and mark it as unread
- [x] Block a contact, and unblock anybody again from the list in the settings, also people who only asked by username
- [ ] Add or remove people in a group, leave it, and rename it
- [ ] Videos that play in the chat, and more than one photo at a time
- [ ] Typing indicator, view once, and answering from the notification
- [x] Calls go on while none of our servers answers, in chats over Quilibrium. Tested on this computer only, see [START-HERE](START-HERE.md)
- [x] Video in group calls: everybody in the group can join, with up to 4 cameras on at a time. The others are heard
- [ ] Screen sharing

- [ ] **Live Mainnet Quilibrium L1 `SpaceManifest` Broadcast:** Enable live PQNoise broadcast of the already-encoded `InboxMessagePut` manifest anchor frames to approved Quilibrium mainnet nodes once mainnet traffic is explicitly authorized.
- [ ] **Live Production SFU Deployment & Load Test:** Deploy the `--profile voice` LiveKit sidecar in staging and load-test 100–1,000 simultaneous audio-only listeners against `haydn-space-node`.
- [x] **Upstream `coppice-client` PRs #1–#6 merged** (2026-12-20). Since 2026-12-26 Haydn uses its own version with our open pull requests #7–#23 as well, see [COPPICE-PIN.md](../core/COPPICE-PIN.md).
- [ ] **iOS / Kotlin Multiplatform port** (reusing pure KMP `mobile/shared` + official `coppice-mobile` Swift bindings).
- [ ] **Messages over Quilibrium:** built and tested on private nodes and shortly on public ones, on from the start since 27 December 2026, without effect while the app knows no nodes. Next: nodes in the signed list of servers, then the public network, both with approval. See [START-HERE](START-HERE.md#messages-over-quilibrium).
- [ ] **Browser without the phone:** make a linked browser a member of each chat, so it works while the phone is off.
- [ ] **Physical two-device field validation** of live WebRTC audio/video, group audio calls, and browser QR pairing over real LTE/Wi-Fi + TURN.
