# Haydn — Start Here (Fresh Conversation Entry Point)

**Updated:** 2026-12-23 · **Licence:** AGPL-3.0 (apps & services); `QuilibriumNetwork/coppice-client` is dual MIT / Apache-2.0.

Read this file first, then [HAYDN-UNIFIED-PLAN.md](HAYDN-UNIFIED-PLAN.md).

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
3. Once the update of the Coppice SDK is out, order the servers, make the first server release and set them up with `services/haydn-node/README.md` in `haydn-nodes`, and run the tests that need real servers and phones: [UNTESTED.md](UNTESTED.md).
   Each of the three servers belongs on a domain of its own, best at different registrars, all with automatic renewal. Then one lost domain takes away one server, and everybody goes on with the other two. `haydn.chat` is for the website and the first server: the website on the name itself, the server on names under it, such as `relay.haydn.chat` and `spaces.haydn.chat`. A server's address is part of every chat and invite, so it can never change, and the website has to be able to move without it. The spare address for updates and the list of servers (`SERVERS` in the release settings) is `haydnchat.org`, a small but full Haydn server, best at another provider. It can't be one of the three: it is there for the day they are all gone.
4. Find an independent operator for a server. With chats over Quilibrium, two servers are enough to launch, so neither this nor the third server has to wait for it. Until then the same people run all servers and could match IP addresses with accounts, as [PRIVACY](PRIVACY.md) says.
5. Get the independent audit that the [plan](HAYDN-UNIFIED-PLAN.md) asks for, or change the plan.
6. Make the signed list of servers and the first release of the app: [mobile/release/README.md](../mobile/release/README.md).
7. Put a page on `https://haydn.chat`, on Cloudflare Pages. The names of our servers are "DNS only" there, so no app traffic goes through Cloudflare, and its visitor statistics stay off. **The host must never get the secret part of an invite.** So the app's links start with `haydn://`, and if they ever become web links, everything about the invite has to come after the `#`. No page may read that part and send it anywhere. Every invite and shared text of the app sends people there. It needs a button to `https://relay.haydn.chat/download/`, with the same page on the other servers as spares. Don't copy the app itself there, or people get an old version. It also has to say how people reach us, as in the [README](../README.md#bugs-questions-and-security-problems): GitHub issues for bugs, the Haydn Space for questions, and GitHub's private form for security problems and for something illegal in a Space, because the app has no button for that. **There is no email address.** Say there too that issues are public. `OPERATOR_CONTACT` on our servers is `https://github.com/clquwu/haydn/issues`. Once the Haydn Space exists, its link goes into the README, the privacy notice, `.github/ISSUE_TEMPLATE/config.yml`, `AboutRow.kt` and the website.
8. Practise once to get a lost server back on another machine, with "The machine is gone" in `docs/WHEN-SOMETHING-BREAKS.md` of `haydn-nodes`.
9. Register with Google's [Android developer verification](https://developer.android.com/developer-verification) (an ID check, $25, the package name and the signing key). It doesn't stop installs from outside a store yet. Google plans to apply it to certified phones everywhere in 2027.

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
- Around midnight (UTC) a phone reads two days, once an hour also what ended up to 6 hours ago, and every three days all seven. Each day has a connection of its own, so a node can't tell that two days are the same chat. A chat that nobody woke is read every 10 minutes, after a quiet day every hour. A phone keeps at most 32 connections open, and sends a node at most 120 messages and 2 MB an hour over all chats.
- While no server answers a locked phone, it looks on the nodes of its chats itself: first after half a minute, then once a minute, and after an hour every five minutes. The sender marks messages and calls inside the sealed packet, so a reaction wakes nobody. It can't read them before it is unlocked (`lookOnNodes` in `BetaControllerWake.kt`).
- Calls in such a chat go on while no server answers, for up to 24 hours after the accounts were last checked, like messages (`ensureAuthorizedForCall`). A sync then only reads the chat of the call, so that servers that are down don't hold it up (`SyncPollingPolicy.onlyReadsCall`). Our TURN servers also tell a phone its address. Without them it asks one STUN server: ours if it still answers, otherwise a public one from the signed list (`findAddressServer` in `TurnCheck.kt`, fourth file of `list.sh make`). **No public one is on the list, and using one needs the owner's yes.** A test build can read others from `files/address-servers`. Without TURN, two phones behind strict networks can't reach each other. Only an open app rings.
- Limits of today's nodes: 7 days, 256 MB each, and 120 messages an hour from one sender to one node. What doesn't fit goes over the servers. The numbers are in `docs/QUILIBRIUM-INBOX-TEST.md` in `haydn-nodes`, and the protocol in `docs/private-chat-quil-client-spec.md`.
- New chats are set up over nodes too (`QuilibriumSetup.kt`), about 500 KB each, if both people have it on and know the same nodes. Whoever asks puts a secret into the sealed request, and the answer brings the route encrypted with it. The accounts, the registration, requests to the owner and about eight short letters still go over a server, so a chat can't begin while it is down. What no node takes goes there as well.
- Changes of somebody's devices also go to each contact over the nodes (`AccountNews.kt`), because a restored phone isn't in the old chats. Each pair of contacts has an inbox in each direction. Its secret comes from the account's backup key, and contacts learn it in their chat.
- Tests: `cargo test` in `core`, with `HAYDN_QUIL_NODES` for real private nodes, and `mobile-tests/tests/5-quilibrium.test.ts`, `5-calls-without-servers.test.ts`, `9-account-news.test.ts` and `9-new-chat.test.ts` on two phones.

## Local Quilibrium Test Network Reference
- The local Quilibrium test-network launcher scripts remain in `C:\Users\clq\Documents\GitHub\filestoragequil\tools\quil-node\` (run in WSL with `.wslconfig` memory capped to `16GB`).
