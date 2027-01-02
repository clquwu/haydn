#!/usr/bin/env bash
# set.sh NAME                 one set of phone tests from sets.txt
# set.sh [MODE...] TEST...    these test files, in this order, for example: set.sh https 1- 2-basics
# Starts with new servers and new accounts, unless FRESH=no. One set at a time: they share the phones.
# Modes, in any order:
#   https       as on real phones, with a server in between (needs build-app.sh https)
#   list        the app that trusts a made-up signed list (needs build-app.sh list)
#   listserver  like list, with one more relay on 8795 that serves a signed list
#   third       a third phone, only for this set
#   attack      with the app that breaks the rules (needs build-app.sh attacker). With fault or keyfault, a test has to FAIL, see attacks.py
#   quil        over your own private Quilibrium nodes: HAYDN_QUIL_NODES="address peer-id,…" and HAYDN_QUIL_PIDS="…"
#   NAME=VALUE  a setting for the tests or the servers
# Results: .run/results/NAME.log, and for each failure screenshots, texts and logs of the phones in .run/results/NAME/
# Ends with 0 if all passed, 1 if a test failed, 3 if the set could not start.
set -uo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"; cd "$here"
run="$here/.run"; results="$run/results"; mkdir -p "$results"
[ $# -gt 0 ] || { sed -n '2,15s/^# //p' "$0"; exit 2; }

name="$1"
line="$(grep -E "^$1 " scripts/sets.txt || true)"
# shellcheck disable=SC2086
if [ -n "$line" ]; then set -- $line; shift; else name=own; fi
app=usual; mode_https=no; mode_third=no; mode_server=no; mode_quil=no
while [ $# -gt 0 ]; do
    case "$1" in
        https) mode_https=yes; app=https ;;
        list) app=list ;;
        listserver) app=list; mode_server=yes ;;
        third) mode_third=yes ;;
        attack) export HAYDN_ATTACKER_APK="$run/apps/attacker.apk" HAYDN_USUAL_APK="$run/apps/usual.apk" ;;
        fault | keyfault) app=$1 ;;
        quil) mode_quil=yes ;;
        [A-Z]*=*) export "${1?}" ;;
        *) break ;;
    esac
    shift
