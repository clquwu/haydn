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

- **A real server (HTTPS):**
Set one up as described in `services/haydn-node/README.md` in the `haydn-nodes` repository, and use its address (`https://relay.example.org`) as the app's Relay URL.
> **With several servers:** each chat stays on the server where it was started. If that server stops, its chats wait until it is back, and the ones on other servers go on. With two or more public servers every request is passed on by another one, so use three: with exactly two, each is only reached through the other.

Optional second local operator (adjust `--public-origin` to match emulator `10.0.2.2:8788` or USB `127.0.0.1:8788`):
```powershell
cargo run --release -p haydn-relay -- --listen 127.0.0.1:8788 --public-origin 10.0.2.2:8788 --data-dir .\relay-op2 --operator "Haydn-Op-2"
```

## 2. Build Native `coppice-mobile` Android Libraries (if not already built)

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File core\scripts\build_android_coppice.ps1
```

Outputs `libcoppice_mobile.so` + `libcoppice_mobile_jni.so` (16 KiB ELF aligned, API 28+) for `arm64-v8a` and `x86_64`. The app only ships `arm64-v8a`.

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
