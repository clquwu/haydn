# Haydn

Open-source (AGPL-3.0) private messenger. Its messages have post-quantum encryption from **`QuilibriumNetwork/coppice-client`**, in [our own version](core/COPPICE-PIN.md) with fixes that are public pull requests there; [calls and username requests don't yet](docs/PRIVACY.md#computers-of-the-future). The goal is to rely on the Quilibrium network as much as possible, and to use Haydn servers only for what it can't do. [That part](docs/START-HERE.md#messages-over-quilibrium) works in test builds on private nodes, and isn't released: today, messages go through Haydn servers, which anybody can run.

> **Start here for a new session:** read [docs/START-HERE.md](docs/START-HERE.md) and [docs/HAYDN-UNIFIED-PLAN.md](docs/HAYDN-UNIFIED-PLAN.md).

## Repository Layout

```text
haydn/
├── AGENTS.md / CLAUDE.md   # Project rules
├── docs/                   # Product plan, feature tracker, quickstart, what is still untested, design renders
├── mobile/                 # Android app: designSystem/ (UI), shared/ (Kotlin Multiplatform engine), androidApp/
├── mobile-tests/           # Mobilewright tests that drive two or three emulators
├── web/                    # Linked browser, not in the first version
└── core/                   # Pinned Coppice SDK, delivery over Quilibrium, and the scripts that build both
```

The relay, the Space hub and everything to run them are in the separate **haydn-nodes** repository. The tests
expect it next to this folder (`../haydn-nodes`), or set `HAYDN_BIN` to the folder with the built servers.

## Building & Testing the Android UI

Requires **JDK 21** (Android Studio JBR), Android SDK Platform 37.0 and the Coppice SDK (`git submodule update --init`):

```powershell
cd mobile
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio1\jbr"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# Run the WCAG AA contrast tests, render every screen once and compile the app
.\gradlew.bat :designSystem:testDebugUnitTest :androidApp:compileDebugKotlin --no-daemon

# To compare the screens before and after a change: record them, make the change, then verify.
# The pictures stay on your computer.
.\gradlew.bat :designSystem:recordPaparazziDebug --no-daemon
.\gradlew.bat :designSystem:verifyPaparazziDebug --no-daemon
```

## Check your download

Every version of the app is signed with the same certificate. This is its SHA-256, so that you don't have to believe the website that you got the app from:

> Not released yet.

Compare it with what `apksigner verify --print-certs` (part of Android's build tools) says about your file.

## Privacy

[What Haydn knows about you](docs/PRIVACY.md), including what servers can still see.

## License

AGPL-3.0, see [LICENSE](LICENSE). The Coppice SDK in `core/` has its own license, MIT or Apache-2.0.
