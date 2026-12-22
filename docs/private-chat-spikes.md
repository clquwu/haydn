# Private chat app: setup checklist, first tests and work breakdown

Written 2026-11-20. Companion to `private-chat-plan.md`, `private-chat-clients-plan.md` and `private-chat-design.md`. On 2026-11-21 the user said: "start preliminary tests we start real work once coppice is out". Results so far are in section 5.

## 1. Setup checklist

Checked on the development PC (Windows 11) on 2026-11-20, read-only.

| Tool | Needed for | Status | To do |
|---|---|---|---|
| Rust (rustc, cargo, rustup) | The core | **Installed**: 1.94.0 (Coppice needs 1.89+) | — |
| Rust targets | Android, browser | Only `x86_64-pc-windows-msvc` | `rustup target add aarch64-linux-android x86_64-linux-android wasm32-unknown-unknown` |
| Android Studio | Android app | **Installed** | — |
| Android SDK | Android app | **Installed** (platforms 31, 34, 35, 36, 37) | Set `ANDROID_HOME` to `%LOCALAPPDATA%\Android\Sdk` (currently unset) |
| Android NDK | Compiling the core and C crypto code for Android | **Installed**: 30.0.15729638 | — |
| `adb` on PATH | Installing test builds | Not on PATH | Add `%LOCALAPPDATA%\Android\Sdk\platform-tools` |
| JDK 17 | Gradle, Android | **Installed** (`JAVA_HOME` = Temurin 17.0.16) | The `java` found first on PATH is an older one: put JDK 17 first |
| Gradle | Android and shared Kotlin builds | Not installed | Not needed: each project carries its own Gradle wrapper |
| `cargo-ndk` | Building the core for Android | Not installed | `cargo install cargo-ndk` |
| CMake | C crypto code (liboqs in Coppice, sntrup761) | Not installed on Windows | Install CMake (or the one from Android Studio's SDK Manager) |
| clang / C compiler | Same | Not on PATH (the NDK has its own for Android) | For desktop tests use WSL's toolchain or install LLVM |
| Node.js, npm, pnpm | Web app | **Installed**: Node 24.18, npm 11.16, pnpm 11.1 | — |
| `wasm-pack` | Building the core for browsers | Not installed | `cargo install wasm-pack` |
| git, Python | General | **Installed** | — |
| WSL (Ubuntu) with the Quilibrium tools | Local test network, Linux builds | Installed earlier (`tools/quil-node/`), currently stopped | Cap memory before use: `.wslconfig` with `memory=16GB` |
| Mac with Xcode | iPhone app | User has a Mac | Install Xcode, Rust with `aarch64-apple-ios` and `aarch64-apple-ios-sim` targets |
| Android phone, iPhone | Real-device tests | User has both | Enable developer mode on each |
| Apple developer account ($99/year) | Push notifications, lasting installs | Unknown | Needed when iPhone work starts |
| Domain name (~€10/year) | Web app address, bridge certificate | Not yet | Needed at prototype stage B |
| One small server (2 vCPU, 4 GB, ~€5–10/month) | Bridge, web hosting, later wake-up and parking | Not yet | Needed at prototype stage B |
| New git repository | The chat app's code | Not yet | Name to choose |

## 2. First tests (each ends in yes or no)

Order matters: tests 1–3 decide whether the "no servers of ours" mailbox design works at all.

| # | Test | Passes when | If it fails |
|---|---|---|---|
| 1 | **Reach a node's mailbox without running a node** (desktop program, our own client per `private-chat-quil-client-spec.md`): handshake with a throwaway identity, put a message, fetch it back; first on the local test network, then on a mainnet node | The fetched bytes equal the sent bytes on 3 different mainnet nodes; time per put and per fetch recorded | Fall back to operator-run mailbox relays (Coppice's own relay) |
| 2 | **Mailbox behaviour over time**: messages across node restarts, expiry at 7 days, quotas (120 per sender per hour), two nodes per conversation | Expiry and quotas match the source; a message sent to 2 nodes is found on at least one after a restart | Adjust copies, bundling and parking |
| 3 | **Same from a browser** through a WebSocket bridge that only forwards bytes | A page on localhost does test 1's put and fetch with the handshake running inside the browser; the bridge log shows only ciphertext | Use the bridge that speaks to the node itself (it sees mailbox addresses, never content) |
| 4 | **The core on all three platforms**: one Rust library with the post-quantum key exchange and signatures built for Android, iPhone and browser | The same known-answer test passes on an Android phone, an iPhone and in Chrome, Firefox and Safari | Replace the C crypto code with pure-Rust equivalents where it blocks |
| 5 | **Kotlin and Swift bindings**: the core called from the shared Kotlin layer (Gobley), shown in Compose and in SwiftUI (SKIE) | One screen on each phone shows a value produced by the core, with a stream of updates | Call the core from Swift directly on iPhone |
| 6 | **Browser storage**: the core's database in the browser's private file system, encrypted, surviving reloads | 10,000 messages written and read back after a reload; size and timings recorded | IndexedDB behind the same interface |
| 7 | **iPhone notification extension**: woken by a push, it fetches from a mailbox and decrypts within its limits | A message arrives on a locked iPhone within ~10 s, memory under the extension's limit | Show "New message" without content |
| 8 | **Coppice on desktop**: the research code driven through our encryption interface, 2 devices and a 5-device group, over our mailbox adapter | Messages, a membership change and a history handover work; sizes of every record measured against the 64 KiB mailbox limit | Records above 64 KiB go to another store; revisit with the SDK |
| 9 | **Direct file transfer** (iroh) between two phones on different networks, then through a relay | Success rate over 20 attempts on Wi-Fi and mobile data; relay share measured | — (measurement) |

