# Coppice SDK

- `vendor/coppice-client`: `QuilibriumNetwork/coppice-client` as a submodule, pinned in [COPPICE-PIN.md](COPPICE-PIN.md).
- `scripts/build_android_coppice.sh` (`.ps1` on Windows): builds the Android libraries.
- `scripts/build_web_coppice.sh`: builds the browser module into `web/vendor`.
- `scripts/verify_coppice_pin.py`: checks the pinned commit and its files.

haydn-nodes pins the same commit. **Move both pins together**, because the app and the servers exchange SDK data.
