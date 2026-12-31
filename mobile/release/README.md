# Releasing the app

1. Once, with the scripts in `services/haydn-node/release` of the servers' repository:
   - `make-key.sh ~/haydn-keys` makes the release key, and `make-android-key.sh ~/haydn-keys` Android's signing key. Both are files locked with a password.
   - `copy-keys.sh ~/haydn-keys /Volumes/USB1 /Volumes/USB2` copies them to USB sticks. Keep those in different places. Without these keys nobody can ever update again.
   - `key-to-yubikey.sh ~/haydn-keys/release.key` puts the release key on a YubiKey. After that, delete `release.key` from this computer. Android's own tools need their key as a file, so `haydn.p12` stays.
2. Copy `settings.example` to a place outside this repository and fill it in.
3. Make the signed list of servers with `list.sh`, also from there. Two of its three signers have to sign. New users start with the first three servers of different operators on it, so put servers with the most room first. At least one server has to belong to somebody else and pass requests on, or the release stops: with only ours in between, we would see both the IP address and the chat.
   `SERVERS` in the settings is built into the app: that address is asked for updates and new lists too, through the phone's own servers. When all of those are gone, the app offers to ask it directly. Name at least one that is none of the servers on the list, on another domain and best at another provider. It has to be a full Haydn server, a small one is enough: a plain web host can't send the app in the pieces that phones ask for.
4. Build the libraries for encryption, for Quilibrium and for writing photos, which aren't in the repository. They need Rust and Android's NDK. Do it again whenever something in `core` has changed:

       git submodule update --init
       rustup target add aarch64-linux-android
       core/scripts/build_android_coppice.sh arm64-v8a
       core/scripts/build_android_quil.sh arm64-v8a
       core/scripts/build_android_photo.sh arm64-v8a

   The scripts note what the libraries were built from in the files `built-from`, `quil-built-from` and `photo-built-from` next to them. The release script stops if that isn't `core` as it is now, or if a library was changed since.
5. Commit everything, then run:

       mobile/release/release.sh ~/haydn-keys/settings 0.3.0 "What is new, in a sentence or two."

   The very first release needs `FIRST_VERSION_CODE=1` in front of that line. Later ones take their number from the folder `OUT`, so keep a copy of it: without it, the script stops instead of starting again at 1.

It builds the shrunk app, signs it, writes the signed file `latest.json` and the download page, and copies them with the signed list of servers to the servers in `PUBLISH_TO`. The spare one belongs there too. The app itself goes first and `latest.json` last, so a phone never hears about a release that isn't there yet.

Before it builds, it lets the app's own code check the list of servers. Every try takes a new number, so numbers can be missing. If something goes wrong, correct what the message says and run it again.

`mobile/release/test.sh` tests the script itself in a few seconds. It builds and sends nothing.

After the first release, put the certificate that the script names under "Check your download" in the repository's `README.md`. It has to be somewhere else than on the download page, or whoever breaks into that could change both.

**Try the shrunk app before every release.** Shrinking can remove code that is only reached by name, and that only shows on a phone. `-Phaydn.shrinkDebug=true` shrinks the test build in the same way, so the tests in `mobile-tests` can run on it, all but `9-update`, which has to change the app's files.

For Google Play, build with `-Phaydn.updater=false`. The app then never looks for updates and doesn't ask for the permission to install apps.

## Crash reports

With `CRASH_REPORTS` and `CRASH_THROUGH` in the settings, the app asks after a crash whether it may send a report. The first is the server that keeps them, with `CRASH_REPORTS=1` in its `.env`. The second passes them on, so the first never sees who sent one.

On the server, `docker compose exec haydn-relay haydn-relay crashes` lists them, and with the letters in front of a crash it shows its last reports. A release shortens names, so save that text on this computer and let Android's own tool put them back. `names-NUMBER.txt.gz` in `OUT` belongs to the release with that number, which stands in brackets after the version:

    gzip -dk ~/haydn-releases/names-12.txt.gz
    $ANDROID_HOME/cmdline-tools/latest/bin/retrace ~/haydn-releases/names-12.txt report.txt
