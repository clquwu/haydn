# Private chat app: detailed design

Written 2026-11-20. Companion to `private-chat-plan.md` (network, costs, operators), `private-chat-clients-plan.md` (apps), `private-chat-spikes.md` (setup, tests, work breakdown) and `private-chat-quil-client-spec.md` (Quilibrium mailbox protocol).

**Status of this document**: sections 2–4 and 6–10 are our own layer and can be built before encryption exists. Everything that touches conversations' cryptography (section 5 and parts of 4) is **provisional until Quilibrium's Coppice SDK ships**: the user decided on 2026-11-20 to wait for it, and its research code (`coppice-research`, commit 16d7e25) is the only reference today. "Proposed" marks choices not yet confirmed by the user.

## 1. Fixed decisions this design follows

Quilibrium used as much as possible; no payments in the app; no files on Quilibrium; chat has its own 24 words; Android first, then a browser-only PC web app that works without the phone, then iPhone; groups up to ~50 people; people found by name, link or QR code; encryption by the Coppice SDK; mailboxes on Quilibrium nodes; files direct, by operator relay, or through Sia; calls peer to peer.

## 2. Identities

Three levels, because Coppice identities are per device and per conversation and cannot be restored from backup.

| Level | What it is | Where it comes from | Lost phone |
|---|---|---|---|
| **Account** | The person. A signing key and an encryption key, plus keys for backups | Derived from the chat app's 24 words | Regenerated from the 24 words (or by guardians, later) |
| **Device** | One phone or browser. Its own signing key | Random, created on the device, never leaves it | Gone; removed from the account's device list |
| **Conversation member** | A device inside one conversation | Created by Coppice per conversation | Gone; the new device joins each conversation again |

