# Haydn | Make the first reply easy and the next phone safe

**Strategy and architecture proposal · 17 December 2026 · AGPL-3.0 · For approval**

**Build for the person who receives the invitation.** They should be able to reply without giving Haydn a phone number, making a public profile, reading 24 words or understanding Quilibrium. A week later, either person should be able to explain who can see the conversation, whether a message arrived and what survives a lost phone.

This review covers the six November plans. The 27 November release date comes from the supplied ecosystem update. The public [Coppice client README](https://github.com/QuilibriumNetwork/coppice-client#readme) confirms the SDK, its MIT or Apache-2.0 license and its limits. References below describe the published documentation, not a tested Haydn integration. Pin a commit before implementation. All defaults, targets and scope changes below are proposals.

## 1. Executive diagnosis — where Haydn wins and where people leave

Keep the separate chat identity, no user payments, Android first, linked browser, SwiftUI, operator choice and the ban on file bytes on Quilibrium. Keep the unusually useful wire spec and measurements. **Change the first milestone from “sent bytes through a node” to “two people can carry on a conversation through a crash, a week offline and a phone replacement.”**

| Alternative | What a switcher already gets | Where Haydn can earn the switch |
|---|---|---|
| Signal | [Usernames and number privacy](https://support.signal.org/hc/en-us/articles/6712070553754-Phone-Number-Privacy-and-Usernames) alongside phone registration, plus a [hybrid post-quantum ratchet](https://signal.org/blog/spqr/). | Remove the registration number itself. Offer inspectable routing and recovery choices. PQ alone gives no reason to switch. |
| WhatsApp | [Voice drafts, pause and playback](https://about.fb.com/news/2022/03/new-voice-message-features-on-whatsapp/) and [passkey-encrypted backups](https://about.fb.com/news/2025/10/making-it-easier-to-encrypt-whatsapp-chat-backups/). Their friends are already there. | Win one small circle with a link that works across installation, approachable recovery and voice notes. A text demo will lose that circle. |
| Threema | [Optional phone/email](https://threema.com/en/faq/privacy-protection), [voice messages and Threema Safe](https://threema.com/en/faq/features). | Offer no-cost entry, accessible verification and a visible choice of delivery operators. Publish how operators are funded. |
| SimpleX | [Pairwise queues without a global user ID](https://simplex.chat/docs/simplex.html). | Make optional names and multi-device recovery easier. Haydn’s stable root can link contacts who compare notes. A random mailbox cannot close that gap. |
| Session | [Onion requests to a recipient’s swarm](https://github.com/session-foundation/session-docs/blob/main/session-network/session-protocol/onion-requests-and-message-routing.md). | Compete on understandable device changes and reliable catch-up. Direct node polling exposes the IP. Drop the claim of Session-level privacy. |
| Quorum | [Spaces and community workflows](https://github.com/QuilibriumNetwork/quorum-desktop#readme). The [SDK describes](https://github.com/QuilibriumNetwork/coppice-client#identity-contract) one Space owner with no lost-owner recovery and distinguishes SDK availability from app migration. | Focus on family-sized chats, private invitations, owner-loss continuity and audited operator independence. Avoid claims of exclusive crypto or Quorum interoperability. |

### Five ways the current plan breaks trust, in priority order

1. **The friend gives up.** A recovery exam before a reply, public request addresses and automatic trust from scanning any QR mix three different tasks. A spammer can mint new peer IDs. A forwarded link proves possession only.
2. **The chat appears broken.** A browser can be linked but admitted to zero chats. The owner's phone may be asleep. Recreating a group invisibly could reintroduce a removed member. Users need a usable old chat and a clear boundary before sending to a new audience.
3. **“Sent” hides a delivery gap.** Four historical node round trips prove reachability. [Spike 2](../../docs/private-chat-spikes.md#5-results) left multi-day survival open. One node plus a company copy concentrates availability and metadata. One device acknowledging a group message can strand the rest.
4. **The company can reconstruct activity.** Immediate parking, active-chat polling, a list of wake tokens and a single Sia renter give observers correlated timestamps. The web host can target a single user with altered code. “No company server carrying messages” contradicts sending every message to parking.
5. **The product lacks everyday contracts.** Search appears in UI sketches, but the core has no search or retention rules. Voice, reactions, edits, timers and assistive navigation need defined behavior across retries, linked devices and deletion.

**Five decisions need approval.** Delay the recovery prompt, make history backup opt-in, keep two independent delivery paths, remove immediate universal parking and gate browser release on seed-free linking. Keep the ~50-person goal subject to measured device limits.

## 2. Make the first reply and the hundredth message easy

### First run from an invitation

1. **“Chat with Sam”** opens a preview with **Continue** or **I already use Haydn**. Treat the displayed name as unverified. If installation is needed, show **Install, then open this invitation again** and a paste option. No third-party deferred-link tracker, clipboard polling, contacts import or permissions wall.
2. **“What should Sam call you?”** Offer a local nickname and **Skip**. On the phone generate the separate 24-word BIP39 secret, protect it locally and create a fresh SDK device. Preserve the invitation across setup. Show **“Only this phone can get you back in for now.”** Never put words, account keys or the chat in analytics, crash reports or an install referral.
3. **“Say hello”** sends one short private introduction. Preserve the draft during setup. Show **“Waiting for Sam to accept”** until consent, then **“Setting up chat”** until membership and keys are ready. Offer **Cancel request** before upload and explain when a delivered request cannot be recalled.
4. After the first two-way exchange, offer **“Keep your account if you lose this phone”** with **Set up** and **Later**. Keep an unobtrusive recovery row in Settings. Ask for notifications after showing what a locked screen will reveal, microphone on Record, camera on Scan. No notification permission is needed to chat.

### Explain three separate recovery choices

| What the user wants | Proposed behavior | What can still go wrong |
|---|---|---|
| **Get my account back** | MVP offers a numbered, large-print recovery card with the 24 words, “Haydn only”, restore instructions and a warning that possession gives control. Reveal after device authentication, confirm selected words accessibly and support manual offline copying. Offer a local print layout with a printer/spool warning. | A device lock protects this phone only. A lost phone with no recovery method means a new identity. A copied card cannot be remotely revoked. |
| **Find my chats again** | Offer encrypted chat locators separately using the SDK [recovery directory](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/native-sdk.md#recover-the-conversation-list-from-the-account-seed). Verify pages, tombstones and owner anchors before re-admission. Show last successful save. | A locator lets a new device ask to join. With every prior witness lost, a service can omit or replay entries. No promise of completeness. |
| **Restore old messages** | Off by default. Offer a separate encrypted text archive on Quilibrium with its own random key, retention choice, last successful restore test and explicit recovery-key wrapping choice. Exclude media, timed chats and live state. | Anyone able to unwrap the archive can read its retained past. Show that cost before enabling. Without an archive or eligible grant, start with new messages. |

**Easier recovery in v1.1.** On supported phones offer **“Save an encrypted recovery copy”**. Locally encrypt the recovery material with a random key. Wrap that key using a reviewed platform recovery facility or a key derived from a supported [passkey PRF](https://www.w3.org/TR/webauthn-3/#prf-extension). Store only a versioned authenticated envelope with the chosen OS cloud provider. A login assertion, biometric prompt or device-only Keystore key alone cannot restore it. Require a second-device restore test across the supported provider pair, document cloud-account takeover and lockout, and retain the card alternative. Keep root recovery outside Haydn Web.

**Optional guardians in v2.** Use a reviewed 3-of-5 threshold scheme for a separate recovery key. Require verified, consenting guardians, independent callback checks, a delay with alerts to surviving devices, cancellation and a replacement drill. Explain collusion and unavailable guardians. Reissue shares on rotation. Old copied shares and old envelopes may still work. Never give guardians live device state.

On **Change phone**, keep the old phone working until the new credential, every possible admission and any supported owner handover are confirmed. On **Lost phone**, restore the root, enroll a fresh device, revoke the lost authorization, then track removal and new keys in each chat. Show pending exposure. If the root itself leaked, move to a new identity and reverify with contacts.

### Invitations that survive sharing without becoming a spam directory

- **Default to invitation-only.** Put a high-entropy, revocable, single-use capability and expected root commitment in a link fragment or QR. Propose a 24-hour default, bounded by the signed offer. Keep the large offer out of the QR. Offer a copyable, grouped code of equivalent entropy. A link preview GET never consumes it. Keep the landing page static, with no logging of secrets, redirects, referrers or third-party scripts. The sharing app and page script may still see the link.
- **After an explicit tap**, atomically reserve one signed NTRU offer. Verify account, deployment, device, revision, validity and pin. Cap the introduction at 512 bytes of text, no URLs rendered as links, downloads or media. Retry the identical saved envelope and operation ID. The SDK consumes the key with a durable receipt. Haydn handles consent, pending requests, replenishment and **“Invite used or expired. Ask for a new one.”** A stolen link can win the race. Never silently reroute to a public inbox.
- **Optional names** use exact match, no suggestions or contact upload. Explain public discoverability before publishing. Keep stable request mailboxes out of public records. Resolve to a gated request flow with bounded pending slots, per-target budgets and quiet decline/block/rotate. Reserve capacity for private invitations even during abuse. Node quotas alone cannot enforce this. Do not send read receipts or auto-load avatars before acceptance.

### Keep the phone usable while the computer catches up

Show one checklist on the new device. **“12 chats ready · 3 waiting”** opens just the exceptions. The phone keeps working. A pending chat accepts a local draft, with **Send when ready** requiring review if the audience changes. Retry in bounded batches on resume or an owner wake hint. No need to keep rescanning.

| Event | Required behavior |
|---|---|
| Link requested | Show the browser origin, device description and short comparison on both screens. Offer accessible code entry. Bind an expiring pairing session to the new public credential and require explicit phone approval. No owner role or automatic transcript export. |
| Account authorized | For each selected chat independently verify the owner, bind the exact join offer, resume inventory jobs, collect durable readiness receipts and check the committed roster before enabling Send. Existing devices can fetch with `poll_delivery` when the owner is away and local keys suffice. |
| Owner unavailable | Show **“Sam’s phone needs to come online to add this device. You can still chat on your phone.”** Offer **Remind once** or **Cancel**. A timeout alone never elects an owner. |
| Owner permanently lost | Offer **Start a replacement chat**. Create a fresh group and owner anchor. In a DM both pinned accounts confirm. In a group show the last verified roster and changes, individually re-invite confirmed members and require each to opt in. When membership is uncertain, start empty. Show pending and excluded people before the first send. |
| Continuity or conflict | Put a visible **“New chat started · Review members”** divider above the read-only local archive. Keep independent IDs, keys and histories. Never forward old drafts, grants or messages automatically. Conflicting successors stay separate until members choose. |
| Unlink requested | Publish the device removal and drive per-chat removal. Show **“Removed from 9 chats · 2 pending”**. Block new sends to a known revoked device. Previously downloaded copies remain. A 30-day inactivity rule needs a phone capable of signing removal. |

**Who owns the chat?** Start with the consenting creator’s phone for groups and the invitation creator’s phone for a DM. Persist one creation operation for both participants to resume. Never give a parking operator signing authority. Test the cost of the owner being offline for a weekend before keeping that rule. A second admin can coordinate a replacement, but cannot recover the old owner key.

### Daily features need consistent rules across devices

Use an encrypted, versioned event with a random logical ID, kind, target ID, optional revision and expiry. Bind it to the authenticated chat and author. Validate rights on receipt, deduplicate across paths, retain bounded out-of-order references and reject cross-chat references. Never accept author identity from display text.

| Feature | Behavior to build and test |
|---|---|
| Quick replies and reactions | Reply by menu, keyboard or swipe. Reference the original ID, omit copied text after expiry. One reaction per account per message, replace or remove, deterministic conflict order, mute reaction alerts. Notification replies require unlock. |
| Voice and media | Tap Record, Pause, Resume, Review, Send or Discard. No hold required. Start with short Opus notes, playback speed, seek, resume, optional text description and offline transcription where supported. Strip location and EXIF by default, compress locally, show size and offer Original with a metadata warning. Encrypt thumbnails too. No remote URL previews by default. |
| Local search | Index permitted text inside the encrypted device database. Keep index, temporary files and journals protected. No OS-wide indexing, server queries or query logs. Remove locked chats, deleted revisions and expired text from results and snippets. Rebuild under the same policy. |
| Edit and delete | Author-only edits within a proposed 15 minutes, marked **Edited**. Order by authorized revision then stable event ID. A valid delete wins over late edits. Separate **Delete here** from **Ask everyone to delete**. Recipients can retain copies. |
| Disappearing messages | Offer Off, 1 hour, 1 day, 7 days for future messages. Announce changes to everyone. Use an authenticated absolute deadline fixed at first send, never extended by edits, delivery or restore. Suppress expired arrivals before display. On clock uncertainty pause display and reconcile. Exclude from backups, grants and parking. Gate on the purge test in §4. |
| Offline and reconnect | Persist locally before showing **Queued**. Resume with backoff and jitter, expose **Try now** and last successful check. No duplicate bubbles. Distinguish stale membership, unavailable storage and an expired attachment. Offer **Ask to resend** if a seven-day file has gone. |

## 3. Accessibility is a release condition

A person must be able to accept an invitation, verify a friend, send and hear a reply, recover an account and revoke a browser **without a camera, sight, hearing, precise gestures or memorizing a code**. Offer equivalent paths. Test them with people who use them.

| Surface | Acceptance criteria |
|---|---|
| Android · Compose | Use [Compose semantics](https://developer.android.com/develop/ui/compose/accessibility/api-defaults) for role, name, state, selection and custom actions. TalkBack reads author, message, time and status once. Expose Reply, React, Play and More separately. Hide decorative ticks. Reserve non-overlapping **48 × 48 dp** targets even for 40 dp artwork. Use sp, wrap at **200%** font scale, move actions below text. Test TalkBack, Switch Access, hardware keyboard and one-handed reach with the keyboard open. |
| iOS · SwiftUI | Follow [Apple accessibility guidance](https://developer.apple.com/design/human-interface-guidelines/accessibility). Support VoiceOver actions and headings, logical rotor order, Dynamic Type through the largest accessibility category, Bold Text, Increase Contrast, Reduce Transparency and Reduce Motion. Use **44 × 44 pt** targets. Test Voice Control and Switch Control. Restore focus after sheets. |
| Browser · React | Meet [WCAG 2.2 AA](https://www.w3.org/TR/WCAG22/). Use landmarks, native controls, named dialogs, visible unobscured focus, skip links and keyboard access to every action. Tab between regions, arrows inside composites, Escape to close and restore focus. Provide a Send button and a configurable Enter shortcut respecting IME composition. Test 200% zoom, 320 CSS px reflow, forced colors and NVDA with Chrome. |
| Every surface | Minimum 4.5:1 normal text, 3:1 large text and essential control edges. Offer opaque light, near-black OLED and high-contrast palettes. Check actual bubble, disabled-state readability and focus over wallpaper. Avoid flashing and blur-dependent separation. Respect reduced motion, replace animated jumps with a new-message counter. Optional distinct haptics for recording start, stop and failure, always paired with visible and spoken states. Keep frequent actions in thumb reach. |

**Trust without panic.** Offer **Check it’s Sam** with an in-person verification QR, grouped digits in large type or user-triggered speech one group at a time over a trusted call. All compare the same reviewed representation of both pinned identities. Let either side pause, repeat and compare without a timer. An invitation QR never grants the verified badge. On mismatch keep drafts and offer **Check again** or **Cancel**. Never auto-speak recovery words or message bodies on a locked device. Allow deliberate screen-reader access to each word after unlock.

| State and evidence | Visible and spoken wording |
|---|---|
| Local durable draft, offline | “Saved on this phone. Will send when connected.” |
| Transport accepted, no peer receipt | “Sent. Delivery hasn’t been confirmed.” |
| Parked copy confirmed | “Still waiting for delivery. Encrypted copy saved until [date].” |
| Authenticated device receipt | “Delivered to one of Sam’s devices.” Read status requires separate consent. |
| New authorized device, same root | “Sam added a device. Review devices.” |
| Different account root | “Sam’s safety code changed. This can happen after a phone change. Sending is paused. Check with Sam.” |

Use one polite status region per active conversation. Coalesce progress, announce an actionable failure once, preserve the reading position during pagination and never move focus for incoming messages. For low literacy, pair one verb with an icon, offer listen/replay and plain-language help. Include a text path for every voice action. Test right-to-left layouts, long translations and verification digits in a fixed reading order. Never require audio transcription by a cloud service.

## 4. Privacy and security — make each claim testable

**Protect content from services, reduce what one operator can correlate, and make exceptions visible.** A compromised unlocked endpoint, a malicious recipient and an observer watching both ends remain outside that guarantee. Publish a short **Who can see what?** screen for the actual route, backup and notification settings. Ship no “anonymous”, “untraceable” or “more secure than Signal” badge.

### 4.1 Use the released SDK at the right boundary

Use the [integration guide](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/integration-guide.md), [native contract](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/native-sdk.md) and [browser SDK](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/browser-sdk.md). Keep Haydn’s Rust core for event rules, Quilibrium, routing and reconciliation. Use one SDK writer per protected store. Use the official `coppice-mobile` C ABI and Kotlin/JNI or Swift bindings off the UI thread, and the WASM worker on web. Keep KMP for shared mobile state. Do not wrap a second running SDK through UniFFI. Conformance-test identical event fixtures across adapters.

| SDK capability | Haydn decision and remaining work |
|---|---|
| Seed-derived root and independent devices | Freeze a Haydn-specific ASCII namespace and distinct deployment ID before beta. Validate the 24 words locally and supply the 64-byte BIP39 output. Put the Haydn label outside the mnemonic. Retire the proposed parallel ML-DSA/ML-KEM identity stack. The host must protect any retained seed separately. |
| Signed device statements | Serialize updates, persist consecutive revision and digest pins, reject forks and replay, fetch missing steps. On lost write acknowledgment reread before retry. Require current statements from independent authenticated sources. Compare two operators and stop on disagreement. Agreement cannot prove freshness. A bare shard read lacks a proof. Require a reviewed checkpoint and freshness policy before relying on public names or revocation. |
| [Private first contact](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/native-sdk.md#private-first-contact) | Use the SDK introduction inbox, exact receipts and replay controls. The documented relay sees both account and device addresses. Disclose this separately from ordinary delivery. Prototype opaque, capability-routed introduction slots only if the binding still authenticates both peers. |
| Fixed two-account DMs | Use `FixedAccounts::direct` and `send_once_checked` or the authorized native equivalent. Verify the complete encryption-era roster against both current account statements and exact join bindings. Permit cached verified owner membership for established DMs only while those checks succeed. A third account or stale authorization blocks Send. |
| Managed groups | Default to `sync_before_send=true`. Offline owners mean queued drafts. Trial asynchronous sends only by explicit group policy with a warning that a relay can hide a removal. Stop on any known withdrawal, missing key or expired account observation. Refresh and rekey after removal. Never silently relax strict mode. |
| Paged history, snapshot extension 8 | Default to **New messages only**. Offer **Share earlier messages** only from an eligible retained source. Show recipient device, actual era range and included attachment access. Journal exact grant sequence, recipient and bounds, recheck membership on each publication, transfer privately and commit import cursor with receipt and single-use ticket rotation. Block ranges containing excluded content. A grant cannot recover unretained messages. |

**Crash-safe send contract.** The SDK’s [recoverable sends](https://github.com/QuilibriumNetwork/coppice-client#recoverable-sends) solve cryptographic retries. Haydn must preserve the user's intent.

1. Under a serialized writer, persist immutable event bytes and a positive, strictly increasing `u64` per device/group before submitting. Protect the allocator and journal from restore. Never reset them. An edit gets a fresh sequence.
2. Use the checked path wherever an audience is bound. Never fall back to raw `send_once` to get past a rejection. On ambiguity inspect `send_operation_for(sequence, bytes)` or its binding equivalent, resume the same operation and preserve the original ciphertext. Fresh HTTP authorization proofs are separate.
3. Save the SDK message ID idempotently. Commit inbound rows with their SDK cursor. Keep upload, peer receipt and optional read status distinct. Retire only a fully resolved prefix before the 4,096-operation limit. Pause gracefully at capacity.
4. A prepared retry still targets the old audience. On revocation quarantine affected outbound work before any automatic flush. If selective suppression cannot be guaranteed, stop that endpoint and reconcile. Never promise cancellation after ciphertext commitment. Crash-test before and after each write, upload and acknowledgment.

### 4.2 Decide whether Dispatch can carry Coppice before promising scale

The [engine delivery contract](https://github.com/QuilibriumNetwork/coppice-client/blob/master/engine/docs/integration.md) includes immutable lookups, capabilities, dependencies, proofs and durable arrival ordering. RPCs can reach 8 MiB. The [Quilibrium wire spec](../../docs/private-chat-quil-client-spec.md) describes a time-ordered inbox with a **65,536-byte encoded** limit. Nodes authenticate the connection, but any peer can read a known filter. Splitting a large blob cannot supply the missing delivery guarantees.

**Run one local comparison first.** Drive the same two phones through a reference Coppice delivery service, then a Quilibrium adapter. Keep credential-free delivery separate from sealed owner RPC. Test late arrivals, missing setup records, a malicious old head, reordered replicas, exhausted inventory, one dead node, seven-day pruning and an eight-day return after multiple membership changes. Require the same authenticated transcript or an explicit recoverable gap. If the adapter cannot meet the contract, run replicated Coppice delivery with independent Quilibrium operators and use Dispatch for small encrypted wake or discovery hints. Keep paid parking and opt-in backup on Quilibrium. This fallback changes the mailbox decision and needs approval.

- **If Dispatch qualifies**, start with two distinct operators and addresses per chat, not one node plus our server. Use random nonzero 32-byte addresses with first byte ≤ `0x3f`. Rotate on membership change with bounded overlap. Bind routing updates to the authenticated chat. Pin node peer IDs. Reject oversize encoded messages before sending. Measure bundle sizes after padding.
- **Read by three-byte filter only**, match addresses locally and bound work before decryption. Keep an overlapping time window per node and deduplicate by encoded hash and authenticated logical ID. A late older timestamp can be missed forever by a simple high-water mark. Rescan bounded windows and reconcile against the authenticated stream.
- **Never skip a stuck millisecond.** Reads cap at 1,024 messages, 3 MiB or 16,384 scanned rows with no continuation flag. A full page at one timestamp may be impossible to exhaust. Try another replica or the authenticated repair service and surface a gap. Test this exact case. Keep Dispatch timestamps distinct from SDK cursors.
- **Reprice before launch.** The [research measurements](../../docs/private-chat-spikes.md#5-results) imply 1,217 × 50 × 2 × 7 = **851,900 bytes per daily sender** before overhead. At 100 × 256 MiB that is about **31,500 senders** at perfect balance. Padding each to 2 KiB lowers that to **18,700** before setup, retries, controls or headroom. Neither number is a forecast. Recheck 120 puts/2 MiB per peer and 4,096 puts/32 MiB per node per hour, including shared exit quotas. Benchmark 2, 6, 50, 128 and 150 devices. The documented local managed owner caps active bindings at 128. For 50 people, cap devices explicitly or defer larger groups.

### 4.3 Reduce the information available to each observer

| Observer and leak | First control | Next experiment and remaining risk |
|---|---|---|
| Node sees IP, authenticated peer, full write address, timing and size. A sparse filter can identify a chat. | Separate transport and account keys. Avoid stable sender IDs, account headers, analytics IDs and cookies on delivery. Keep author credentials inside authenticated encrypted content. Poll in shuffled batches independent of which chat is open. | Use independently operated, pinned blind ingress carrying end-to-node PQNoise. Ingress sees IP and destination, node sees mailbox. Collusion and timing still link them. This is a [sealed-sender design goal](https://signal.org/blog/sealed-sender/), not deniability or IP anonymity. |
| Parking operator sees every chat and fetch rhythm in the old design. | Remove unconditional mirroring. Have the sender or a designated independent replica schedule a day-6 check for unresolved deliveries. Use expiring, random per-object retrieval capabilities distributed privately in advance, separate write/read permissions and independently wrapped padded copies. Never index by live mailbox. | Batch writes with jitter through a separate ingress. Use scoped encrypted acknowledgments per intended device, or retain until a fixed deadline without reporting individual pickups. Never delete on first group acknowledgment. Timing and storage volume remain visible. |
| Wake relay and push provider can correlate sender, target list and wake time. | Offer **Faster alerts** or **Check when open**. Use rotating per-contact wake capabilities, generic payloads, rate limits, coalescing and delayed fetch batches. No sender, group, message ID or roster in push. | Split token registration from wake submission, relay separate requests over independent paths. APNs or another provider still observes destination and timing. Test delayed and dropped pushes. |
| Sia renter correlates upload and download. A direct peer learns IP. | Use random object names, separate single-purpose upload/read tickets, client-side encryption and size buckets. No plaintext filenames. Offer **Hide my IP from contacts** with relay-only media and TURN-only calls, no direct fallback. | Separate upload and retrieval proxies, batch small objects, expire cache and tickets together. Renter sees object reuse. Test SDK attachment storage against direct, operator and Sia paths before promising compatibility. |
| Directory, backup writer and quota issuer correlate identity, lookups and activity. | Keep contact graphs and rosters private. Avoid public per-change fingerprints. Request current account heads in batches through separate ingress. Use opaque backup slots, coarse schedules and no shared service ID. | Prototype blind-signed single-use allowances for parking, push and name registration following [Privacy Pass](https://www.rfc-editor.org/rfc/rfc9576.html). Separate issuance and redemption by operator and time, scope keys by service and epoch, retain spent-token hashes until expiry. Names remain public and tokens alone cannot stop mass enrollment. |

**Parking must have a custodian.** An offline sender cannot start a day-6 job. Require a durable scheduling acknowledgment from a replica at send time, with the necessary encrypted dependencies and prearranged retrieval route. If unavailable, show **“Delivery after [date] isn’t protected yet”** and retry. Propose a 30-day total limit for ordinary parked text. Skip timed content, enforce the deadline on read and test paid-data deletion separately. A parked message cannot revive an expired file or missing decryption key.

**Measure cover before enabling it.** Compare direct polling against fixed foreground windows with randomized order and jitter, then add one persistent plausible decoy filter on a second operator per real batch. Use approved test traffic only. Randomly select among bounded outer padding buckets, preserving the SDK bytes and wire caps. Fresh empty decoys are easy to subtract. Compare observer success at matching senders to readers, p95 delay, bytes/day, battery and node queue depth against baseline. Disable ineffective cover. A light client cannot assume native onion access. [Spec §6](../../docs/private-chat-quil-client-spec.md#6-onion-relays-brief) requires advertised routing capability and limits payloads to 60,000 bytes. Test replies as well as requests. In protected routing mode, failure queues work and never silently falls back to direct.

**Abuse and logging rules.** For the token pilot, compare small fixed batches earned by an existing invitation with a limited anonymous starter allowance. Measure the cost of mass enrollment and rejection rates on older phones. Do not require hardware attestation or expensive puzzles to receive a private invitation. Keep quotas independent across services. Disable request-body, token, IP and path logs at proxies as well as origins. Retain only coarse aggregate error counts. Verify this with synthetic identifiers across logs, crash reports and backups.

### 4.4 Close the endpoint and web gaps

**Locked means locked.** Default to generic alerts, no sender, body, avatar, inline reply or spoken preview. Blur app-switcher snapshots. Offer locked chats with separate authentication and no search, badge or wearable disclosure. Use Android [FLAG_SECURE](https://developer.android.com/security/fraud-prevention/activities) by default for recovery, verification secrets and locked chats, with optional wider protection. Request no personalized keyboard learning and disable suggestions on secrets. Keyboards may ignore hints. On iOS obscure sensitive views during capture where supported. No cross-platform screenshot guarantee. Provide **Lock now** with an accessible button. Defer duress wipe until abuse and accidental-loss review. Local deletion cannot erase remote copies.

**Background delivery.** [Android periodic work](https://developer.android.com/reference/androidx/work/PeriodicWorkRequest) has a 15-minute minimum and can slip. Treat it as catch-up. Offer UnifiedPush and a manual check. [Apple background pushes](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app) may be throttled. A [notification service extension](https://developer.apple.com/documentation/usernotifications/unnotificationserviceextension) needs a mutable alert. The SDK’s unlocked-only keys rule out relying on locked-screen decryption. Use a generic alert, then fetch when unlocked under one writer. Never weaken the key policy for a preview.

**Purge test.** The SDK persists a canonical local message even with archive retention disabled. Verify supported removal from SDK storage, application rows, WAL, search, quotes, notifications, media caches, replicas under our control and export jobs. Exercise expiry during sleep, clock rollback, restore and delayed replies. Keep only minimal replay tombstones. If the SDK cannot purge, label the action **Hide here**, block claims of secure deletion and defer disappearing messages. Dispatch has no delete and a recipient can save a copy.

**Browser release gates**

1. The documented account-create flow takes a seed. Prove a fresh browser-generated credential can receive phone-side root authorization, reopen and send without seed material ever entering JavaScript, WASM or the pairing channel. Request upstream support if necessary. Keep linking closed on failure. After admission the browser must work with the phone off, subject to normal membership checks.
2. Start with Chromium. Node qualification covers a test runtime. Qualify Firefox and Safari separately. Use the SDK worker, OPFS and one writer across tabs. Prevent plaintext fan-out on same-origin BroadcastChannel, isolate the origin, use credential-free delivery and forbid redirects. Test eviction, leader death and profile restore. Non-exportable WebCrypto keys are usable by hostile same-origin code. Whole-profile rollback may go undetected. Require an independent freshness witness for send state or block unsupported restores and re-enroll.
3. Produce reproducible assets, a signed versioned manifest covering HTML, scripts, worker, WASM and service worker, restrictive CSP, [SRI](https://developer.mozilla.org/en-US/docs/Web/Security/Defenses/Subresource_Integrity) and independent rebuilds. Pin content hashes for QStorage mirrors. A compromised HTML response can replace its own checks. Pilot a separately distributed verifier extension that validates a bundled or fetched release **before execution** against independent keys and a minimum version. Block tampered or rolled-back builds in verified mode. Disclose ordinary web-host trust on the phone during linking.

**Native storage is also fallible.** The [Android provider](https://github.com/QuilibriumNetwork/coppice-client#android-storage) cannot detect a joint rollback of its files and database. Exclude all live stores from backup and device transfer, test loss of screen lock and process death on real devices, and fail closed on missing keys. To claim rollback protection, prove an independent witness can detect restored sender state before encryption. Crash recovery alone cannot establish that guarantee. See the [upstream verification scope](https://github.com/QuilibriumNetwork/coppice-client/blob/master/docs/verification.md).

**Review before public use.** The [pinned research engine](https://github.com/QuilibriumNetwork/coppice-client/blob/master/engine/README.md#exact-cryptographic-suite) uses NTRU-HPS-2048-677 and Falcon-padded-512 without a classical hybrid. It describes no complete composition audit. Maintain an SBOM, engine-origin checks, notices and signed downgrade-resistant updates. Commission independent review of protocol composition, first contact, membership forks, retry and rollback, mobile storage, WASM timing, history and delivery metadata. Publish scope, fixes and retest. Ask upstream for a versioned, independently reviewed hybrid suite with authenticated negotiation and migration vectors. Do not invent a combiner or substitute MLS. Keep Quorum as architectural context only, copy no Quorum code and exclude Klearu entirely.

## 5. Action roadmap and exact plan changes

### Delivery order

Effort is relative to an integrated SDK. **S** is a bounded change, **M** crosses a few components, **L** requires protocol, infrastructure or platform qualification. MVP means an Android pilot. Keep the existing public-release goals separate from pilot acceptance.

| Priority | Ship or prove | Impact / effort | Exit evidence |
|---|---|---|---|
| P0 · prerequisites | Pin SDK and namespace, implement one checked DM, compare delivery paths, validate device storage, owner and withdrawal behavior. | Critical / L | Two phones, crash matrix, one failed operator, day-eight recovery. No duplicate display or new ciphertext to a known revoked device. |
| **Ship in MVP** | Invitation-first setup, progressive card, quiet request inbox, QR and accessible verification, device list, honest delivery states, generic alerts, local lock. | High / S–M each | At least 9 of 10 first-time pairs exchange replies unassisted within two minutes after install with both online. Repeat with assistive technology. |
| **Ship in MVP** | Text DMs, small group pilot, replies and reactions, encrypted search, offline queue, owner-wait and explicit replacement flow. | High / M each | Complete send, search, block, restore and replacement at 200% text and with TalkBack. Test 100 crash/retry cycles per boundary. Zero silent recipient changes. |
| **v1.1 differentiators** | Prioritize voice notes and media before calls. Add tested timers, edits, optional encrypted recovery, locators, scoped history grants, opt-in names and accessible browser linking. Follow with SwiftUI qualification. | High / M–L | No expired content after restore. Browser works after phone powers off. VoiceOver and keyboard-only completion. Prove group device cap before advertising ~50 people. |
| **v2 hardening** | Independent ingress and onion trials, measured cover, blind allowances, guardians, verified web mode, reviewed hybrid migration if available. | High for exposed users / L | Publish correlation and battery results, test failed routes and dishonest issuers, rehearse guardian loss and reject altered web builds. |
| **Before any public release** | Independent audit and remediation, accessibility review with paid participants, funding and outage drill. | Critical / L | Disable Haydn-operated services. Publish which of existing chat, new contact, alerts, revocation, parking and restore survive. Drop independence claims for failures. |

Collect timings from consented usability sessions and synthetic local fixtures. Report failures by platform and access method. Never add a production contact graph or message analytics to measure adoption.

### Proposed edits against the supplied November files

Line ranges refer to the current files, before editing. Preserve dated decisions and historical measurements. Add dated superseding decisions wherever approval changes scope.

| [private-chat-plan.md](../../docs/private-chat-plan.md) | Replacement or insertion |
|---|---|
| §§1–3, L14–31, 39–52 | Split Android pilot from public scope. Keep 24 words as a recovery format. Replace public group fingerprints with private roster proofs. Replace “sees only sealed blobs” with the observer table in §4.3. |
| §§4–5, L56–64 | Replace custom root derivation, per-recipient delivery and immediate parking with SDK identity, per-conversation routing, independent replicas and scheduled day-6 custody. Separate acknowledgment from delivery. |
| §5.1, L66–96 | Replace pending SDK, desktop-only, MLS fallback and generic owner assumptions with §4.1. Ask upstream about seed-free authorization, purge, succession, transport conformance, audit and hybrid migration. |
| §§6–9, L100–102, 125–129, 145–149 | Add relay-only media and TURN privacy setting, encrypted previews and SDK attachment adapter test. Remove MLS/OpenMLS from the active stack. |
| §§10–12, L153–179 | Replace 0.5 KB and 70k assumptions with §4.2 scenarios. Reprice replicas, padding, cover, owner hosting and repair. Remove Session/Briar equivalence. |
| §§13–15, L181–207 | Remove Tauri and MLS phase references. Close separate chat identity and Haydn working name. Ask about cursor continuation, retention, authenticated reads and originator eligibility. |

| [private-chat-design.md](../../docs/private-chat-design.md) | Replacement or insertion |
|---|---|
| Status and §2, L5, 13–24 | Preserve the three identity levels. Replace custom certificates and public request mailbox with SDK root statements, local pins, private offers and the recovery table. |
| §§3–3.1, L28–32, 44–45 | Separate invitation, consent and verification. Make public names optional and exact-match. Add offer exhaustion, request budgets and accessible alternatives. |
| §4, L47–56 | Replace automatic admission and invisible successor with §2’s per-chat state table. Add device cap, strict group default and owner-loss consent. Require proof of handover support before offering it. |
| §§5–6, L60–74 | Resolve the one/two-node contradiction. Add custody deadline, gap repair and encrypted event rules. Replace default archive with explicit backup and grant policies. Separate SDK retention from device storage. |
| §§7–8, L78–114 | Add commands for reserve invite, resume enrollment, check audience, grant range, lock, search and expire. Persist immutable drafts, operation receipts, per-device admissions, grants, expiry tombstones and separate SDK/node cursors. |
| §§9–12, L118–140, 146–166 | Add observer, retention and failure columns for each service. Correct web-host, key-change and removal guarantees. Date Quorum observations and retire obsolete account algorithm choices. |

| [private-chat-clients-plan.md](../../docs/private-chat-clients-plan.md) | Replacement or insertion |
|---|---|
| §§1–3, L13–23, 35–56 | Record SDK availability, phone-required pairing and independent use afterward. Replace MLS diagram and duplicate crypto bindings with Haydn core plus official platform adapters. |
| §4, L63–70 | Add §3 acceptance criteria. Qualify Android API 28+ real Keystore, lock changes, reinstall and joint file rollback. On iOS test protected sidecars, extension deferral and single-writer access. |
| §5, L78–101 | Replace bulk contacts/history transfer with selected chats, seed-free pairing, independent admissions and explicit grants. Add verified-build gates, browser support matrix, eviction and bridge privacy disclosure. |
| §§6–7.1, L116–142 | Replace research-only spike and dummy crypto milestone with SDK conformance, local recovery and real-device accessibility tests. Keep dummy payloads for isolated transport fixtures. |
| §§8–10, L171–187 | Replace negligible bridge cost and pending WASM questions with measured traffic, web rollback, seed-free authorization and owner-availability risks. |

**Companion updates.** In [START-HERE](../../docs/START-HERE.md), replace the waiting status and stale launch questions. In [spikes](../../docs/private-chat-spikes.md) §§2–5, move package D before UI work, append SDK reruns and preserve tests 8/8b as research baselines. A missing November probe today cannot identify when it expired. Use a controlled retention test. In the [wire spec](../../docs/private-chat-quil-client-spec.md) §§3.5, 3.8, 4.4, 6 and 8, distinguish derived paging advice from guaranteed completeness, record the equal-timestamp failure and revalidate against deployed versions. Keep public-network tests subject to explicit approval.

### Why someone switches

**From Signal or WhatsApp**, invite a friend without registering a number or uploading contacts, then keep talking by text or voice. **From Threema**, bring a whole circle in without an entry fee. **From SimpleX or Session**, choose easier rediscovery and device recovery with the identity and routing trade-offs visible. **From Quorum**, keep a small private circle together even when the founder loses a phone, with everyone choosing who joins the replacement.

### Executive summary

Approve the invitation-first Android pilot, separate account recovery from history, and make accessibility a release gate. Prove checked delivery through crashes, revocation and eight days offline before scaling. Keep the seed off the web and stop sending every message to a company parking service. The strongest reason to choose Haydn is a private conversation ordinary people can start, understand and safely continue.
