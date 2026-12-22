# Haydn — Agent Project Assignment & Engineering Rules

Read `docs/START-HERE.md` and `docs/HAYDN-UNIFIED-PLAN.md` before proposing plans or writing code.

## 1. Mission & Current Assignment
Build **Haydn**, an open-source (AGPL-3.0), post-quantum private messenger on Quilibrium that ordinary people can reply to in under 2 minutes without giving a phone number or sitting through a 24-word exam.

- **Current phase:** **P0 Technical Gate** (`coppice-client` pin + `coppice-mobile` Android `arm64-v8a` build + `haydn-core` checked DM/crash-safe outbox + Dispatch vs. Coppice-relay conformance spike).
- **Do not jump ahead** to calls, web PWA, or cosmetic rewrites before P0 passes.

- **Two repositories:** `haydn` holds the apps (`mobile/`, `web/`, `mobile-tests/`). `haydn-nodes` holds the servers. A change to the protocol between them needs both, and both pin the same `coppice-client` commit.

## 2. Hard Product & Architecture Rules
1. **Use `QuilibriumNetwork/coppice-client` directly** (dual MIT/Apache-2.0, shipped 2026-11-27). Do NOT build custom MLS or custom parallel ML-DSA/ML-KEM account identity stacks.
2. **One SDK writer per protected store** (serialized off the UI thread). Use official `coppice-mobile` JNI/Swift bindings and WASM worker — never wrap a second SDK instance through UniFFI.
3. **Honesty flag (`privacyClaims`):** Never display encryption/privacy claims on any build or screen path that is still using dummy/unencrypted payloads.
4. **No user payments, no phone numbers, no files on Quilibrium, no unconditional central company parking.**
5. **No silent group recreation on owner loss** and **no silent fallback from protected routing to direct IP**.
6. **Keep the 24-word seed off the browser** (browser linking is gated on seed-free phone authorization).
7. **Accessibility is a release gate:** TalkBack semantics, 48×48dp targets, 200% font scale reflow, WCAG AA contrast (`>= 4.5:1` text, `>= 3.0:1` UI), plain language without crypto jargon.

## 3. Locked Android UI Rules (`mobile/designSystem`)
- **Theme:** `HaydnTheme` (`chat.haydn.ui.haydn`) using **Material 3 Expressive (`material3:1.5.0`)** + **Android 12+ Dynamic Phone Color** (`dynamicDarkColorScheme` / `dynamicLightColorScheme`) with neutral cool-graphite fallback (never hardcode green or iOS glass/rims).
- **Fonts:** Bundled `DM Sans` + `JetBrains Mono` in `mobile/designSystem/src/main/res/font/`.
- **Layout:** Lumen base + Koto `Unread`/`Earlier` inbox grouping + `HorizontalFloatingToolbar` + FAB + floating pill composer (with Attach, tap-to-record Voice Note Mic, Send) + 3×8 tap-to-reveal recovery grid + `My card` + 15-pill linked devices bar.
- **Verification:** Run `:designSystem:testDebugUnitTest` (WCAG contrast + Paparazzi) and `:androidApp:compileDebugKotlin` with **JDK 21** (`C:\Program Files\Android\Android Studio1\jbr`) after every UI change.

## 4. Clean-Room & Safety Rules (Mandatory)
- **Never copy AGPL/GPL code from Quorum** (`quorum-desktop` / `quorum-mobile`); architectural reference only.
- **Never read, port, or summarize Klearu's source code.**
- **Never send traffic to public networks (mainnet Quilibrium, public relays, Sia) without explicit user approval.**
- **Security-sensitive code** (keys, encryption, identity, linking, crash-safe send journals, network auth) must be reviewed line by line with tests before shipping.
- When invoking Claude Code (`claude`), always use the main **Opus** model only and do **not** run Gemini as a secondary judge/reviewer.
