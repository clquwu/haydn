# Haydn — Pinned `coppice-client` & Identity Namespace

**Date:** 2026-12-31  
**Upstream repository:** `https://github.com/QuilibriumNetwork/coppice-client`  
**Our version:** branch `haydn` of `https://github.com/clquwu/coppice-client`, see below  
**Submodule path:** `core/vendor/coppice-client`  
**Pinned commit SHA:** `aa214d96b61fe144b857123178cd452ae01c87c6`  
**License:** `MIT OR Apache-2.0` (vendored liboqs algorithm sources unchanged)

## Our version
Upstream `d26be6f` plus all of our open pull requests, each merged as it is there. Haydn doesn't wait until upstream takes them.

| Pull request | What it changes |
|---|---|
| [#7](https://github.com/QuilibriumNetwork/coppice-client/pull/7) | Introduction offers tolerate clocks that differ by up to five minutes |
| [#8](https://github.com/QuilibriumNetwork/coppice-client/pull/8) | `retained_eras` and `forget_era` for apps |
| [#9](https://github.com/QuilibriumNetwork/coppice-client/pull/9) | Newer `serde_json`, and a repaired engine origin check |
| [#10](https://github.com/QuilibriumNetwork/coppice-client/pull/10) | Saving no longer reads the whole message table |
| [#11](https://github.com/QuilibriumNetwork/coppice-client/pull/11) | Shrinking an Android app keeps the callbacks |
| [#12](https://github.com/QuilibriumNetwork/coppice-client/pull/12) | `tick` for apps, and a poll that finds nothing saves nothing |
| [#13](https://github.com/QuilibriumNetwork/coppice-client/pull/13) | The queue of waiting records is only copied when something leaves it |
| [#14](https://github.com/QuilibriumNetwork/coppice-client/pull/14) | Records that can never apply are rejected |
| [#15](https://github.com/QuilibriumNetwork/coppice-client/pull/15) | A full cache of dependencies starts over |
| [#16](https://github.com/QuilibriumNetwork/coppice-client/pull/16) | A lookup with too many matches still answers |
| [#17](https://github.com/QuilibriumNetwork/coppice-client/pull/17) | A long outbox is uploaded in parts |
| [#18](https://github.com/QuilibriumNetwork/coppice-client/pull/18) | A server that keeps renaming its message list can't stop a chat |
| [#19](https://github.com/QuilibriumNetwork/coppice-client/pull/19) | `skip_missing`: a chat goes on after more than 256 lost messages |
| [#20](https://github.com/QuilibriumNetwork/coppice-client/pull/20) | Chat requests work again after a wrong clock was corrected |
| [#21](https://github.com/QuilibriumNetwork/coppice-client/pull/21) | Owners can approve changes again after a wrong clock was corrected |
| [#22](https://github.com/QuilibriumNetwork/coppice-client/pull/22) | 32 messages per round, and a page cut by its size isn't taken for the last |
| [#23](https://github.com/QuilibriumNetwork/coppice-client/pull/23) | A server that takes no uploads doesn't stop new messages from being read |
| [#24](https://github.com/QuilibriumNetwork/coppice-client/pull/24) | Upload records together where the host takes that |
| [#25](https://github.com/QuilibriumNetwork/coppice-client/pull/25) | Let Android apps forget unwrapped sealed-store keys on lock |

**A new fix** goes into its own branch and pull request for upstream, and is merged into `haydn`. **When upstream moves on**, merge its `master` into `haydn`. In both cases update the commit here and in `core/scripts/verify_coppice_pin.py`, in both repositories.

## Engine Origin Verification
Verified against `core/vendor/coppice-client/engine-origin.json` (LF checkout):
- **392** original pinned engine files matched SHA-256
- **39** documented integration edits matched `EXPECTED_CHANGES`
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
