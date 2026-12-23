# Releasing the app

1. Once, with the scripts in `services/haydn-node/release` of the servers' repository:
   - `make-key.sh ~/haydn-keys` makes the release key, and `make-android-key.sh ~/haydn-keys` Android's signing key. Both are files locked with a password.
   - `copy-keys.sh ~/haydn-keys /Volumes/USB1 /Volumes/USB2` copies them to USB sticks. Keep those in different places. Without these keys nobody can ever update again.
   - `key-to-yubikey.sh ~/haydn-keys/release.key` puts the release key on a YubiKey. After that, delete `release.key` from this computer. Android's own tools need their key as a file, so `haydn.p12` stays.
2. Copy `settings.example` to a place outside this repository and fill it in.
3. Make the signed list of servers with `list.sh`, also from there. Two of its three signers have to sign. New users start with the first three servers on it, so put servers with the most room first.
   `SERVERS` in the settings is built into the app: these servers are asked for updates and new lists too, even by phones whose own servers are all gone. Name at least one on another domain.
4. Commit everything, then run:

       mobile/release/release.sh ~/haydn-keys/settings 0.3.0 "What is new, in a sentence or two."

It builds the shrunk app, signs it, writes the signed file `latest.json` and the download page, and copies them to your servers. The app itself goes first and `latest.json` last, so a phone never hears about a release that isn't there yet.

Before it builds, it lets the app's own code check the list of servers. Every try takes a new number, so numbers can be missing. If something goes wrong, correct what the message says and run it again.

`mobile/release/test.sh` tests the script itself in a few seconds. It builds and sends nothing.

**Try the shrunk app before every release.** Shrinking can remove code that is only reached by name, and that only shows on a phone. `-Phaydn.shrinkDebug=true` shrinks the test build in the same way, so the tests in `mobile-tests` can run on it.

For Google Play, build with `-Phaydn.updater=false`. The app then never looks for updates and doesn't ask for the permission to install apps.