Tests 1, 2, 8 and 9 need the user's go-ahead (they start the test network or touch mainnet).

## 3. Work breakdown and who does what

Routing follows the user's orchestration rules: the main session plans and reviews; a Sonnet implementer does judgment work with a build/test loop; the low tier (DeepSeek) only gets mechanical, fully specified work and **never** code for keys, encryption, identity, device linking, network authentication or payments, and never secrets.

| Package | Content | Tier |
|---|---|---|
| A. Quilibrium light client | PQNoise handshake, Falcon identity, gRPC over the channel, mailbox put/get, reads | Implementer, reviewed line by line by the main session (security-sensitive) |
| B. Accounts and keys | 24 words, key derivation, device certificates, contact cards | Main session designs; implementer builds; independent review |
| C. Core engine | Conversation store, send/receive pipeline, cursors, retries, parking client | Implementer |
| D. Encryption interface and Coppice adapter | The interface now; the adapter when the SDK ships | Main session + implementer |
| E. Bindings | UniFFI/Gobley, wasm-bindgen, build scripts | Implementer; build-script boilerplate can go to the low tier |
| F. Android app | Compose screens, background work, notifications | Implementer; repetitive screens and string resources to the low tier |
| G. Web app | React screens, worker, storage, linking | Implementer; repetitive components to the low tier |
| H. iPhone app | SwiftUI screens, notification extension, CallKit | Implementer |
| I. Our small services | Bridge, wake-up relay, parking, backup, release fingerprints | Implementer; the bridge and anything handling tokens reviewed by the main session |
| J. Operator relay package | File relay, call relay, bridge, auto-certificates, receipts, payouts | Implementer; payouts and receipts security-sensitive |
| K. Tests and fixtures | Protocol vectors, UI tests, fixtures following existing patterns | Low tier where patterns exist, implementer otherwise |

## 4. Order of work once building is allowed