- **24 words** (proposed: BIP39 word list, 256 bits, with a chat-specific prefix so they can never be mistaken for a wallet's words). From them the core derives: the account signing key (proposed: ML-DSA, whose key generation is defined from a seed; optionally paired with Ed25519), the account encryption key for first contact (proposed: ML-KEM paired with X25519), the backup key, and the contact-request mailbox address.
- **Device certificate**: the account key signs "this device key belongs to this account" with a label, a creation date and an expiry. Only a phone holds the account key; a linked browser gets a certificate from the phone and cannot certify other devices.
- **Account record** on Quilibrium (public data in our space, signed by the account key, version-numbered so an old copy cannot replace a new one): account public keys, optional name, contact-request mailbox and node hints, and a fingerprint of the current device list. Our service performs the paid write but cannot forge the record.
- The account key is used rarely (linking, recovery, publishing the record) and is kept wrapped by the phone's secure hardware.

## 3. Finding and verifying people

- **Contact card** (link or QR): account public keys, name, contact-request mailbox and node hints. Scanning a QR in person marks the contact verified.
- **By name**: resolve the name to an account record, then send a contact request. Names: see section 3.1.
- **Contact request**: a small message sealed to the recipient's account encryption key, dropped in their contact-request mailbox. Nothing appears in the recipient's chat list until they accept. Declining or blocking is silent.
- **Verification**: a short safety code (from both accounts' public keys) to compare in person or by call; the app warns if a contact's account key ever changes.
- **Spam** (no payments, no phone numbers): contact requests are limited by the nodes' own quotas (120 messages per sender identity per hour per node), by a per-install daily allowance on our services, and by a user setting "only people who have my link or code".

### 3.1 Names

Findings on Quilibrium's name service (QNS, read 2026-11-20 from its public SDK and Quorum's client code):
- Names (`name.q`) are kept by **a server run by Quilibrium Inc** (`names.quilibrium.com`); the code shows no node or network call. Whether the server mirrors names onto the network is not known.
- **Resolving is free and needs no account** (`GET /resolve/{name}`, batches of 100, reverse lookup); the SDK (`quilibrium-names-sdk`, Rust, MIT) only reads. A name resolves to an address and, if its owner made it public, a 57-byte Ed448 key.
- **Registering costs money**, paid on Ethereum-family chains in USDC or wrapped QUIL through a wallet signature; names do not expire and can be resold. Prices were not found. No partner or bulk registration route appears.

Consequences: QNS cannot be our default (it needs a payment and a crypto wallet, against "no payments in the app", and it is one company's server, not the network).

**Proposed**:
1. **Our own free names** as data in our Quilibrium space: name → account public key, first come first served, each entry signed by the account and written by our record writer; apps pin the key at first contact, so a later change of a name's owner is flagged. Rules: lowercase letters, digits, `-`, `_`; 3–32 characters; reserved words blocked; one name per account; rate-limited per install.
2. **Optional: show an existing `.q` name.** A user who already owns one proves it by signing their chat account key with the name's Ed448 key; the app verifies through the free resolve call and shows `name.q` with a badge. Depends on Quilibrium Inc's server only for those who opt in.

## 4. Conversations (provisional: depends on the Coppice SDK)

- **Members are devices.** A conversation between Alice and Bob contains all of Alice's and Bob's devices. A 50-person group with phones and browsers can reach ~150 devices, above Coppice's default capacity of 128 (it can be raised).
- **Owner**: Coppice gives every conversation one owner device that approves membership changes. Proposed rule: the creator's phone is the owner; 1-to-1 conversations are owned by the phone that started them.
- **Automatic approval rule** (our `ApprovalPolicy`): the owner admits a device if it carries a valid certificate from an account that is a member of the conversation, and removes devices that are no longer on that account's device list. People are added or removed only by the owner's user (group admin).
- **Linking a browser or a second device**: the new device gets its certificate from the phone, then joins each conversation as that conversation's owner comes online. The app shows progress ("available in 12 of 15 conversations"). History arrives through Coppice's history handover from one of the user's own devices.
- **Lost phone**: restore the account from the 24 words on the new phone, publish a new device list without the lost device, rejoin conversations as above; history comes from our backup (section 6).
- **Lost owner device**: Coppice cannot recover the conversation. Proposed: the app creates a successor conversation with the same people and shows it as the same chat.
- **Planned phone change**: the old phone hands ownership over while it still works (Coppice supports a handover authorized by the current owner).
- Questions sent to Quilibrium about account recovery and owner loss: `private-chat-plan.md` section 5.1.

## 5. Delivery (provisional)

- **One shared mailbox per conversation** (Coppice's model: every member polls the same mailbox), on **2 Quilibrium nodes** chosen by the owner and written in the conversation's settings; they can be changed if a node disappears. One put reaches everyone, instead of one copy per recipient.
- **Polling**: each device keeps one connection per node and asks for its conversations' mailboxes: often for active chats, rarely for idle ones. A wake-up push makes the device check immediately.
- **Wake-up**: each device registers an opaque token with our wake-up relay; members share these tokens inside the conversation; a sender's app asks the relay to wake the tokens of the other devices. The relay sees tokens and timing, never who or what.
- **Records larger than 64 KiB** (Coppice produces directory updates, key inventories, approval frames up to 8 MiB and 256 KiB attachment chunks): attachments go to Sia or direct transfer; control records are split into parts across mailbox messages or go to an operator-run Coppice relay. Records that must outlive 7 days (key inventories for devices that are away) are refreshed by any online member or parked on Quilibrium. To measure in test 8 and settle with the SDK.
- **Measured 2026-11-21 with the Coppice research code** (`private-chat-spikes.md` section 5, test 8): a 100-byte text is a 1,217-byte record; every record except attachments fits a mailbox message for small groups; creating a group or changing its members produces ~130 tiny records (to be bundled, because of the 120-puts-per-hour quota); providing devices with receiving keys costs 135 KB for 2 devices, 5.7 MB for 50 and 22 MB for 128; keeping history for handover quadruples the storage per message. Consequence: live messages in node mailboxes, but setup records, history copies and attachments elsewhere (operator-run Coppice relays or Sia), and history for a new device from our own backup rather than Coppice's handover unless the SDK changes these costs.
- **Coppice settings to use** (measured 2026-11-21, `private-chat-spikes.md` test 8b; proposed): directory capacity sized to the conversation instead of the default 128 (8 for a 1-to-1 chat: creation drops from 47 KB in 133 records to about 10–16 KB in 9–15 records; it can grow later but never shrink); 2 prepared receiving keys per device for small conversations (setup for 2 devices 60 KB instead of 145 KB); history off. Per-message size cannot be tuned (1,217 bytes for a short text).
- **Fewer mailbox bytes per message** (proposed): store each live message on **one** node and count the parking service's sealed copy as the second copy, instead of two node copies; and pack a person's quick successive messages into one record. Together with the settings above this roughly doubles the number of users today's node mailboxes can carry (to about 60,000 daily users at ~100 nodes).
- **Parking** for messages not picked up within 7 days, as in `private-chat-plan.md` section 5.
- **Ordering**: delivery order is not guaranteed; the core orders messages for display and removes duplicates by message id.

## 6. History and backup

- The core keeps the plaintext message store on the device, encrypted at rest.
- **Backup** (on by default, can be switched off): daily encrypted differences of text history and the contact list, encrypted with the backup key from the 24 words, written to Quilibrium through our backup service. Media is not backed up.
- Trade-off to tell users plainly: a backup lets someone with the 24 words read past messages, which forward secrecy would otherwise prevent.

## 7. The core's interface (same on Android, iPhone and web)

All calls are asynchronous; one worker owns the database; the 24 words cross the boundary only when an account is created or restored.

| Commands | |
|---|---|
| Account | create account, restore from words, show words, set name, register wake-up token |
| Contacts | make my contact card, add contact from card or name, accept or decline a request, block, verify with safety code |
| Conversations | create (1-to-1 or group), rename, add or remove people, leave, hand over ownership |
| Messages | send text, mark read, delete locally, send file, fetch file, cancel transfer |
| Devices | start linking (show code), approve a link (phone), unlink, list devices |
| Sync | check now, back up now, restore backup |
| Calls | start, accept, decline, end (signalling only; media stays in the platform layer) |

| Events | |
|---|---|
| Lists changed | conversations, messages of a conversation, contacts, devices |
| Status | message sent / delivered / read, transfer progress, linking progress per conversation |
| Requests | contact request, link request, incoming call |
| Attention | node unreachable, mailbox nearly full, owner offline for a pending change, keys running low, backup failed |

Screens read pages of data (conversations, messages before a point, one contact) through query calls and refresh when a "changed" event arrives.

## 8. Data on the device

| Table | Holds |
|---|---|
| `account` | Public keys, name, record version, wrapped secrets |
| `devices` | This account's devices and certificates |
| `contacts` | Other accounts: keys, name, verified flag, blocked flag |
| `conversations` | Id, kind, title, owner device, mailbox nodes, last activity |
| `members` | Accounts and devices per conversation |
| `messages` | Id, conversation, sender, time, body, status |
| `attachments` | File references, keys, transfer state |
| `outbox` | Records waiting to be delivered, with retry state |
| `cursors` | Last position read per mailbox and node |
| `settings` | Preferences, wake-up tokens, node list |

Coppice keeps its own protected state (its store and rollback witness) separately; backups never include it.

## 9. Our small services

No user accounts on any of them. Abuse is limited by anonymous per-install tokens (the same blind-signed tokens used for relay receipts); how an install earns its daily tokens without identifying the user (device attestation or a small proof of work) is an open choice.

| Service | Does | Sees |
|---|---|---|
| Web bridge | Forwards a browser's encrypted stream to a Quilibrium node | Browser address, node address, ciphertext |
| Wake-up relay | Sends content-free pushes to a list of opaque tokens (Apple, Android, web push) | Tokens and timing |
| Parking | Holds sealed messages until acknowledged; writes the unacknowledged ones to Quilibrium on day 6 | Mailbox addresses, sealed blobs, timing |
| Backup writer | Writes users' encrypted backup differences to Quilibrium | Encrypted blobs per account id |
| Record writer | Writes signed account records (and names) to Quilibrium | Public records |
| Release fingerprints | Publishes each web release's fingerprint on Quilibrium | Public data |
| Later: Sia renter, relay directory and payouts, our backup relay | See `private-chat-plan.md` | |

## 10. Who can do what against a user

| Party | Can see or do | Cannot |
|---|---|---|
| Mailbox node operator | Addresses of devices that connect directly, mailbox addresses, sizes and timing; can drop messages | Read messages, know names, forge messages |
| Bridge or relay operator | Addresses and timing of what passes through it | Read or change content |
| Us (services) | Tokens, sealed blobs, timing; could refuse service; could ship altered web code (see the clients plan) | Read messages, recover accounts, change a contact's key unnoticed |
| Someone with the 24 words | Restore the account, read backed-up history, link devices | Read other devices' unbacked messages |
| Someone with an unlocked phone | Everything on that phone | — |
| A removed group member | Old messages they already had | New messages after removal |
| An observer of both ends of the network | Link who talks to whom by timing | Read content |

## 11. How Quorum is built (read 2026-11-20, for reference)

Quorum is Quilibrium Inc's messenger. From its public repositories (desktop AGPL-3.0, mobile GPL-3.0, shared code and the channels SDK MIT; read for architecture only, no code may be copied into ours from the first two):

- **Delivery goes through a server run by Quilibrium Inc** (`api.quorummessenger.com`, HTTPS and WebSocket): mailboxes per address, a log per group, account registration, settings sync, a directory. A search of the desktop, mobile and shared code found no call to a Quilibrium node, the node's mailbox service or libp2p (the search covered host names and a few keywords, so an unseen path is possible).
- Push on mobile goes through that same server and Expo's push service; the app then fetches and decrypts.
- Encryption today: Double Ratchet for 1-to-1 and Triple Ratchet for groups, on Ed448/X448 (not post-quantum). No mention of Coppice in the repositories.
- Accounts: an Ed448 key per user, a key set per device, stored in the browser's database and wrapped with a passkey; a key-file backup.
- No 1-to-1 or group calls. Images travel inside messages (limits of 2–25 MB before compression).
- Stacks: React + Electron on desktop (a web version at `app.quorummessenger.com`), React Native + Expo on mobile with a Rust crypto module.

What it means for us:
1. **Mailboxes on Quilibrium nodes are, as far as we can see, used by no shipping app.** Our design would be the first to rely on them, so tests 1 and 2 in `private-chat-spikes.md` matter even more, and Quilibrium's own choice of a central relay is a warning about their readiness.
2. Our difference from Quorum would be real: no company server carrying messages, calls, file delivery, and post-quantum encryption as soon as Coppice ships (which Quorum will presumably adopt too).
3. Reusable under MIT if useful: the names SDK. Not to rely on: any `quorummessenger.com` or `names.quilibrium.com` service as a required part.

Quilibrium mailbox protocol: `private-chat-quil-client-spec.md`.

## 12. Open choices (proposed answers in brackets)

1. Signature and encryption algorithms of the account layer [ML-DSA + Ed25519; ML-KEM + X25519].
2. Licence: **decided 2026-11-21: AGPL-3.0** for apps and services (copyright kept by us so store releases are ours to license; Coppice is MIT or Apache-2.0).
3. How installs earn anonymous daily tokens [to study].
4. Names [our own free list on Quilibrium, plus optional display of an owned `.q` name; section 3.1].
5. Owner rule for 1-to-1 conversations and what happens on owner loss [as in section 4, pending the SDK].
6. App name and repository name. Candidates suggested 2026-11-21 (none checked yet against trademarks, app stores or domains):
   - **Aparté** (written Aparte): in French, a private aside between two people.
   - **Sotto**: from *sotto voce*, in a low voice.
   - **Pli**: French for a sealed letter ("sous pli").
   - **Coterie**: a small, close circle of people; fits groups of up to ~50.
   - **Bosquet** / **Thicket**: a small dense grove, a nod to Coppice (a coppice is a managed grove).
   The repository would take the same name in lowercase.
   - **Haydn** (the user's own suggestion, checked 2026-11-21): no messenger, crypto or AI product found under that name; one small business app "Haydn Services" on both app stores (under 1,000 Android installs) and music apps about the composer. Domains: `haydn.chat`, `haydnapp.com`, `haydnchat.com`, `haydn.social`, `haydn.one`, `haydn.xyz` unregistered; `haydn.com` parked for sale, `haydn.app` and `haydn.dev` taken. GitHub: `haydn` and `haydnapp` taken, `haydn-app` and `haydn-chat` free; the `haydn` package names on crates.io and npm are taken. Trademarks only partly checked: a US mark "HAYDN HAYZ" (classes 9 and 41) and a 2021 US filing "HAYDN" of unknown status; the EU and French registers were not searched. Downsides: often misspelt "Hayden" (and Hayden AI is a known company), and searches return the composer.
