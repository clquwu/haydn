# Private chat app on Quilibrium: plan

Written 2026-11-20 to start this product in a fresh conversation. Figures marked **[est]** are estimates; protocol facts are from Quilibrium's source, release v2.1.0.26; Sia prices are Siascan medians given by the user on 2026-11-20. Visual pages (private artifacts): comparison https://claude.ai/artifact/UkBg8DJp3gXgTkm7nTVVkN, operator relays https://claude.ai/artifact/JtcE5rrU77eLZFw4tbdzFs.

## 1. Decisions

| Date | Decision (user's words where useful) |
|---|---|
| 2026-11-20 | Use the Quilibrium network as much as possible ("try to use quil network most as possible"). |
| 2026-11-20 | **No files on Quilibrium** ("don't use for files"). |
| 2026-11-20 | **No payments in the app** ("i don't want to add payments in the app"). Users never pay or need QUIL; we pay network fees, Sia and operators from our own wallets. |
| 2026-11-20 | Files: **direct device to device first**; when blocked, **relays run by Quilibrium operators** (paid in QUIL by us), users' own always-on devices first, **one relay of ours as backup**. |
| 2026-11-20 | **Sia for files to offline recipients**, run with **Sia's own software on our server** (not the hosted plan). Files kept 7 days, ~1.5 downloads on average. |
| 2026-11-20 | Messages not picked up within 7 days are **parked on Quilibrium** as paid data. |
| 2026-11-20 | **Calls peer to peer**: 1-to-1 and small groups direct (mesh); relays only when blocked. |
| 2026-11-20 | Accounts are keys from 24 words; no phone number, email or password. |

Open decisions: section 14.

## 2. Product

A private messenger that is as easy as Threema, freer than SimpleX, and keeps working if our company disappears.

MVP:
- Account in one tap (keys from 24 words), optional readable name, find people by name, link or QR.
- 1-to-1 and group text messages, end-to-end encrypted; delivery while offline; history backup and restore.
- Photos and files: direct transfer, relays when blocked, Sia when the recipient is offline.
- Multi-device (desktop and tablet linked by scanning a code); phone-to-phone transfer.
- Notifications (polling on desktop/Android, wake-up push on iPhone).

Next: 1-to-1 voice and video calls, group calls (mesh), guardians for account recovery (shared with the vault), private routing (onion client).

Not planned: payments, public channels or feeds, offline mesh (Bluetooth) messaging.

## 3. What runs where

| Part | Where | Notes |
|---|---|---|
| Message mailboxes | **Quilibrium** operators' nodes | Built-in inbox: 64 KiB per message, 7 days, no replication, 120 messages/hour per sender identity per node, 256 MiB per node, no deletion; all fixed in node code. 2 mailbox nodes per contact. |
| Messages beyond 7 days | **Quilibrium** paid data (parking) | Section 5. |
| Chat-history backup | **Quilibrium** paid data | Text only, compressed, ~12 KB per user per day **[est]**. |
| Identities, names, public keys | **Quilibrium** | Anchored, so we cannot swap keys; our own free name list kept as data on Quilibrium (Quilibrium's own name service is a paid service on a Quilibrium Inc server: optional display only, see `private-chat-design.md` section 3.1). |
| Group member lists | **Quilibrium** | Every change fingerprinted. |
| Delivery receipts, transfer and call offers | **Quilibrium** | Mailbox and fingerprints. |
| Relay directory and operator payouts | **Quilibrium** | Section 8. |
| File bytes | Device to device; Sia when offline | Section 6. |
| Relays | Quilibrium operators (+ our backup) | Files and calls. |
| Call media | Device to device | Section 7. |
| Waking a closed iPhone app (and ringing for calls) | Our wake-up relay | Apple's push is the only way; content-free pings. |
| Submitting writes to Quilibrium | Our node, later a direct-to-archive client | Shared with the wallet's light client. |
| Sia renter (Siacoin, contracts) | Our server | Never on operators' machines. |
| Parking service, Sia upload-permission service | Our small server | Sees only sealed blobs. |

## 4. Accounts and keys

On first launch the app creates a random secret shown as 24 words and derives the identity (signing) key, the message encryption keys and a fresh network identity per connection to Quilibrium's nodes (nodes accept any authenticated peer for the inbox). It publishes the public key and an optional readable name on Quilibrium (our own free name list). The 24 words are the chat app's own, separate from the wallet's and vault's (decided 2026-11-20). With Coppice, devices and conversations get their own identities on top of this account; the detailed model is in `private-chat-design.md` section 2. Each contact gets its own random mailbox address (with Coppice: one shared mailbox per conversation). Keeping the account: the 24 words; optional guardians (3 of 5, the vault's system); phone-to-phone transfer by code; linked devices; no backup means a lost phone loses the account. We never hold users' keys.

## 5. Messaging

- **Encryption**: never Quilibrium's `channel` crate / channels SDK (classical Ed448/X448, no licence of its own; Quilibrium is replacing it). The encryption layer sits behind one interface in our core and is **not built yet**: Quilibrium's founder advised (2026-11-20) to wait for the **Coppice SDK**; MLS (RFC 9420, OpenMLS, hybrid post-quantum suite) is the fallback. See section 5.1.
- **Delivery**: sender writes to the recipient's 2 mailbox nodes; queued messages to the same person are bundled (up to 64 KiB).
- **Parking**: every message also goes, sealed, to our parking service; the recipient's app acknowledges fetched messages (signed, per mailbox) and the parked copy is dropped; unacknowledged on day 6 it is written to Quilibrium under the recipient's mailbox address (batched, ~one network payment per minute for everyone); the recipient reads parked messages after the mailboxes and deletes them (free).
- **Who talks to whom**: random mailbox per contact and sealed sender from the start; later our own route-building client over Quilibrium's onion relays (relays and exits exist, the exit allows inbox put/get; the app must publish a signed routing record; replies through relays are capped near 60 KB). No timing protection until Quilibrium's mixnet ships.
- **Notifications**: desktop and open apps poll adaptively (often in active chats, rarely when idle); Android uses periodic checks or UnifiedPush; a closed iPhone app is woken by our relay with a content-free push, triggered by the sender's app through an opaque token.

### 5.1 Encryption layer: Coppice (read 2026-11-20)

Quilibrium's founder (Discord, 2026-11-20): "you'll probably want to hold out for the coppice sdk, it will make the work required go from days of planning and research to like 30m with an LLM to make a functioning prototype"; "coppice is our replacement for the channels sdk (and triple-ratchet, as it's not PQ safe)". The SDK is not released. What exists is the research implementation `github.com/QuilibriumNetwork/coppice-research` (commit 16d7e25, 2026-11-03; `license = "MIT OR Apache-2.0"`, no restrictive terms; ~28,000 lines of Rust, 16 design documents).

**What it is**: a post-quantum group encryption engine for sets of *devices* (NTRU-HPS-2048-677, Falcon-padded-512, SHAKE256, ChaCha20-Poly1305 through a vendored liboqs subset; no classical hybrid). Its own words: "Experimental cryptographic software. The wire format is a research candidate; there is no security audit or proof of the complete composition." It is not a messenger and contains no Quilibrium integration (no node, inbox, hypergraph or QUIL code). Its spec is referenced in another repository (`../hypersnap/FIP-coppice-spec.md`) and is not included.

| | With Coppice |
|---|---|
| **We no longer build** | The group encryption protocol (ratchets, membership changes, post-quantum crypto); cheap return after being offline (4 requests, ~7.4 KB at 128 devices); ordering, missing-dependency handling and safe retries; attachment encryption in resumable 256 KiB chunks (up to 1 GiB); history handover to a newly added device (signed, paged); hidden member lists (blinded directories) and padding; relay server software with a replication mesh (`coppice-relay`); an encrypted SQLite store for desktop. |
| **We still build, plugging into its interfaces** | Accounts (24 words, account key, device certificates) and the rule that admits a contact's certified devices (`ApprovalPolicy`); the private enrollment channel; the delivery adapter (`Transport`: put, fetch, poll with cursors) over our delivery, with IP hiding (`ConcealedOrigin`); storage, rollback witness and key store on Android, iPhone and browser (only macOS/Windows/Linux adapters exist, none qualified); builds and bindings for Android, iPhone and WebAssembly (none exist; liboqs C code to cross-compile); keeping receiving keys stocked before a device goes offline; the message list (ordering, de-duplication). |
| **We still build, not covered at all** | Calls, push and wake-up, contacts and names, history backup, spam control, direct file transfer and Sia, file/call relays and operator payouts, the web bridge, every screen. |

**What it changes in our design**:
1. **Identity is per device and per conversation, random, and must not be restored from backup** ("Never clone a sending identity or restore it from backup"). The 24 words can restore our account layer and our own history backup, but a new phone is a new device that must be re-admitted to each conversation (a ceremony plus approval) and receives history through a grant or our backup.
2. **Every conversation has one owner device** that approves membership changes; losing it is unrecoverable for that conversation (it must be recreated). The docs do not say who should own a 1-to-1 chat.
3. **Linking a browser or second device** means enrolling it into every conversation, each needing that conversation's owner online. A browser as a full device is the hardest case (no WebAssembly build; a browser cannot keep an independent rollback witness). Alternative: the browser as a companion screen driven by the phone.
4. **Delivery model differs from Quilibrium's inbox**: shared group mailboxes on Coppice's own libp2p relays, retention chosen by the operator, objects up to 8 MiB (attachment chunks 256 KiB, authorization frames up to 8 MiB) against the inbox's 64 KiB and fixed 7 days. Options: run `coppice-relay` in the operators' relay package, or write a `Transport` that puts small records in Quilibrium mailboxes and large objects on Sia. Returning devices that missed several membership changes need history from an online member.
5. **Cost of membership**: receiving-key inventory is tens of MB across a 128-device group and ~540 KB per membership change at that size; not measured for groups of 2–5.
6. **Crypto choices to weigh**: pure post-quantum (no classical hybrid, unlike Signal, iMessage and the MLS drafts), NTRU and Falcon at liboqs's community support tier, unaudited.

**Position**: follow the advice. Do not build an MLS integration now and do not port the research code ourselves (its wire format has already changed incompatibly). Keep the encryption layer behind one interface, build everything that does not depend on it (accounts, Quilibrium client, delivery, parking, files, relays, wake-up, screens, calls), prototype against the research code on desktop to learn its model, and decide Coppice SDK vs MLS when the SDK ships.

**Questions for Quilibrium (ready to paste)**:
> Thanks for the pointer to Coppice. We read coppice-research (16d7e25). To plan around the SDK:
> 1. Rough timeline for the SDK, and will it ship bindings for Android, iOS and WebAssembly (the research crate builds only on desktop)?
> 2. Delivery: will the SDK deliver through Quilibrium nodes (the inbox/dispatch service or something new) or through coppice-relay meshes that operators run? The research crate has no Quilibrium integration.
> 3. Accounts and recovery: identities are random per device and must not be restored from backup. Will the SDK include an account layer (seed phrase, device linking, re-admission after a lost phone)?
> 4. Owner loss is unrecoverable for a group. What is the intended owner for 1-to-1 chats, and is owner recovery planned?
> 5. Will third-party apps be able to interoperate with Quorum over Coppice?
> 6. Is an audit planned, and why NTRU-HPS + Falcon without a classical hybrid?
> 7. We measured coppice-research (16d7e25): a 100-byte text is a 1,217-byte record (666 of them the Falcon signature); creating a group emits about capacity + 5 directory records; an attachment of any size is one 256 KiB chunk; key setup for 50 devices downloads ~26 MB in total. Would the SDK offer optional unsigned (deniable) messages, a batch put, a smaller chunk for small attachments, and lighter key setup for larger groups? Is a small `roster_capacity` (4–8) with 1–2 tickets the intended setting for 1-to-1 chats?

## 6. Files

1. The sender's app chunks and encrypts the file and computes a root fingerprint; an offer (size, fingerprint, key sealed to the recipient, one-time ticket) goes through the mailbox.
2. Both online: direct QUIC connection with router hole-punching (e.g. the iroh library: verified, resumable transfers); if blocked, a relay (the recipient's always-on device, then an operator relay, then ours).
3. Recipient offline, groups, or sender leaving: upload to Sia; the recipient downloads within 7 days.

### Sia at scale (files kept 7 days, 1.5 downloads on average)

Per TB uploaded to the fallback **[est]**:

| Option | Cost per TB uploaded | Notes |
|---|---|---|
| **Sia, own software** | **~$3.4** (storage $0.45 for 2 copies × 7 days, upload $0.04, downloads 1.5 × $1.72 = $2.58, ~10% fees) + our renter server | Independent hosts; ~85% of the bill is the download fee; Siacoin to buy; small files must be packed (Sia stores 40 MiB slabs). |
| Sia hosted plan | ~$1.15 if downloads are free (only ~0.23 TB held per TB uploaded, $4.99/TB beyond 10 TB) | Download terms unknown; 5 Gbps cap; depends on Sia's hosted company. |
| Cloudflare R2 | ~$4.5 ($15/TB-month × ¼ month + request fees; downloads free) | One company. |
| Backblaze B2 | ~$9.7 (free downloads only up to 3× the average stored; 1.5 downloads of week-old files exceed it) | ~$1.6 if served through a partner CDN with free egress. |
| Own servers (unlimited-traffic dedicated) | ~€2–3, bandwidth-bound (~3.5 TB of traffic per TB uploaded) | Ours to operate. |

**Verdict**: Sia is interesting at scale. It costs about the same as R2 or our own servers, and is the only decentralised option. Its bill is mostly the download fee, so:
- cache files on the renter server at the first download, so the second download in a 1.5 average costs nothing (~⅓ off);
- let apps download directly from hosts where Sia's SDK allows, so our server carries no traffic;
- use 1.5× redundancy for 7-day files (enough for transient data).

Even at 1M daily users the Sia fallback is about €0.0015 per user per month (section 11): relays, not storage, dominate the bill.

## 7. Calls

- Ringing: call offer through the callee's mailbox plus a wake-up push (call push on iPhone).
- Identity: keys checked against Quilibrium.
- Media: WebRTC (best mobile support: echo cancellation, codecs) directly between devices, end-to-end encrypted.
- Groups: full mesh up to ~4–6 video or ~10–15 voice participants; above that one well-connected participant forwards the encrypted streams; operator-run forwarders only for very large calls.
- When blocked: operator relays in call mode (a TURN-type relay, e.g. coturn, shipped in the same relay package).

## 8. Operator relay programme

- Operators install one relay package beside their node (file relay and call relay), with a bandwidth cap and a CPU limit.
- They register (address, public key, region, cap, payout address); our onboarding service runs test transfers from two regions and writes the entry, signed by the relay's key, into the directory on Quilibrium. Apps measure their own latency to relays.
- Paid per GB actually relayed: receipts signed by both apps; anonymous, blind-signed usage tokens limit fake traffic per app install; weekly payout cap per relay; spot checks; failing relays leave the directory.
- Settled weekly from our wallet, one private QUIL transfer per operator; a fingerprint of the week's receipts goes on Quilibrium for audit.
- Proposed rate **[est]**: ~€0.005–0.01 per GB plus a small monthly fee per active relay; prefer datacenter operators (~60% of today's operators run from home).
- Recruiting: Quilibrium's Discord, forum, Farcaster.

## 9. Technology

**Client apps are planned in `docs/private-chat-clients-plan.md`** (decided 2026-11-20: PC is a browser-only web app in TypeScript + React, linked from the phone; Android in Compose and iPhone in SwiftUI over a Kotlin Multiplatform layer; one Rust core for all three). Because the web app needs a phone, the phone app is built first; the phases in that document replace section 13's order for the clients.

Shared with the wallet where possible (`docs/quil-wallet-plan.md`):
- **Rust core**: keys from the 24 words, Quilibrium light client (mailbox, data writes, directory reads), MLS, file chunking and fingerprints, iroh transfers, Sia client, receipts and usage tokens.
- **UI**: React + TypeScript in the browser on PC (core as WebAssembly, reaching nodes through operator-run bridges); Kotlin/Compose on Android and SwiftUI on iOS, over a Kotlin Multiplatform layer; Rust reached through UniFFI (Gobley).
- **Calls**: WebRTC on each platform, with our own signalling through the mailbox.
- **Servers of ours**: wake-up relay, parking + Sia-permission service, Sia renter (with cache), backup relay, Quilibrium node until the direct-to-archive client exists, monitoring.
- Libraries to check for licence and maturity: OpenMLS, iroh, libwebrtc, coturn, Sia SDK/renterd.

## 10. Usage assumptions **[est]**

Per daily user: 50 text messages (~0.5 KB each sealed), ~50 MB of files (80% direct, of which ~15% relayed; 20% through Sia, kept 7 days, 1.5 downloads), ~5 minutes of video calls (~15% relayed), ~12 KB of history backup. To be replaced by beta measurements.

## 11. Monthly cost at scale **[est]**

| Item | 10k daily users | 100k | 1M |
|---|---|---|---|
| Operator relays (files ~1.8/18/180 TB + calls ~2.8/28/280 TB; per GB + fees) | €45–85 | €280–560 | €2.5–5.1k |
| Sia fallback (3/30/300 TB uploaded) incl. fees | ~€10 | ~€95 | ~€950 |
| Our Sia renter server(s) with cache | €30–60 | €80–160 | €400–800 |
| Wake-up relay | €5–10 | €20–40 | €100–200 |
| Quilibrium node(s) (until the direct client) | €40–70 | €40–70 | €80–140 |
| Parking + permission service | €10–20 | €20–40 | €80–150 |
| Backup relays | €40–60 | €80–120 | €300–500 |
| Monitoring | €10 | €20 | €50 |
| Quilibrium network fees (backups, parking) | <€1 | <€5 | ~€40 |
| Mailboxes on operators' nodes | €0 | €0 | €0 |
| **Total** | **€190–325** | **€640–1,110** | **€4.5–8k** |
| **Per daily user** | **€0.019–0.033** | **€0.006–0.011** | **€0.0045–0.008** |

## 12. Limits and scaling

- **Mailbox space** (no deletion: every message sits 7 days): 2 copies × 50 messages × 0.5 KB × 7 days ≈ 350 KB per daily user. Today's ~100 reachable nodes × 256 MiB ≈ 25 GB total → about **70k daily users** at most (~50k with headroom). 300 nodes ≈ 150k–200k; 1,000 nodes ≈ 500k–700k. At 1M users we need one of: Quilibrium raising or making the limits configurable, 1 copy instead of 2, or our own mailbox service in the operators' relay package (paid in QUIL) as overflow.
- **Network write capacity for backups**: at 1M users, backups are ~360 GB/month (~12 GB/day), 12–35% of the shared path's daily capacity (~35–100 GB/day). Back up weekly diffs, compress harder, or move large histories to Sia beyond ~100k users.
- **Operator supply**: enough relay operators per region; payouts must beat proving income.
- **Polling load** on volunteer nodes: adaptive intervals.
- **iPhone**: big transfers only while the app is open; Sia covers the rest.
- **Privacy ceiling**: about Briar/Session level until the mixnet.

## 13. Phases

0. **Measurements** (weeks): mailbox put/get latency and reliability on mainnet nodes; how many nodes are reachable; whether an app can publish a routing record and use onion relays; hole-punching success rate (iroh) on mobile networks; Sia renter on a small budget (upload/download speed, slab packing for small files, real fees); WebRTC call quality with an operator TURN relay.
1. **Core**: accounts and keys, 1-to-1 text over mailboxes, parking, history backup, desktop app (Tauri). Gate: messages delivered across 2 nodes with restarts and 7-day expiry handled.
2. **Android alpha**: notifications (polling, UnifiedPush), multi-device linking, files direct + our relay + Sia fallback.
3. **Operator relay pilot**: relay package, directory, receipts and tokens, weekly QUIL payouts, 10–30 operators in two regions.
4. **iPhone**: wake-up relay, file limits in background, calls 1-to-1.
5. **Groups**: MLS groups, anchored member lists, group calls (mesh, forwarder).
6. **Private routing**: onion route-building client.
7. **Security review and audit, public launch.**

## 14. Open decisions

1. One identity across our apps (same 24 words for wallet, vault and chat) or separate.
2. MLS for 1-to-1 too, or a simpler 1-to-1 protocol.
3. Relay rates and the retainer.
4. Name: the app's brand.
5. How the free app is funded (wallet/vault Pro, donations, grants).

## 15. Questions for Quilibrium's developers (ready to paste)

> We're designing an end-to-end encrypted messenger that uses Quilibrium nodes' inbox for mailboxes, stores history and parked messages as hypergraph data, and pays node operators in QUIL to run file/call relays beside their nodes.
> 1. The inbox limits (7-day retention, 64 KiB, 256 MiB store, 120 messages/hour per sender, 4096/hour per node) are constants in `dispatch_service.rs`. Could they become configurable, or raised, and is a delete/acknowledge call planned?
> 2. Is there a plan to replicate inbox messages between nodes, or to tell recipients which node holds their mail?
> 3. Can a mobile app use the onion relays as an originator (it would need to publish a signed routing record), and is an originator client planned?
> 4. Quorum's code delivers messages through api.quorummessenger.com, not through nodes' inbox service. Is the node inbox (DispatchService) meant for third-party apps in production, and will Quorum or the Coppice SDK use it?
> 5. Would you object to operators running a relay package beside their node, and is there any rule about side services?