1. Tests 1–3 (mailbox reachability), then 4–6 (platforms).
2. Package A, then B and C on desktop with a command-line harness and dummy payloads.
3. Package E, then the Android app (F) on top: accounts, contacts by QR, conversations over mailboxes.
4. The web app (G) as a linked device, with our own bridge.
5. iPhone (H).
6. Coppice SDK integration (D) as soon as it ships; nothing before this point is a usable messenger.
7. Files, operator relays, calls, privacy routing, audit (see `private-chat-clients-plan.md` section 7).

## 5. Results

### Test 1: reach a node's mailbox without running a node — PASS (2026-11-20 23:02–23:20 UTC)

Done with the existing Quilibrium client (`qclient message send|retrieve --rpc host:port`, our 2.1.0.25 build), which connects to a node's peer port and authenticates with whatever key the chosen config holds. No code of ours was needed. Scripts: `mailbox-local.sh` and `mailbox-mainnet.sh` (kept in the session scratch folder; to be copied into the new repository).

**Local test network** (4 nodes, release 2.1.0.25):

| Check | Result |
|---|---|
| Put into node A's mailbox with node B's identity, fetch with node C's identity | Accepted; fetched bytes identical |
| Identity unknown to the network (the key of our stopped mainnet node) | Put and fetch accepted |
| Same address asked of the three other nodes | Nothing: **no replication between nodes** |
| Address whose first byte is above 0x3f | Works (shares one filter bucket, as the source says) |
| Size | 60,000 and 65,000-byte payloads accepted; 65,536 and above refused with "inbox message exceeds 65536 bytes": the limit is on the whole encoded message, so budget ~65,400 bytes of content |
| Per-sender quota | The 121st put from one identity on one node within the hour is refused ("sender inbox quota exceeded, retry later"); another identity, or the same identity on another node, is accepted at once |
| Node restart | The stored message is still there after stopping and restarting the node |
| Reading | Needs no permission: any identity can read an address it knows |
| Speed (same machine) | ~0.01 s per put, a new connection each time |

