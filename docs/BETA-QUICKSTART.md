# Haydn — Android Beta Quickstart (Two-Phone Post-Quantum Messaging)

## 1. Start One or Two Independent Beta Relays

The servers are in the separate `haydn-nodes` repository. Run the `cargo` commands below in that folder.

> **Important (Origin-Bound Falcon Proofs):** `--public-origin` MUST match the exact `host[:port]` URL configured in the Android app so origin-scoped Falcon HTTP proofs verify cleanly.

- **Android Emulator (`10.0.2.2`):**
```powershell
cargo run --release -p haydn-relay -- --listen 127.0.0.1:8787 --public-origin 10.0.2.2:8787 --data-dir .\relay-op1 --operator "Haydn-Op-1"
```
Configure the app's Relay URL as `http://10.0.2.2:8787`.

- **Physical Phones over USB (`adb reverse`):**
```powershell
adb devices
# Run separately for each connected phone serial:
adb -s <PHONE_A_SERIAL> reverse tcp:8787 tcp:8787
adb -s <PHONE_B_SERIAL> reverse tcp:8787 tcp:8787
cargo run --release -p haydn-relay -- --listen 127.0.0.1:8787 --public-origin 127.0.0.1:8787 --data-dir .\relay-op1 --operator "Haydn-Op-1"
```
Configure the app's Relay URL as `http://127.0.0.1:8787` (debug builds allow cleartext HTTP strictly to `10.0.2.2`, `127.0.0.1`, and `localhost`; release builds require `https://`).

- **Physical Phone over LAN / Production HTTPS:**
Deploy behind Caddy/TLS (`haydn-node`) with `--public-origin op1.haydn.example`, and configure the app's Relay URL as `https://op1.haydn.example` (plus a second independent operator `https://op2.haydn.example` for multi-operator failover).
> **Multi-Operator Beta Availability Note:** When `>= 2` operators are configured, strict `AccountStatement` verification requires agreement across all configured operators (to prevent split-view revocation withholding), and each chat's Coppice delivery mailbox is pinned to its origin operator. Taking an entire operator offline pauses account-statement refreshes and chats originated on that operator; disabling only one subsystem (`HAYDN_SVC_SIA=0` or `HAYDN_SVC_TURN=0`) allows TURN credential issuance and new encrypted media uploads to fail over automatically. Small encrypted blobs (`<= 512 KiB` ciphertext) use best-effort mirroring across healthy operators (an upload can still succeed with 1 stored copy if the other operator is unavailable), while large encrypted blobs (`> 512 KiB` ciphertext) are stored as a single encrypted copy on one healthy operator.

Optional second local operator (adjust `--public-origin` to match emulator `10.0.2.2:8788` or USB `127.0.0.1:8788`):
```powershell
cargo run --release -p haydn-relay -- --listen 127.0.0.1:8788 --public-origin 10.0.2.2:8788 --data-dir .\relay-op2 --operator "Haydn-Op-2"
```

## 2. Build Native `coppice-mobile` Android Libraries (if not already built)

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File core\scripts\build_android_coppice.ps1
```

Outputs `libcoppice_mobile.so` + `libcoppice_mobile_jni.so` (16 KiB ELF aligned, API 28+) for `arm64-v8a` and `x86_64`.

## 3. Build & Install the Android Beta APK (JDK 21)

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio1\jbr"
cd mobile
.\gradlew.bat :shared:jvmTest :designSystem:testDebugUnitTest :androidApp:assembleDebug
```

Install on connected Android phones (API 28+, from inside `mobile\`):

```powershell
adb devices
adb -s <PHONE_A_SERIAL> install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
adb -s <PHONE_B_SERIAL> install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

## 4. Two-Phone Beta Test Checklist (<2 Minutes First Reply)

1. **Phone A (Alice):** Open Haydn → enter name → tap **Continue** (generates 24-word BIP39 identity + Falcon-padded-512 root + `SealedKeyStore`, publishes signed rev-1 `AccountStatement`).
2. **Phone A:** Tap **New chat** (FAB) or **My card → Invite** → **Create single-use invite** → share the full pinned link (`https://<relay>/i/<token>#a=<account>&o=<offer_sha256>` or `haydn://invite/<token>#a=...&o=...`).
3. **Phone B (Bob):** Tap a `haydn://invite/...` link directly (opens Haydn automatically), OR open/paste the full `https://.../i/<token>#a=...&o=...` link in Onboarding or the Invites sheet → enter name + short hello (`<= 512 B`) → tap **Continue & send hello**.
4. **Phone A:** Tap **1 contact request** pill → **Accept** → creates real `CoppiceOwner` + `FixedAccounts::direct` PQ DM and completes Coppice bootstrap/inventory admission automatically during sync.
5. **Exchange encrypted messages:** Send text, tap a message to **Reply / React / Decrypt & save file / Hide here**, tap **Mic** for accessible tap-to-record Voice Note (**Record → Pause → Resume → Review → Send**), tap **+** to attach a client-encrypted file.
6. **Progressive recovery & verification:** After the first confirmed two-way exchange, tap **Set up** on the recovery banner (`FLAG_SECURE` active) to view/save your 24 words. Open **Contact & Devices** to compare or **Read code aloud** for `SafetyCode` verification, and inspect **Settings → Who can see what?**.