done
[ $# -gt 0 ] || { echo "Which tests?" >&2; exit 2; }
say() { echo "$*" | tee -a "$results/$name.log"; }
stop() { say "NOT STARTED: $*"; exit 3; }

# One at a time.
lock="$run/set.lock"
until mkdir "$lock" 2>/dev/null; do
    pid="$(cat "$lock/pid" 2>/dev/null || true)"
    if [ -n "$pid" ] && ! kill -0 "$pid" 2>/dev/null; then rm -f "$lock/pid"; rmdir "$lock" 2>/dev/null; continue; fi
    echo "Another set is on (${pid:-just starting}), waiting"; sleep 20
done
echo $$ >"$lock/pid"
helpers=()
end() {
    [ ${#helpers[@]} = 0 ] || kill "${helpers[@]}" 2>/dev/null
    [ $mode_third = no ] || bash scripts/two-phones.sh third-off
    rm -f "$lock/pid"; rmdir "$lock" 2>/dev/null
}
trap end EXIT; trap 'exit 130' INT TERM

: >"$results/$name.log"; rm -rf "${results:?}/$name"; mkdir -p "$results/$name"
# shellcheck disable=SC1091
. scripts/env.sh || stop "no adb"
# Android 15, and an image that gives root, which some tests need. The second phone has Android 16 with Google Play.
export HAYDN_PHONE_A="${HAYDN_PHONE_A:-haydn_35}" HAYDN_AVD_IMAGE="${HAYDN_AVD_IMAGE:-system-images;android-35;default;arm64-v8a}"
export HAYDN_KEYS="${HAYDN_KEYS:-$run/keys}" HAYDN_HTTPS=$mode_https
export HAYDN_APK="${HAYDN_APK:-$run/apps/$app.apk}"
[ -s "$HAYDN_APK" ] || stop "no app. First: scripts/build-app.sh $app"
export HAYDN_BIN="${HAYDN_BIN:-$here/../../haydn-nodes/target/release}"
[ -x "$HAYDN_BIN/haydn-relay" ] && [ -x "$HAYDN_BIN/haydn-space-node" ] || stop "no servers in $HAYDN_BIN. Build them in haydn-nodes, or set HAYDN_BIN"
[ $mode_third = no ] || export HAYDN_PHONE_C=haydn_c
# Files that aren't in the repository, see README.md. Without them, their tests are skipped.
[ ! -d "$run/videos" ] || export HAYDN_VIDEOS="${HAYDN_VIDEOS:-$run/videos}"
[ ! -d "$run/photos" ] || export HAYDN_MANY="${HAYDN_MANY:-$run/photos}"
[ -z "${HAYDN_ATTACKER_APK:-}" ] || [ -s "$HAYDN_ATTACKER_APK" ] || stop "no app that breaks the rules. First: scripts/build-app.sh attacker"
[ $app != list ] || export HAYDN_LIST_KEYS="$HAYDN_KEYS" HAYDN_KEEP_SERVERS=yes
if [ $mode_https = yes ]; then
    bash scripts/https/keys.sh "$HAYDN_KEYS"
    export HAYDN_LOCAL_HTTPS=yes HAYDN_LIST_XML="$run/list.xml" NODE_EXTRA_CA_CERTS="$HAYDN_KEYS/ca.pem"
    export HAYDN_RELAY_URL="https://10.0.2.2:8787, https://10.0.2.2:8791" HAYDN_HUB_URL=https://10.0.2.2:8788 HAYDN_HUB2_URL=https://10.0.2.2:8789
fi
if [ $mode_quil = yes ]; then
    [ -n "${HAYDN_QUIL_NODES:-}" ] && [ -n "${HAYDN_QUIL_PIDS:-}" ] || stop "HAYDN_QUIL_NODES and HAYDN_QUIL_PIDS are not set"
fi
for test in "$@"; do
    # All of it first: when grep stops reading early, the list fails, and with pipefail the test would count as missing.
    list="$(npx mobilewright test --list "$test" 2>&1 || true)"
    grep -qE "Total: [1-9]" <<<"$list" || { tail -15 <<<"$list" | tee -a "$results/$name.log"; stop "no test is called $test, or it can't be read, see above"; }
done

say "SET $name: $*"
say "APP $app.apk, $(cat "$run/apps/$app.txt" 2>/dev/null || shasum "$HAYDN_APK" | cut -c1-8). SERVERS $HAYDN_BIN"
bash scripts/two-phones.sh fresh 2>&1 | tee -a "$results/$name.log"
if [ "${FRESH:-yes}" = yes ]; then
    bash scripts/two-phones.sh up >"$run/up.log" 2>&1 || { tail -5 "$run/up.log"; stop "no fresh start, see .run/up.log"; }
else
    bash scripts/two-phones.sh boot >"$run/up.log" 2>&1 || stop "the emulators do not start, see .run/up.log"
fi
if [ $mode_third = yes ]; then bash scripts/two-phones.sh third >"$run/third.log" 2>&1 || stop "no third phone, see .run/third.log"; fi
if [ $mode_server = yes ]; then
    export HAYDN_RELEASES="$run/releases"; mkdir -p "$HAYDN_RELEASES"
    HAYDN_MIN_FREE_DISK_MB=300 HAYDN_RELEASES_DIR="$HAYDN_RELEASES" "$HAYDN_BIN/haydn-relay" --listen 127.0.0.1:8795 \
        --public-origin http://10.0.2.2:8795 --data-dir "$run/relay-list-data" --operator Haydn-Test-list >"$run/relay-list.log" 2>&1 & helpers+=($!)
fi
bash scripts/unstick.sh >"$run/unstick.log" 2>&1 & helpers+=($!)

# Every phone really has this app: an install can fail without a word.
want="$(shasum "$HAYDN_APK" | cut -c1-40)"
for port in 5570 5572 $([ $mode_third = no ] || echo 5574); do
    [ "${FRESH:-yes}" = yes ] || adb -s "emulator-$port" install -r -d "$HAYDN_APK" >/dev/null
    path="$(adb -s "emulator-$port" shell pm path chat.haydn.app | tr -d '\r' | sed 's/package://' | head -1)"
    [ "$(adb -s "emulator-$port" shell sha1sum "$path" | cut -c1-40)" = "$want" ] || stop "$port has another app"
done

failed=0; n=0
for test in "$@"; do
    n=$((n + 1))
    # An emulator that froze fails everything after it.
    bash scripts/two-phones.sh fresh 2>&1 | tee -a "$results/$name.log"
    bash scripts/two-phones.sh boot >>"$run/up.log" 2>&1
    npx mobilewright test --max-failures=0 "$test" 2>&1 | perl -pe 'BEGIN { $| = 1 } s/\e\[[0-9;]*m//g' | tee -a "$results/$name.log"
    [ "${PIPESTATUS[0]}" = 0 ] || failed=1
    [ ! -d test-results ] || cp -R test-results "$results/$name/$n"
    # Without accounts and the first chat, nothing after it means anything.
    if [ "$test" = 1- ] && [ $failed = 1 ]; then say "THE FIRST CHAT FAILED, so the rest did not run"; break; fi
done
if [ $mode_https = yes ]; then
    bash scripts/two-phones.sh servers-off
    [ ! -f "$run/asked.log" ] || cp "$run/asked.log" "$results/$name/asked.log"
    # Fails too if a phone asked one of our two servers directly, instead of through the third one.
    python3 -I scripts/https/asked.py "$run/asked.log" 2>&1 | tee -a "$results/$name.log"; [ "${PIPESTATUS[0]}" = 0 ] || failed=1
fi
say "$([ $failed = 0 ] && echo PASSED || echo FAILED): $name"
exit $failed