**Mainnet** (four public nodes taken from the public explorer's list, release 2.1.0.25.122; identity: the key of our stopped mainnet node; from France; one 22-byte random message each, a new connection per operation):

| Node | Put | Fetch | Result |
|---|---|---|---|
| 94.54.220.219:8340 | 0.63 s | 0.51 s | Fetched bytes equal sent bytes |
| 80.15.17.222:8342 | 0.21 s | 0.21 s | Same |
| 192.154.102.98:8340 | 0.98 s | 0.94 s | Same |
| 15.204.22.11:8340 | 0.88 s | 1.04 s | Same |

So public nodes accept mailbox traffic from an outside identity today, at 0.2–1.0 s per operation including the connection handshake.

### Test 2: mailbox behaviour over time — partly done

Confirmed above: size limit, hourly quota, no replication, survival of a restart. Still to check: expiry after 7 days and survival on mainnet over days. The four mainnet probes can be fetched again for this (sent 2026-11-20 ~23:15 UTC, so expected gone after 2026-11-27 ~23:15 UTC):

| Node | Mailbox address | Content |
|---|---|---|
| 94.54.220.219:8340 | `1f83bae63eed6d9b9f24bba56d930e9d36b4312a052a6478ab75aef0396962b5` | `probe-f8b96a582c0c103d` |
| 80.15.17.222:8342 | `1f9859bfcc780472f4cd7afdde4c75387c61e05504b9fab3dcef51ec0924b115` | `probe-215a2673ce054302` |
| 192.154.102.98:8340 | `1f22fad3433290b553ed983d22b5bf702d651bdac397975920eef950677130d9` | `probe-28584a7f0129ce4c` |
| 15.204.22.11:8340 | `1fe941687103ef409f2c7be24a29515797aba8a5961c26d6b5b4030bbf638bda` | `probe-3ff285062e889aa1` |

### Test 8: Coppice on desktop — builds, runs, and builds for Android (2026-11-21)

Research crate `coppice` at commit 16d7e25, default features, built in a scratch copy (nothing changed in this repository).

**Build**
- **Windows**: builds in 31 s and its chat example runs ("entry: 7680 canonical response bytes", messages received, "attachment and paged history verified"). Two conditions: a **short project path** (the vendored C library's deep paths break Windows' 260-character limit) and the Ninja generator with the MSVC environment loaded (CMake 4.5.1 and Ninja 1.13.2 as portable downloads; MSVC 14.42 was already installed).
- **Android (arm64)**: `cargo ndk -t arm64-v8a build --release` **succeeds** in 31 s once `ANDROID_NDK_ROOT` and `ANDROID_NDK` point at the NDK (with only `ANDROID_NDK_HOME` it fails: "Neither the NDK or a standalone toolchain was found"). Output is a Rust library only; a wrapper producing a `.so` for an app was not tried.
- Global changes made on this PC: the Rust target `aarch64-linux-android` and `cargo-ndk` 4.1.2 (both on the setup list).

**Cost by group size** (the crate's own bandwidth example, edited in the copy to accept small sizes; bytes include padding; "setup" is providing every device with receiving keys; "return" is a device coming back after 7 days offline and several membership changes):

| Devices | Setup up / down | Setup requests | Creating the group, up | Membership changes, up | Return, down | Return requests |
|---|---|---|---|---|---|---|
| 2 | 135 KB / 145 KB | 39 | 22 KB | — | 1.7 KB | 1 |
| 3 | 228 KB / 280 KB | 68 | 27 KB | 16 KB (1 removal) | 6.8 KB | 4 |
| 5 | 431 KB / 685 KB | 140 | 38 KB | 49 KB (2 removals) | 7.0 KB | 4 |
| 16 | 1.6 MB / 3.3 MB | 589 | 88 KB | 110 KB (2) | 7.0 KB | 4 |
| 50 | 5.7 MB / 15.1 MB | 2,378 | 262 KB | 302 KB (2) | 7.2 KB | 4 |
| 128 | 22.4 MB / 76.3 MB | 6,988 | 631 KB | 2.3 MB (7) | 7.4 KB | 4 |

The 128-device setup and return figures equal the crate's documented ones. Setup grows roughly with the square of the number of devices.

**Size of each record handed to the delivery service** (our own logging wrapper around the delivery interface; 3 devices: provisioning, messages, adding the third device, a history handover, a 10 KB attachment):

| | History off (`Policy::None`) | History kept (`Policy::AllRetained`) |
|---|---|---|
| Records in the scenario | 315 | 324 |
| Smallest / median / largest | 293 B / 293 B / 262,417 B | same |
| Records above 65,536 B | 1 (the attachment chunk) | 1 (the attachment chunk) |
| Largest non-attachment record | 39,997 B (provisioning) | 39,933 B |
| A 100-byte text | one record of 1,217 B | 1,217 B + a retention copy of 3,652 B |
| A 2,000-byte text | one record of 4,417 B | 4,417 B + 5,552 B |

- **Everything except attachments fits a Quilibrium mailbox message** for small groups. Any attachment, even 10 KB, is one 262,417-byte record: attachments must go elsewhere (Sia or direct transfer, as planned).
- **A membership change or group creation is ~130 records**, almost all of 293 bytes. That is above the mailbox quota of 120 puts per identity per node per hour, so the adapter must bundle small records into one mailbox message (128 × 293 B ≈ 38 KB fits in one).
- **History handover only works when history is kept**; with history off it is refused. Kept history roughly quadruples what is stored per text message.

**What this means for mailbox capacity** (replacing the earlier estimate of 0.5 KB per message): with history off, 50 messages a day in 2 copies kept 7 days is ~850 KB per daily user, so today's ~25 GB of mailbox space carries roughly **30,000 daily users**, less once conversation setup (135 KB per new two-device conversation, megabytes for groups) is counted. With history kept it is roughly 7,000. So Coppice's setup records and history copies should not sit in node mailboxes: either operators run Coppice's own relay for them, or they go to Sia, with mailboxes kept for live messages. To settle with the SDK.

### Test 8b: which Coppice settings reduce the cost (2026-11-21)

Same scratch build; a sweep program varied one setting at a time (history off unless stated). "Records" are what the library hands to the delivery service.

**Settings that exist** (all chosen when a conversation is created, no code change):

| Setting | Default | Range | Affects |
|---|---|---|---|
| Directory capacity (`Limits.roster_capacity`) | 128 | Power of two, at least the number of devices, up to 65,536; **can grow later, never shrink** | The number of records at creation and at every membership change (about capacity + 5) |
| Receiving keys prepared per device ("tickets", last argument of `provision_inventory`) | 8 | 1 to 256 | Only the setup upload and its time |
| History policy | none | none / window / all retained | Storage per message; history handover needs window or all retained |
| Padding, the 666-byte signature on every message, the 256 KiB attachment chunk | fixed in the code | no option | Per-message size, attachment record size |

**Measured, before → after:**

| Conversation | Setup upload (keys 8 → 1) | Creation (capacity 128 → smallest fit) | Adding a device | Removing a device |
|---|---|---|---|---|
| 2 devices (capacity 4) | 144.9 → 47.0 KB | 47.4 → 10.5 KB, 133 → 9 records | 46.9 → 10.2 KB, 132 → 8 | 44.5 → 8.0 KB, 131 → 7 |
| 4 devices (capacity 8) | 348.6 → 128.6 KB | 52.2 → 16.4 KB, 135 → 15 | 48.8 → 13.4 KB, 132 → 12 | 46.4 → 11.1 KB, 131 → 11 |
| 6 devices (capacity 8) | 554.9 → 213.0 KB | 57.0 → 21.0 KB, 137 → 17 | 50.8 → 15.4 KB, 132 → 12 | 48.4 → 13.1 KB, 131 → 11 |
| 16 devices (capacity 32) | 1.69 → 0.71 MB | 81.2 → 52.0 KB, 147 → 51 | 60.5 → 32.3 KB, 132 → 36 | 58.1 → 29.9 KB, 131 → 35 |
| 50 devices (capacity 64) | 5.88 → 2.77 MB | 163.3 → 142.9 KB, 181 → 117 | 93.6 → 74.8 KB, 132 → 68 | 91.2 → 72.4 KB, 131 → 67 |

- With 2 prepared keys instead of 1 the setup for 2 devices is 60.4 KB and removals cost nothing extra; with 1 key a removal costs one or two extra records (a fallback), and what happens when keys run out was not measured.
- The setup *download* does not depend on the number of keys: 12.7 KB in total for 2 devices, 184 KB for 6, 1.9 MB for 16, 25.9 MB for 50.
- **Per message nothing changes**: a 100-byte text is 1,217 bytes under every setting (envelope 209, sender header 96, body 912 of which the signature is 666). With history kept (window or all retained) each text also stores a ~3.5 KB copy, about 4.7 KB in total; a history handover then costs 2 records, ~8 KB.
- Coming back after being offline is always 4 requests and about 6.8 KB.
- Time on this PC, all devices simulated in one process: setup for 6 devices 1.06 s (8 keys) or 0.28 s (1 key); for 50 devices 20.7 s or 7.3 s; creating a group 0.01–0.6 s.
- With the smallest settings the largest record in a 2-device conversation is 12.7 KB, and nothing but attachment chunks exceeds 65,536 bytes.

**Settings proposed for our app** (pending the SDK): capacity = the smallest power of two that leaves room to double the devices (8 for a 1-to-1 chat, then 16, 32, 64, 128 by group size, grown when needed); 2 prepared keys per device for conversations of up to ~6 devices; history off, with history for new devices from our own backup.

**What only Quilibrium can change** (to ask): an option for unsigned messages (a 100-byte text would be ~450 bytes instead of 1,217), a batch call to store several records at once, a smaller attachment chunk for small files, and lighter key setup for large groups.
