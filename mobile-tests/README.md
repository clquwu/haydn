# Phone tests

These tests drive the real app on two or three Android emulators, against real Haydn servers that run on your computer. They tap, type and read the screen like a person does. [Mobilewright](https://www.npmjs.com/package/mobilewright) is the tool behind them.

Nothing here talks to the live servers, and real phones are left alone.

## What you need

- A Mac with an ARM chip. The tests ran on one with an M4. Each of the first two emulators takes 2 GB of memory, the third 1.5 GB.
- Free disk space: about 20 GB for the three emulators, 11 GB for the Android SDK, and room for the builds of app and servers.
- Node, Python 3, OpenSSL and Java 21. `brew install coturn` for calls.
- The Android SDK with the command-line tools, the emulator and these two images:
  - `system-images;android-35;default;arm64-v8a` for the first phone (Alice). It gives root, which some tests need.
  - `system-images;android-36;google_apis_playstore;arm64-v8a` for the second (Bob) and the third (Carol).
- The servers. They are in another repository, `haydn-nodes`, expected next to this one. Build them there with `cargo build --release`, or say in `HAYDN_BIN` which folder has `haydn-relay` and `haydn-space-node`. App and servers have to fit together: after a change of the protocol, build both again.

If your Android SDK isn't in `~/Library/Android/sdk`, set `ANDROID_HOME`. If Java 21 isn't the one from Homebrew, set `JAVA_HOME`.

## First run

```sh
cd mobile-tests
npm install
scripts/build-app.sh all      # three test apps, into .run/apps
scripts/set.sh 1-             # makes the emulators, starts everything, and tests the first chat
```

The first start takes a few minutes, because it makes the emulators. If the four tests of `1-chat` pass, everything works.

## Running tests

| What | How |
|---|---|
| One set from the list | `scripts/set.sh spaces1` |
| Several sets | `scripts/sets.sh spaces1 calls files1` |
| All sets, more than a day | `scripts/sets.sh` |
| All that didn't pass yet with this app | `NEW=yes scripts/sets.sh` |
| Some test files of your choice | `scripts/set.sh https 1- 2-basics` |
| Another file on the phones as they are | `FRESH=no scripts/set.sh https 2-notes` |
| Only the emulators and servers, to try something by hand | `scripts/two-phones.sh up`, and `down` afterwards |

[scripts/sets.txt](scripts/sets.txt) lists all sets. What `https`, `list`, `third` and the other words in it mean is at the top of [scripts/set.sh](scripts/set.sh).

After a change in the app, run `scripts/build-app.sh all` again. The tests always take the app from `.run/apps`, never the newest code by themselves.

**What came out** is in `.run/results`:
- `NAME.log`: everything the set printed. The last line says `PASSED` or `FAILED`, and the second one which app and servers it ran with.
- `NAME/`: for each test that failed, a picture of every phone, the texts on its screen, and its log.
- `all.log`: a summary of all sets.

A pass only counts for the version of the app that it ran with. Before a release, every set runs once on the same commit.

## Rules about the order

1. **Most files need the ones before them.** `1-chat` makes the accounts and the chat between Alice and Bob. `4-groups-spaces` makes a group and a Space. The first lines of each file say what it needs, and `sets.txt` has them in the right order.
2. **Don't run `mobilewright test` for everything at once.** Some files empty the phones, and the files after them would find nothing.
3. **One set at a time.** `set.sh` waits if another one is on.
4. **If `1-chat` fails, nothing after it means anything.** The set stops there.
5. **Don't change a file under `tests/` while a set uses it,** and don't build the servers in the middle of a set.
6. **No heavy builds beside `restart`, `shortuse` or anything that measures time.** The others can stand it.

## With and without a server in between

On real phones, the app never asks our two servers directly. A third one passes everything on, so that nobody sees both who asks and what for. The sets with `https` work like that: three relays, a made-up certificate and a made-up signed list. At the end they check that no phone asked one of our two servers directly, and fail if one did.

Sets without `https` ask the servers directly over http. That is simpler, but not what people have. A few tests need it, because they stop servers in ways that the other setup can't.

The keys for this are made on your computer by [scripts/https/keys.sh](scripts/https/keys.sh) and stay in `.run/keys`. They protect nothing.

## Special files in the test app

A debug build looks for some files in its own folder, so that a test doesn't have to wait for hours. `two-phones.sh` puts `records-soon` on every phone: what usually happens at a random time in the next hours then happens at once. A test that is about these waits takes the file away.

- `files/sound-always`: disables WebRTC DTX (`usedtx=0`) so mute tests can tell unmuted audio from silence even on `-no-audio` emulators.
- `files/saves-due`: forces periodic backup/record saves to become due immediately (used by `9-short-uses` / restore tests).
- `files/address-servers`: overrides the relay URLs for address-list / server-list tests without changing saved account data.
- `files/contacts-extra`: adds made-up contacts the next time **Sync contact list now** is tapped, to test saving and restoring a list with several parts (used by `9-long-list`).

## Tests that need more than this

They are skipped, or their set doesn't start, until you give them what they need.

| Test | What it needs |
|---|---|
| `5-videos`, `5-videos-turned`, one in `5-parts` | A folder `.run/videos` with the videos that the first lines of `5-videos` describe |
| `9-many-photos`, `9-slow-photo`, `9-old-android` | A folder `.run/photos` with ten photos, `many1.jpg` to `many10.jpg` |
| `9-harmful-photos` | A folder with broken and huge pictures in `HAYDN_HARMFUL`, and an app on Bob's phone that sends them without looking |
| `5-quilibrium`, `9-new-chat`, `9-account-news`, `5-calls-without-servers`, `9-weeks-without-servers`, `three-group-nodes` | Three private Quilibrium nodes on this computer, in `HAYDN_QUIL_NODES`, and their process numbers in `HAYDN_QUIL_PIDS` |
| `9-silent-server`, `5-held-up` | Relays built with `--features lying-relay`, in `HAYDN_BIN`, and `HAYDN_HOLDS=yes` |
| `three-attacks` | `scripts/build-app.sh attacker`, then the set `attack`. To see that the test notices something, build `fault` and run `scripts/set.sh third attack fault three-attacks`: its first test then has to fail |
| `9-update`, `9-crash-reports`, `9-old-account`, `9-traffic` | Builds or servers of their own, see the first lines of each |
| `9-fingerprint` | Runs alone. It takes the screen lock of Bob's phone away |
| `real-phone`, `real-group-size` | A real phone, by hand, with its owner beside it. See their first lines |
| `5-quilibrium-public` | **Only with the owner's approval.** It uses nodes of other people |
| `older-app`, `older-invite`, `upgraded` | Two versions of the app. They don't matter before the first release |

An older Android as the first phone: `HAYDN_PHONE_A=haydn_28 HAYDN_AVD_IMAGE='system-images;android-28;default;arm64-v8a' scripts/set.sh 1- 2-basics`.

## Known faults of the tools

These look like faults of the app, but aren't.

- **An emulator hangs after a few hours**, mostly the one with Android 16. `set.sh` starts each one again after 90 minutes, or when it doesn't answer.
- **An emulator says it is connected, but nothing gets out.** Turning flight mode on and off repairs it, and `set.sh` does that too.
- **Every test suddenly waits for nothing.** Mobilewright's helper on the phone keeps Android's only connection for reading the screen. `unstick.sh` runs next to every set and ends the helper, which then starts again.
- **Two emulators don't find each other for direct calls and files** the way two real phones do. Most calls go over the local TURN server, and tests about direct files tell the app where to look.
- **Mobilewright's `expect` can't do everything that Playwright's can.** `toPass` doesn't exist. Use `expect.poll`. There is no type check that would tell you, so try a changed helper with `scripts/set.sh 1-` before you start many sets.
- **It can't use two fingers**, so nobody tests zooming with two fingers.
- **The PIN question belongs to Android, not to Haydn.** The tests type the PIN (1234) with `enterPin`.
- **Android 12 to 14 can't show everything about keys:** some tests about phones without a screen lock are skipped there.
- **Android 9's emulator** crashes when it should make a video smaller, for every app.
- **A set gets stuck on "Port … is already in use".** Something else on the computer uses it, or a set was cut off. `scripts/two-phones.sh servers-off` stops ours.
- **"A real phone is visible".** The tests stop by themselves when one is connected and visible to them. Unplug it.

## When a test fails

1. Look at the pictures and texts in `.run/results/NAME/`. Often the screen shows at once what happened.
2. Look at the log of the phone. These tags help: `HaydnWho` (which server was asked for what), `HaydnAccounts` and `HaydnSdk` (keys and accounts), `HaydnQuilibrium`, `AndroidRuntime` (crashes).
3. Decide whether it is the app or the test. A test that is only too impatient is a fault of the test, but first find out why it took so long.
4. Run it once more alone: `scripts/set.sh https 1- THE-FILE`. If it passes now, say so. Don't call it passed without knowing why it failed.

Logs and pictures can contain accounts and texts of the tests. Never run them with your own account, and don't put logs into the repository.

What isn't tested yet is in [docs/UNTESTED.md](../docs/UNTESTED.md).
