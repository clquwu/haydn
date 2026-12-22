# Haydn — Pinned `coppice-client` & Identity Namespace

**Date:** 2026-12-22  
**Upstream repository:** `https://github.com/QuilibriumNetwork/coppice-client`  
**Submodule path:** `core/vendor/coppice-client`  
**Pinned commit SHA:** `d26be6f1afd5a7af7481944aa139d56d29eb9b80`  
**License:** `MIT OR Apache-2.0` (vendored liboqs algorithm sources unchanged)

## Engine Origin Verification
Verified against `core/vendor/coppice-client/engine-origin.json` (LF checkout):
- **392** original pinned engine files matched SHA-256
- **33** documented integration edits matched `EXPECTED_CHANGES`
- **9** documented additions matched `EXPECTED_ADDITIONS`
- **0** unexpected modifications; vendored PQClean `NTRU-HPS-2048-677` and `Falcon-padded-512` sources unchanged.

## Frozen Haydn Identity Namespace & Deployment IDs
These values are permanently frozen before any beta or pilot accounts are created:

| Constant | Value | Derivation / Notes |
|---|---|---|
| `HAYDN_IDENTITY_NAMESPACE` | `chat.haydn.account.v1` | ASCII (`<= 64` bytes, `[A-Za-z0-9.-_]`), domain-separated from Quorum (`quorum.account.v2`). |
| `HAYDN_DEPLOYMENT_BETA_V1` | `ba3ba07ff2d7a05eb3dc5db259451a82a20d00ac9a3eeed3980d1cef3ec8fb80` | `SHA-256("chat.haydn.deployment.beta.v1")` — 32-byte non-zero deployment ID for Android Closed Beta. |
| `HAYDN_DEPLOYMENT_LOCAL_TEST_V1` | `32044e5067ae91358445c5c24874ee58ab925d492505f52fadaf4667bb7c1129` | `SHA-256("chat.haydn.deployment.local-test.v1")` — isolated 32-byte deployment ID for automated and local tests. |

## Android Build Target
- **Minimum Android API:** `28` (required by `org.coppice.client.CoppiceKeyStore` / `SealedKeyStore`).
- **ABIs:** `arm64-v8a` (real phones) and `x86_64` (Android emulators).
- **Native artifacts:** `libcoppice_mobile.so` (Rust `coppice-mobile` cdylib) + `libcoppice_mobile_jni.so` (C11 JNI bridge linked against `libcoppice_mobile.so` with 16 KiB ELF page alignment).
