# Coppice SDK

- `vendor/coppice-client`: our version of `QuilibriumNetwork/coppice-client` as a submodule: upstream plus our open pull requests, listed and pinned in [COPPICE-PIN.md](COPPICE-PIN.md).
- `scripts/build_android_coppice.sh` (`.ps1` on Windows): builds the Android libraries.
- `haydn-quil-client`, `haydn-quil-delivery`: carry chats over Quilibrium, see [START-HERE](../docs/START-HERE.md#messages-over-quilibrium).
- `scripts/build_android_quil.sh`: builds their Android library.
- `scripts/build_web_coppice.sh`: builds the browser module into `web/vendor`.
- `scripts/verify_coppice_pin.py`: checks the pinned commit and its files.

haydn-nodes pins the same commit. **Move both pins together**, because the app and the servers exchange SDK data.
