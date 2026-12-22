# Haydn

Open-source (AGPL-3.0) post-quantum private messenger built on **Quilibrium** and **`QuilibriumNetwork/coppice-client`**.

> **Start here for a new session:** read [docs/START-HERE.md](docs/START-HERE.md) and [docs/HAYDN-UNIFIED-PLAN.md](docs/HAYDN-UNIFIED-PLAN.md).

## Repository Layout

```text
haydn/
├── AGENTS.md / CLAUDE.md         # Agent project assignment, clean-room & engineering rules
├── docs/
│   ├── START-HERE.md             # Fresh-session orientation & immediate P0 checklist
│   ├── HAYDN-UNIFIED-PLAN.md     # Single source of truth: product, crypto, privacy, accessibility, UI, beta roadmap
│   ├── plan-stepup-codex.md      # Deep UX, accessibility & privacy review
│   ├── private-chat-quil-client-spec.md  # Verified Quilibrium node wire spec (TCP 8340, PQNoise, Dispatch)
│   ├── private-chat-spikes.md    # Historical spike measurements & local toolchain setup
│   ├── design/                   # Locked Material 3 Expressive UI reference renders
│   └── archive/                  # Historical November planning drafts (reference only)
├── mobile/                       # Android Jetpack Compose app (Material 3 Expressive 1.5.0 + Dynamic Color)
│   ├── designSystem/             # Locked Haydn UI (`chat.haydn.ui.haydn`), Paparazzi & WCAG contrast tests
│   └── androidApp/               # Android app entrypoint (ready to wire into `haydn-core` + `coppice-mobile`)
├── core/                         # Rust `haydn-core` workspace (P0: `coppice-client` + Quilibrium light client)
├── web/                          # Linked PC browser PWA (React + TypeScript + Vite + WASM worker, gated on seed-free pairing)
└── services/                     # Wake-up relay, day-6 custody / bridge, static invite landing page
```

## Building & Testing the Android UI

Requires **JDK 21** (Android Studio JBR) and Android SDK 36:

```powershell
cd mobile
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio1\jbr"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# Run WCAG AA contrast tests & Paparazzi screenshot verification
.\gradlew.bat :designSystem:testDebugUnitTest :androidApp:compileDebugKotlin --no-daemon

# Re-record Paparazzi PNG snapshots after intentional UI changes
.\gradlew.bat :designSystem:recordPaparazziDebug --no-daemon
```
