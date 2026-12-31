# Haydn — Start Here (Fresh Conversation Entry Point)

**Updated:** 2026-12-28 · **Licence:** AGPL-3.0 (apps & services); `QuilibriumNetwork/coppice-client` is dual MIT / Apache-2.0.

Read [AGENTS.md](../AGENTS.md) for the rules, then this file. [HAYDN-UNIFIED-PLAN.md](HAYDN-UNIFIED-PLAN.md) has the background.

**Two repositories:** this one holds the apps. The servers and their Rust code (`core/haydn-core`, `core/haydn-quil-client`, `services/`) are in `haydn-nodes`, expected next to this folder.

## Current Project State

| Workstream | Status | Location |
|---|---|---|
| **Master Plan & Beta Roadmap** | **Unified & locked** (incorporates `coppice-client` release + Codex ease-of-use/accessibility/privacy review) | [docs/HAYDN-UNIFIED-PLAN.md](HAYDN-UNIFIED-PLAN.md) · [docs/plan-stepup-codex.md](plan-stepup-codex.md) |
| **Coppice PQ E2EE SDK** | **Our own version, pinned & verified**: upstream `d26be6f` plus our open pull requests, in `core/vendor/coppice-client` (392/392 `engine-origin.json` hashes verified; `arm64-v8a` + `x86_64` `libcoppice_mobile.so` & `libcoppice_mobile_jni.so` built with NDK API 28 + 16 KiB ELF alignment) | [core/COPPICE-PIN.md](../core/COPPICE-PIN.md) · `core/vendor/coppice-client` |
| **Android UI Design System** | **Locked & compiling** (`Material 3 Expressive 1.5.0`, Lumen base + Android 12+ Dynamic Phone Color + Koto `Unread`/`Earlier` grouping + `HorizontalFloatingToolbar` + floating pill composer with Voice Note & reactions, WCAG AA + Paparazzi tested) | `mobile/designSystem/src/main/java/chat/haydn/ui/haydn/` · renders in `docs/design/` |
| **KMP Shared Engine (`mobile/shared`)** | **Built & tested (M1/Beta Android)** — BIP39 24-word seed, `AndroidHaydnBetaController` single-writer Coppice JNI (`CoppiceAccount`/`Owner`/`Bootstrap`/`Endpoint`), multi-operator `HttpRelayClient`, `AndroidEncryptedStateStore` (`noBackupFilesDir`), `AndroidVoiceRecorder` (tap-to-record/pause/review), `SafetyCode` | `mobile/shared/` · `mobile/androidApp/` · [docs/BETA-QUICKSTART.md](BETA-QUICKSTART.md) |
| **Rust Core (`core/haydn-core`)** | **P0.2, P0.3, P0.4 PASS** — 108/108 crash-retry DM cycles (0 dupes, 0 revoked sends), Dispatch vs. Replicated Coppice Relay conformance decided, upstream purge & seed-free browser gates verified | haydn-nodes: `core/haydn-core/` · `docs/P0-CONFORMANCE-REPORT.md` |
| **Beta Relay (`services/haydn-relay`)** | **Built & E2E HTTP PQ tested** — SQLite-backed Coppice `ReplicaServer`, Falcon `AccountStatement` registry, single-use zero-preview-consumption invite landing `/i/{token}`, sealed owner RPC bridge, 7-day encrypted media blobs | haydn-nodes: `services/haydn-relay/` |
| **Browser (`web/`)** | **Built**: shows the chats of a linked phone, which stays the only one that can read and send. Hidden in the first version of the app (`-Phaydn.linkedBrowser=true` shows it), until it had a security review of its own | `web/` |

## Where things stand (December 2026)

The Android app, the linked browser, private chats and groups, calls, Spaces, message backup, the servers with their own backups, and updates from our own servers are built. The technical gates P0.0 to P0.4 of the plan are passed.

Before the launch:

