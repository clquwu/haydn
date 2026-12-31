#!/usr/bin/env bash
# build-app.sh [usual|list|https|all|attacker|fault|keyfault]: the test app, in .run/apps/NAME.apk
#   usual  the debug build of ../mobile as it is
#   list   the same, but it trusts a made-up signed list of servers (keys from https/keys.sh)
#   https  like list, and as on real phones: it treats the servers on this computer as usual ones, over https with a made-up certificate.
#   attacker, fault, keyfault   only for three-attacks.test.ts, see attacks.py. Not in `all`
# Every change is made in a copy under .run/app-NAME, never in ../mobile.
# Rust parts first, if they changed: core/scripts/build_android_quil.sh. HAYDN_WORKERS limits how many threads Gradle uses.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"; repo="$(cd "$here/.." && pwd)"
# shellcheck disable=SC1091
. "$here/scripts/env.sh"
run="$here/.run"; apps="$run/apps"; keys="${HAYDN_KEYS:-$run/keys}"; mkdir -p "$apps"

build() { # NAME FOLDER [GRADLE ARGUMENT...]
    local name="$1" folder="$2"; shift 2
    # The linked browser is hidden in releases, and 6-browser tests it.
    (cd "$folder" && nice -n 10 sh gradlew -q ${HAYDN_WORKERS:+--max-workers="$HAYDN_WORKERS"} -Phaydn.linkedBrowser=true "$@" \
        :androidApp:assembleDebug) >"$run/build-$name.log" 2>&1 ||
        { grep -E "^e: |went wrong" -A4 "$run/build-$name.log" | head -30; echo "BUILD FAILED, see $run/build-$name.log" >&2; exit 1; }
    # Complete, or not there: a set can be reading the one before.
    cp "$folder/androidApp/build/outputs/apk/debug/androidApp-debug.apk" "$apps/$name.new"; mv "$apps/$name.new" "$apps/$name.apk"
    echo "$(git -C "$repo" rev-parse --short HEAD)$([ -z "$(git -C "$repo" status --porcelain -- mobile core)" ] || echo ' with changes'), $(date '+%Y-%m-%d %H:%M')" >"$apps/$name.txt"
    echo "$name.apk: $(cat "$apps/$name.txt")"
}

list_keys() {
    bash "$here/scripts/https/keys.sh" "$keys"
    echo "-Phaydn.listKeys=$(cat "$keys/a.pub"),$(cat "$keys/b.pub"),$(cat "$keys/c.pub")"
}

copy_app() { # NAME; an own copy, which can be changed
    copy="$run/app-$1"
    mkdir -p "$copy/mobile" "$copy/core/vendor/coppice-client/mobile/android"
    rsync -a --delete --exclude build/ --exclude .gradle/ --exclude .kotlin/ "$repo/mobile/" "$copy/mobile/"
    rsync -a --delete "$repo/core/vendor/coppice-client/mobile/android/" "$copy/core/vendor/coppice-client/mobile/android/"
}

one() {
    case "$1" in
        usual) build usual "$repo/mobile" ;;
        list) build list "$repo/mobile" "$(list_keys)" ;;
        https)
            local words; words="$(list_keys)"
            copy_app https
            python3 -I "$here/scripts/https/change-app.py" "$copy/mobile" "$keys/ca.pem"
            build https "$copy/mobile" "$words" ;;
        attacker | fault | keyfault)
            copy_app "$1"
            python3 -I "$here/scripts/attacks.py" "$1" "$copy/mobile"
            build "$1" "$copy/mobile" ;;
        *) echo "Usage: $0 [usual|list|https|all|attacker|fault|keyfault]" >&2; exit 2 ;;
    esac
}

if [ "${1:-usual}" = all ]; then for name in usual list https; do one $name; done; else one "${1:-usual}"; fi
