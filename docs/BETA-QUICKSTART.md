# Haydn — Android Beta Quickstart (Two-Phone Post-Quantum Messaging)

## 1. Start One or Two Independent Beta Relays

The servers are in the separate `haydn-nodes` repository. Run the commands of this part in its folder, and those of parts 2 and 3 in this repository's folder.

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
> **With several servers:** each chat is on two of them, unless that is turned off. If one stops, the chat goes on with the other. With two or more public servers every request is passed on by another one, so use three: with exactly two, each is only reached through the other.

Optional second local operator (adjust `--public-origin` to match emulator `10.0.2.2:8788` or USB `127.0.0.1:8788`):
```powershell
cargo run --release -p haydn-relay -- --listen 127.0.0.1:8788 --public-origin 10.0.2.2:8788 --data-dir .\relay-op2 --operator "Haydn-Op-2"
```

## 2. Build Native `coppice-mobile` Android Libraries (if not already built)

It needs Rust and Android's NDK.

```powershell
git submodule update --init
rustup target add aarch64-linux-android x86_64-linux-android
pwsh -NoProfile -ExecutionPolicy Bypass -File core\scripts\build_android_coppice.ps1
```

On macOS and Linux, run `core/scripts/build_android_coppice.sh` instead of the last line.

Outputs `libcoppice_mobile.so` + `libcoppice_mobile_jni.so` (16 KiB ELF aligned, API 28+) for `arm64-v8a` and `x86_64`. Releases only contain `arm64-v8a`. Test builds also contain `x86_64` if it was built, for emulators on Intel and AMD computers.

## 3. Build & Install the Android Beta APK (JDK 21)

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio1\jbr"
cd mobile
.\gradlew.bat :shared:testAndroidHostTest :designSystem:testDebugUnitTest :androidApp:assembleDebug
```

Install on connected Android phones (API 28+, still inside `mobile`):

```powershell
adb devices
adb -s <PHONE_A_SERIAL> install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
adb -s <PHONE_B_SERIAL> install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

## 4. Two-Phone Beta Test Checklist (<2 Minutes First Reply)

1. **Phone A (Alice):** Open Haydn → enter name → tap **Continue** (generates 24-word BIP39 identity + Falcon-padded-512 root + `SealedKeyStore`, publishes signed rev-1 `AccountStatement`).
2. **Phone A:** Tap **New chat** → **Create one-time invite** → let the other phone scan the code, or tap **Copy link** and share the full pinned link (`https://<relay>/i/<token>#a=<account>&o=<offer_sha256>` or `haydn://invite/<token>#a=...&o=...`).
3. **Phone B (Bob):** Tap a `haydn://invite/...` link directly (opens Haydn automatically), OR open/paste the full `https://.../i/<token>#a=...&o=...` link in Onboarding or the Invites sheet → enter name + short hello (`<= 512 B`) → tap **Continue & send hello**.
4. **Phone A:** Tap **Requests (1)** → **Accept** → creates real `CoppiceOwner` + `FixedAccounts::direct` PQ DM and completes Coppice bootstrap/inventory admission automatically during sync.
5. **Exchange encrypted messages:** Send text, hold a message to react, reply, save its file or hide it on this phone. Tap the microphone for a voice note, which can be paused, resumed and heard before it is sent. Tap **+** to attach an encrypted photo or file.
6. **Recovery words:** After the first confirmed two-way exchange, tap **Save recovery words** above the chat list to see and save your 24 words (`FLAG_SECURE` active). Then read **You → Who can see what?**.