1. Finish the review rounds (security, privacy, performance, architecture) until one finds nothing serious.
2. Make the keys: the release key and the Android key with [mobile/release/README.md](../mobile/release/README.md), and the three keys for the list of servers. The first server release already needs them.
3. Two servers run since 27 December 2026, one in Austria and one in Germany, with [our own version of the Coppice SDK](../core/COPPICE-PIN.md) in the app. Left: make the first server release, bring both to it, and run the tests that need real servers and phones: [UNTESTED.md](UNTESTED.md).
   Each of the three servers belongs on a domain of its own, best at different registrars, all with automatic renewal. Then one lost domain takes away one server, and everybody goes on with the other two. (Today both servers have names under `haydn.chat`.) `haydn.chat` is for the website and the first server: the website on the name itself, the server on names under it, such as `relay.haydn.chat` and `spaces.haydn.chat`. A server's address is part of every chat and invite, so it can never change, and the website has to be able to move without it. The spare address for updates and the list of servers (`SERVERS` in the release settings) is `haydnchat.org`, at another registrar. Since 28 December 2026 it is a second name of our IONOS server instead of a machine of its own. So it helps when the name `haydn.chat` is lost, not when IONOS is down too. The files there are signed, so the name can move to any other server by changing its A record.
4. Find an independent operator for a server. As planned, it only passes requests on, so it needs much traffic and little disk (STORAGE-AND-COSTS.md of haydn-nodes has the numbers). With chats over Quilibrium, two servers are enough to launch, so neither this nor the third server has to wait for it. Until then the same people run all servers and could match IP addresses with accounts, as [PRIVACY](PRIVACY.md) says.
5. Say in the app and on the website that Haydn is a beta and that no outside expert has checked its encryption yet. The independent audit comes after the first release (decided on 28 December 2026).
6. Make the signed list of servers and the first release of the app: [mobile/release/README.md](../mobile/release/README.md).
7. The page `https://haydn.chat` is online since 28 December 2026, on Cloudflare Pages, and says that the app comes soon. The names of our servers are "DNS only" there, so no app traffic goes through Cloudflare, and its visitor statistics stay off. **The host must never get the secret part of an invite.** So the app's links start with `haydn://`, and if they ever become web links, everything about the invite has to come after the `#`. No page may read that part and send it anywhere. Every invite and shared text of the app sends people there. With the first release it gets a button to `https://relay.haydn.chat/download/`, with the same page on the other servers as spares. Don't copy the app itself there, or people get an old version. It also has to say how people reach us, as in the [README](../README.md#bugs-questions-and-security-problems): GitHub issues for bugs, the Haydn Space for questions, and GitHub's private form for security problems and for something illegal in a Space, because the app has no button for that. **There is no email address.** Say there too that issues are public. `OPERATOR_CONTACT` on our servers is `https://github.com/clquwu/haydn/issues`. Once the Haydn Space exists, its link goes into the README, the privacy notice, `.github/ISSUE_TEMPLATE/config.yml`, `AboutRow.kt` and the website.
8. Practise once to get a lost server back on another machine, with "The machine is gone" in `docs/WHEN-SOMETHING-BREAKS.md` of `haydn-nodes`.
9. Register with Google's [Android developer verification](https://developer.android.com/developer-verification) (an ID check, $25, the package name and the signing key). It doesn't stop installs from outside a store yet. Google plans to apply it to certified phones everywhere in 2027.
10. Open: let a lawyer look at [PRIVACY](PRIVACY.md), above all at the server in New York, which sees IP addresses and passes requests on, and at what we agree with whoever runs it. Decided on 28 December 2026: not now, but it stays on this list.

Final steps (28 December 2026). They start once the new groups, large files, smaller photos and videos, the choice of servers, noticing lost messages and automatic storage are merged:

- **No old versions yet.** Haydn was never released, so code that only exists for older apps and servers goes away. From the first release on, older versions have to keep working. What future updates need stays: version numbers, database upgrades, and ignoring what isn't known yet.
- [ ] **Architecture:** is the way things are done right, above all for privacy, and is there a better one? For each flow: who learns what, what can be linked, what goes wrong when something is down or dishonest. Also rules built twice, unused code, limits that don't match, and texts that no longer match the app. Repeated until nothing high or critical is found.
- [ ] **Tests:** list what was never tested, only on emulators, before the latest changes, or can't be tested here. Then test everything that is possible, on emulators, the live servers and once on a real phone.
- [ ] **What could work smarter:** once everything is merged, look through the app and the servers for better choices, needless waiting, repeated work, and wasted storage, traffic or battery. Small and safe improvements are built. Larger ones, and everything that touches privacy or an earlier decision, go to the owner first, with the gain and whether it delays the launch.
- [ ] **Fairness and abuse:** once everything is merged, and before the security rounds. Go through every limit and rule (servers, Spaces, groups, calls, files, backups, usernames, requests, invites), compare it with fairer ones in numbers from normal use, very busy use and an attack, take the better one, and remove what stops no real abuse. Then look for new abuse with a modified app, many accounts and addresses, a bad moderator, admin or server operator, and several tricks together, and try each one locally. Then improve what is only partly stopped. Repeat until a full round finds nothing high or critical and no clearly fairer rule. Detecting abuse comes before limiting everybody: no tracing, no limits because an account is new, and a clear message when something is refused. At the end: the list of limits, the privacy notice, the server guide, and a table of what we had, what changed and what remains.
- [ ] **Security and bugs:** all code of the app, the servers and the SDK, until no high or critical problem is left.
- [ ] **Speed, battery, data, memory and storage:** searched at the same time, fixes one at a time with a test after each.
- Codex and our own agents both take part in the rounds for abuse, security and speed. They are two separate tracks with their own notes. Rounds for design, bugs, security and breaking in stop when a full round finds nothing high or critical, all others when a full round finds nothing better. When one track is done and the other still finds something, the other goes on.
- [ ] **Breaking in:** after the security rounds, act as an attacker and really try: a stranger, a contact, a member of a group or Space, a dishonest server operator, somebody on the network, another app, somebody holding the locked phone. Only against local copies of our own servers and emulators, with made-up data. The live servers only after asking. Repeated until nothing high or critical works.
- [ ] **Last check:** all tests once more after the last fix.

What the owner decided for the way there (28 December 2026):

- **Live servers:** they may get the new version once it is finished and all tests pass. Make a backup first, update one server at a time, and check that it works before the next one.
- **Reading files straight from Sia:** phones don't do that (28 December 2026). A pass from us can't be limited to one file or an amount, so one person could use up what we pay for. Haydn's servers still store files on Sia and give them to phones.
- **Limits against misuse, before launch:** nobody gets less because their account is new. Only what looks like misuse gets less, such as very many accounts made from one address within an hour. The numbers are in `LIMITS.md` in the server repository. In Spaces, only a part of the older files can go for new ones in a day, and admins hear of a flood. The server, not only the app, holds the 200 MB a day for large files of people who hide their IP address. They pass through our servers in pieces and no longer over the call servers, so calls are never cut off by it. Accounts that were never used go after 30 days, inactive ones after a year. Their usernames stay blocked for longer, and people can come back with their 24 words. The server only keeps the month of last use.
- **Photos, videos and calls, before launch:** videos in HEVC where the phone can do it quickly. Photos as progressive JPEG written with jpegli (JPEG XL is looked at again after the launch), and without separate previews: they load in encrypted pieces and get sharper. The owner approved the design of the pieces on 29 December 2026: the list of fingerprints is checked against the message, and each piece against the list before it is decrypted. When a file is gone from its server, the sender's phone sends it again by itself, which has to stay rare. Transfers up to 50 MB go on where they stopped, downloads use the faster server, and calls the call server that is closest to both.
- **After launch, plan only:** invites that give new people normal limits right away, and optional donations for more room. Everything important stays free. The legal and tax questions go to the lawyer.
- **Not wanted:** a payment check, a check for the official app, or a pause of a whole feature because many people use it.
- **First server list and first release:** only after these steps, with no high or critical problem left. The owner first gets a report that it is ready, with everything that is still open or untested.

These tests have to pass before anybody gets the app. The rest of [UNTESTED.md](UNTESTED.md) can follow:

- a real phone, over Wi-Fi and mobile data: messages, calls, notifications while locked
- an update of the app and of the servers with existing chats, and a failed update that goes back
- setup, backup and restore on the real Linux servers
- two servers that pass messages on to each other over HTTPS
- calls through TURN from outside, with UDP blocked too
- TalkBack, and the largest text size

## Messages over Quilibrium

Private chats can go over Quilibrium instead of Haydn's servers, which then only do what it can't: accounts, usernames, files, calls, waking a phone, Spaces, and messages that no node takes. There is no second copy on our servers.

- **So far it only runs in tests**, on private nodes and once on public ones (27 December 2026). The app takes its nodes from the signed list of servers (`list.sh make NUMBER servers.txt nodes.txt` in `haydn-nodes`). No such list is signed yet, so the setting **Send messages over Quilibrium** isn't shown. A test build can read others from `files/quilibrium-nodes`, with `address id operator` in each line. The owner said yes to public nodes for chats on 27 December 2026.
- It is on from the start (27 December 2026), and both people need to have it on. They agree inside the chat (`Quilibrium.kt`), and its owner chooses the nodes: one of Haydn's for one copy if there are any, and otherwise two of different people.
- `core/haydn-quil-client` speaks the nodes' protocol, and `core/haydn-quil-delivery` keeps the records of each chat and answers the SDK in place of a server. `core/scripts/build_android_quil.sh` builds both for Android.
- Phones connect straight to nodes, not through Haydn's servers, so that chats need those less. Instead, each chat has its own connections, each with a throwaway identity, and a new inbox every day, and packets have one of six sizes (`packet.rs`, `store.rs`, `sync.rs`). The nodes still see the phone's IP address, see [PRIVACY](PRIVACY.md).
- Around midnight (UTC) a phone reads two days, once an hour also what ended up to 6 hours ago, and every three days all seven. Each day has a connection of its own, so a node isn't told that two days are the same chat. A chat that nobody woke is read every 10 minutes, after a quiet day every hour. A phone keeps at most 32 connections open, and sends a node at most 120 messages and 2 MB an hour over all chats.
- While no server answers a locked phone, it looks on the nodes of its chats itself: first after half a minute, then once a minute, and after an hour every five minutes. The sender marks messages and calls inside the sealed packet, so a reaction wakes nobody. It can't read them before it is unlocked (`lookOnNodes` in `BetaControllerWake.kt`).
- Calls in such a chat go on while no server answers, as long as its messages do: 24 hours after the accounts were last checked on a server, and up to 30 days while nodes show within the last 6 hours that nobody removed a device (`WithoutServers`, `ensureAuthorizedForCall`). The part after the first day hasn't run on phones with a moved clock yet (`9-weeks-without-servers`). A sync then only reads the chat of the call, so that servers that are down don't hold it up (`SyncPollingPolicy.onlyReadsCall`). Our TURN servers also tell a phone its address. Without them it asks one STUN server: ours if it still answers, otherwise a public one from the signed list (`findAddressServer` in `TurnCheck.kt`, fourth file of `list.sh make`). **No public one is on the list, and using one needs the owner's yes.** A test build can read others from `files/address-servers`. Without TURN, two phones behind strict networks can't reach each other. Only an open app rings.
- Limits of today's nodes: 7 days, 256 MB each, and 120 messages an hour from one sender to one node. What doesn't fit goes over the servers. The numbers are in `docs/QUILIBRIUM-INBOX-TEST.md` in `haydn-nodes`, and the protocol in `docs/private-chat-quil-client-spec.md`.
- New chats are set up over nodes too (`QuilibriumSetup.kt`), about 500 KB each, if both people have it on and know the same nodes. Whoever asks puts a secret into the sealed request, and the answer brings the route encrypted with it. The accounts, the registration, requests to the owner and about eight short letters still go over a server, so a chat can't begin while it is down. What no node takes goes there as well.
- Changes of somebody's devices also go to each contact over the nodes (`AccountNews.kt`), because a restored phone isn't in the old chats. Each pair of contacts has an inbox in each direction. Its secret comes from the account's backup key, and contacts learn it in their chat.
- Tests: `cargo test` in `core`, with `HAYDN_QUIL_NODES` for real private nodes, and `mobile-tests/tests/5-quilibrium.test.ts`, `5-calls-without-servers.test.ts`, `9-account-news.test.ts` and `9-new-chat.test.ts` on two phones.

## An account for each chat

For servers, each side of a chat is an account of its own, and the real one only appears in what is encrypted (`ChatAccounts.kt`, `WhoIsWho.kt`). Questions about what is new go one by one over a shared connection (`QuestionLine.kt`, `StandingQuestions.kt`), and files are paid with vouchers that a server can't trace back if its key is the same for everybody, which the phone checks (`Vouchers.kt`). The design is in `docs/SEPARATE-KEYS.md` of `haydn-nodes`, and what a server could still find out in [PRIVACY](PRIVACY.md#who-chats-with-whom).

- Every chat has such accounts (`me` in its data). There is no way left to chat with the real one.
- **Before each message, a phone checks both real accounts without asking anything** (`RecordWatch.kt`). A question about each device list stays open on the shared connection, never with two accounts in one. A list is only fetched after a change, when the question is dead, or when there is no place for it (60 questions per server, chats first), and never both at once. Still visible: the questions start within a minute after connecting, or when a message needs one earlier. With only one server, or through a proxy, both lists are fetched together.

## Lost messages

A server that takes a message and drops it is noticed (`MessageCounts.kt`, `BetaControllerLostMessages.kt`). Every message of a chat carries a number, encrypted with it, and everything a phone sends says up to which number it has the other's messages. That isn't a read receipt, and works with those off.

- If a number is missing after both servers were read to the end, the phone waits a minute, asks the other phone inside the chat, and that one sends the message again through the other server. If it stays missing, the chat says "A message from … didn't arrive".
- If nobody confirms the last message for an hour, the sender says its number once more through the other server.
- In a group each letter carries a number too, but nothing is sent again. The line comes an hour after the other server was read, or after three days.
- Over Quilibrium the phone waits for hours to days first, because messages are sent again there anyway.
- **Not noticed:** what a phone never sends anything after, if both servers drop it. Reactions, receipts, typing and calls have no number. After 13 days away nothing is said about what came before.

## Groups with one shared key

Since 28 December 2026 a group has a key of its own, made by its owner's phone and sent through the private chats. Members read one box on two servers, or on one if its owner turned off chats on two servers or no second one can be used. The encryption is in `GroupBoxFormat.kt`, the rules in `GroupSecrets.kt`, and what needs a server in `BetaControllerGroupBoxes.kt`. The description, with what it doesn't protect against, is `docs/GROUPS.md` in `haydn-nodes`. This is an exception to the rule in AGENTS.md about using only the SDK for encryption, which the owner approved on 28 December 2026: the SDK's own groups can't be changed often enough above 32 people.

- A group can have GROUP_SIZE people. While none of its servers answers, it goes on over Quilibrium (`GroupsOnNodes.kt`): each letter once for everybody, in an inbox that comes from the group's key. New files, calls and people who are added wait for a server. The phone test is `three-group-nodes.test.ts`. It needs three phones and private nodes.
- Only the owner's phone changes the group. If it is lost, the group can only be read until the owner restores the account. The new phone then makes a new key for the same group, see `docs/GROUPS.md` in `haydn-nodes`.

## Who decides about a Space

The first server of a Space (`hubs.first()`) decides about its settings, roles and bans. Servers check with each other who owns it: the ID is made from the account that made the Space, and each handover is signed. Phones believe the server in that too. What a dishonest first or extra server can do is in [PRIVACY](PRIVACY.md#spaces), and the rules for copies are in `docs/HAYDN-SPACES-ARCHITECTURE.md` of `haydn-nodes` under "Moderation". With several servers, a Space only ends on a phone if the first one says so and none of the others still has this account in it (`isOverOn` in `SpaceDeletion.kt`). After a restore, `findAgain` in `SpaceTurns.kt` asks all of them.

**Signed settings, roles and bans come after the first release, and before we list servers of other people.** Decided on 31 December 2026: whoever has the server of a Space can do most of what they want anyway. A design with a tested rule exists, but it isn't finished and isn't in a repository.

## Large files

`FilePieces.kt` cuts files up to 50 MB, also photos and files in Spaces, into encrypted pieces of 64 KB. A list of their fingerprints comes first and is checked against the message. They travel in parts of 256 KB and then 1 MB (`ChatFiles.kt`), and may wait on the servers. `PhotoLimits.kt` refuses photos that would fill the memory. `SendAgain.kt` has the rules for files that the servers lost, `LostFiles.kt` does it. Above 50 MB and up to 2 GB, `LargeFileFormat.kt` cuts pieces of 4 MB, which only travel while both phones are online. `LargeFiles.kt` sends and fetches everything over 7 MB. For somebody who hides their IP address they pass through one of our servers in pieces (`PassedOn.kt`, `passing.rs` on the server), 200 MB a day for each person, held by the server with vouchers.

From 512 KB on, a file is kept on one server only. `UploadChoice.kt` picks it: room, then speed, then one of ours. `MediaPlacement.kt` makes sure that everybody in the chat can reach it. The numbers and how they were measured are in LIMITS.md of haydn-nodes. The number of copies is one value, `UploadChoice.COPIES`.

**Whoever keeps a chat never passes on requests about it** (`ServerChoice.kt`, since 30 December 2026). Our servers keep things. What the other operators do is in the signed list, in `job` for each server: `keeps`, `passes_on` or `both`. The order of the list means nothing for that. Without it, one that isn't ours passes on. The user's own servers (`relayUrls`) are only those that keep something. Our other server passes on only while the right one can't (`PassingOn.kt`). `WhoIsAskedTest` goes through all kinds of requests and checks that no operator gets both the IP address and the chat. Calls are the exception. They have an account of their own in each chat (`AccountUse` in `ChatAccounts.kt`), and `mayLearnOf` sees to it that a server that passes on never learns the account of a chat.

`DownloadChoice.kt` asks a second server when several have a file and the first one takes long. Calls that need a call server name the closest one first (`callServers` in `TurnCheck.kt`), because WebRTC doesn't look for the fastest way by itself. `SmallerVideos.kt` writes videos in HEVC if the phone has hardware for it that is quick enough, and otherwise in H.264. `PhotoWriter.kt` writes photos as progressive JPEG with a small library of its own, `core/haydn-photo`: jpegli without the part that reads JPEGs, so a file from somebody else never gets there. `core/scripts/build_android_photo.sh` gets its pinned source, checks it and builds it. If the library can't be loaded or fails, Android writes the photo as before.

## Crash reports

After a crash, the app asks whether it may send a report (`CrashReport.kt`, `CrashReports.kt`, `CrashReportActivity.kt`). It is sealed for one of our servers and passed on by the other. Off in a build without `CRASH_REPORTS` in the release settings, and on a server without `HAYDN_CRASH_REPORTS=1`. [PRIVACY](PRIVACY.md#crash-reports) says what is in it.

## Local Quilibrium Test Network Reference
- The local Quilibrium test-network launcher scripts remain in `C:\Users\clq\Documents\GitHub\filestoragequil\tools\quil-node\` (run in WSL with `.wslconfig` memory capped to `16GB`).
