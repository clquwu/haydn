#!/usr/bin/env bash
# Two local emulators plus two local relays and two Space hubs for the Mobilewright tests.
#   up     create/boot both emulators, start the servers, install the debug APK, reset the app
#   third  add a third phone for three-people.test.ts. Needs about 5 GB of disk and 2 GB of free memory
#   boot   only boot and unlock the emulators, keeping the app's data
#   reset  clear the app on both emulators and restart the servers with empty data
#   apps   only clear the app on every phone, for new accounts on the running servers
#   servers  restart the servers but keep their data
#   stop NAME  stop one server: relay, relay2, relay3 (only with https), space, space2 or turn
#   pause NAME, resume NAME  freeze one server and let it go on. It accepts connections but never answers
#   servers-off, third-off  stop the servers, or the third phone
#   down   stop only what `up` started
#   fresh  start emulators again that don't answer any more, or run for more than 90 minutes: they hang after a few hours
# HAYDN_HTTPS=yes: as on real phones. https/front.cjs stands before every server, and a third relay, Club on 8795, only passes requests
# on. Needs the app of `build-app.sh https`, which trusts the made-up certificate. .run/asked.log then says who was asked for what.
# Everything stays on this machine. Emulators reach it at 10.0.2.2, not through `adb reverse`:
# adb drops its reverse tunnels whenever a busy emulator reconnects.
set -euo pipefail

here="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$here/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
# The servers keep a tenth of the disk free, which a developer's computer often hasn't got.
export HAYDN_MIN_FREE_DISK_MB="${HAYDN_MIN_FREE_DISK_MB:-300}"
# A new account computes something first. With the usual 5 bits, one in twenty takes three times as long as the others, and every
# time again, because each try begins with the same numbers. On an emulator that is over 15 seconds. HAYDN_ACCOUNT_WORK=5 asks for as much as real servers do.
export HAYDN_ACCOUNT_WORK="${HAYDN_ACCOUNT_WORK:-3}"
# Without it, only whoever runs a server can create Spaces there.
export HAYDN_SPACES_CREATED_BY="${HAYDN_SPACES_CREATED_BY:-everybody}"
adb="$ANDROID_HOME/platform-tools/adb"
emulator="$ANDROID_HOME/emulator/emulator"
image='system-images;android-36;google_apis_playstore;arm64-v8a'
apk="${HAYDN_APK:-$repo/mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk}"
# The servers live in the haydn-nodes repository, expected next to this one.
bin="${HAYDN_BIN:-$repo/../haydn-nodes/target/release}"
app=chat.haydn.app
pin=1234
run="$here/.run"
# Another first phone, for example one with an older Android. The image is only for that one:
#   HAYDN_PHONE_A=haydn_28 HAYDN_AVD_IMAGE='system-images;android-28;default;arm64-v8a'
names=("${HAYDN_PHONE_A:-haydn_a}" haydn_b)
# Not the default 5554, so an emulator you already have open keeps its port.
ports=(5570 5572)
third=haydn_c
third_port=5574
# What the servers call themselves. A real phone reaches them at 127.0.0.1, through `adb reverse`, which carries only TCP.
host="${HAYDN_HOST:-10.0.2.2}"
turn_urls="turn:$host:3478?transport=tcp"; [ "$host" != 10.0.2.2 ] || turn_urls="turn:$host:3478?transport=udp,$turn_urls"
mkdir -p "$run"
https="${HAYDN_HTTPS:-no}"; keys="${HAYDN_KEYS:-$run/keys}"
if [ "$https" = yes ]; then
    bash "$here/scripts/https/keys.sh" "$keys"
    export HAYDN_TEST_CA="$keys/ca.pem" HAYDN_TEST_PROXY=http://127.0.0.1:18700
fi

# After a restart of the computer, the number can belong to another program.
is_running() { # name; ours, and not one with the same number
    local what="$run/$1-data"
    case "$1" in front) what="$run/asked.log" ;; turn) what="$run/turnserver.pid" ;; haydn_*) what="-avd $1 " ;; esac
    case "$(ps -p "$(cat "$run/$1.pid" 2>/dev/null || echo 0)" -o command= 2>/dev/null)" in *"$what"*) return 0 ;; esac
    return 1
}

stop_pid() { # name
    local file="$run/$1.pid"
    [ -f "$file" ] || return 0
    local pid; pid="$(cat "$file")"
    is_running "$1" || { rm -f "$file"; return 0; }
    kill "$pid" 2>/dev/null || true
    # A paused one can't stop before it goes on.
    kill -CONT "$pid" 2>/dev/null || true
    for _ in $(seq 1 200); do
        kill -0 "$pid" 2>/dev/null || { rm -f "$file"; return 0; }
        sleep 0.1
    done
    echo "$1 did not stop. Its process is $pid." >&2
    return 1
}

start_servers() { # [keep]
    local n; for n in front relay3 relay relay2 space space2 turn; do stop_pid "$n"; done
    local ports=(8787 8788 8789 8791); [ "$https" != yes ] || ports+=(8795 18787 18788 18789 18791 18795 18700)
    for port in "${ports[@]}"; do
        if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then
            echo "Port $port is already in use by another program. Stop it first." >&2; exit 1
        fi
    done
    # Only the data this script created.
    [ "${1:-}" = keep ] || rm -rf "$run/relay-data" "$run/relay2-data" "$run/relay3-data" "$run/space-data" "$run/space2-data" "$run/asked.log"
    # Calls hide IP addresses by default, so they need a TURN server. It only listens on this machine. Like a real one, it
    # refuses private addresses: trying to send to a phone's own address would break the whole connection.
    if command -v turnserver >/dev/null; then
        export HAYDN_TURN_SECRET=local-test-only HAYDN_TURN_URLS="$turn_urls" \
            HAYDN_TURN_HEALTH_ADDR=127.0.0.1:3478
        nohup turnserver -n --verbose --use-auth-secret --static-auth-secret="$HAYDN_TURN_SECRET" --realm=haydn.test \
            --listening-ip=127.0.0.1 --relay-ip=127.0.0.1 --listening-port=3478 --allow-loopback-peers \
            --denied-peer-ip=10.0.0.0-10.255.255.255 \
            --no-tls --log-file=stdout --pidfile="$run/turnserver.pid" >"$run/turn.log" 2>&1 & echo $! >"$run/turn.pid"
        # The relay checks the TURN server once at startup and then only every 30 seconds.
        for _ in $(seq 1 50); do nc -z 127.0.0.1 3478 2>/dev/null && break; sleep 0.1; done
        nc -z 127.0.0.1 3478 2>/dev/null || { echo "The TURN server didn't start, so calls would not connect. See $run/turn.log" >&2; exit 1; }
    else
        echo "No turnserver found, so calls will not connect. Install it with: brew install coturn" >&2
    fi
    start_relay relay 8787; start_relay relay2 8791
    if [ "$https" = yes ]; then
        start_relay relay3 8795
        nohup node "$here/scripts/https/front.cjs" "$keys" "$run/asked.log" 18700 8787:18787 8791:18791 8795:18795 8788:18788 8789:18789 \
            >"$run/front.log" 2>&1 & echo $! >"$run/front.pid"
    fi
    start_hub space 8788; start_hub space2 8789
    for port in "${ports[@]}"; do
        # With very many messages a Space server reads for a while before it answers.
        for _ in $(seq 1 600); do nc -z 127.0.0.1 $port 2>/dev/null && continue 2; sleep 0.1; done
        echo "Nothing is listening on $port. See $run/*.log" >&2; exit 1
    done
    [ "$https" != yes ] || { [ "${1:-}" = keep ] && [ -s "$run/list.xml" ]; } || node "$here/scripts/https/list.cjs" "$keys" "$run/list.xml"
}

start_relay() { # name port
    local listen="127.0.0.1:$2" origin="$host:$2" name="Haydn-Test-$1" others="" port
    if [ "$https" = yes ]; then
        listen="127.0.0.1:1$2"; origin="https://$host:$2"; [ "$1" != relay3 ] || name=Club
        for port in 8787 8791 8795 8788 8789; do [ $port = "$2" ] || others="$others,https://$host:$port"; done
        export HAYDN_OHTTP_ALLOWED_TARGETS="${others#,}"
    fi
    nohup "$bin/haydn-relay" --listen "$listen" --public-origin "$origin" \
        --data-dir "$run/$1-data" --operator "$name" >"$run/$1.log" 2>&1 & echo $! >"$run/$1.pid"
}

start_hub() { # name port
    local listen="127.0.0.1:$2" origin="http://$host:$2"
    [ "$https" != yes ] || { listen="127.0.0.1:1$2"; origin="https://$host:$2"; }
    nohup "$bin/haydn-space-node" --listen "$listen" --public-origin "$origin" \
        --data-dir "$run/$1-data" --operator "Haydn-Test-$1" >"$run/$1.log" 2>&1 & echo $! >"$run/$1.pid"
}

is_ours() { # port; another emulator may use it, and it must not lose its data or settings
    local want="$third" found
    for i in 0 1; do [ "${ports[$i]}" != "$1" ] || want="${names[$i]}"; done
    found="$("$adb" -s "emulator-$1" emu avd name 2>/dev/null | head -1 | tr -d '\r')"
    [ "$found" = "$want" ] && return 0
    echo "The emulator on port $1 is ${found:-unknown}, not $want. Close it first." >&2; return 1
}

boot() { # name port
    if [ "$("$adb" -s "emulator-$2" get-state 2>/dev/null || true)" != device ]; then
        if [ ! -d "$HOME/.android/avd/$1.avd" ]; then
            local its="$image"; [ "$1" != "${HAYDN_PHONE_A:-}" ] || its="${HAYDN_AVD_IMAGE:-$image}"
            echo no | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n "$1" -d medium_phone -k "$its"
            # The emulator wants the whole partition free on this disk, and the tests need little of it.
            sed -i.bak 's/^disk.dataPartition.size=.*/disk.dataPartition.size=6G/' "${ANDROID_AVD_HOME:-$HOME/.android/avd}/$1.avd/config.ini"
        fi
        nohup "$emulator" -avd "$1" -port "$2" -memory "${3:-2048}" -cores 2 -no-boot-anim -no-audio \
            -no-snapshot ${HAYDN_EMULATOR_ARGS:--no-window} >"$run/$1.log" 2>&1 & echo $! >"$run/$1.pid"
    fi
    for _ in $(seq 1 180); do
        [ "$("$adb" -s "emulator-$2" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && return 0
        sleep 1
    done
    echo "$1 did not boot. See $run/$1.log" >&2; return 1
}

prepare() { # port
    local s="emulator-$1"
    is_ours "$1" || return 1
    # Otherwise a call's own lines push out what the tests look for.
    "$adb" -s "$s" logcat -G 4M || true
    # Haydn needs a screen lock for unlock, restore and device linking.
    # An older Android says that any PIN is right when there is none, and changes nothing when there is one.
    local sdk; sdk="$("$adb" -s "$s" shell getprop ro.build.version.sdk | tr -d '\r')"
    # Android 12 says that there is none, but not with its exit code.
    if [ "$sdk" -lt 31 ] || ! "$adb" -s "$s" shell locksettings verify --old "$pin" 2>&1 | grep -q success; then
        "$adb" -s "$s" shell locksettings set-pin "$pin" >/dev/null 2>&1 || true
    fi
    if [ "$sdk" -ge 29 ] && [ "$sdk" -le 32 ]; then
        # Its file picker shows no pictures until it has started again after the first one.
        "$adb" -s "$s" push "$here/tests/fixtures/camera.jpg" /sdcard/Pictures/first.jpg >/dev/null
        if [ "$sdk" = 29 ]; then
            "$adb" -s "$s" shell 'am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/first.jpg >/dev/null; sleep 3; am force-stop com.android.providers.media'
        else
            "$adb" -s "$s" shell 'content call --uri content://media --method scan_volume --arg external_primary >/dev/null; sleep 3; am force-stop com.android.providers.media.module'
        fi
        "$adb" -s "$s" shell am force-stop com.android.documentsui
    fi
    "$adb" -s "$s" shell svc power stayon true
    # Background app updates compete with the tests for the emulator's CPU and memory.
    "$adb" -s "$s" shell pm disable-user --user 0 com.android.vending >/dev/null 2>&1 || true # not on every image
    "$adb" -s "$s" install -r "$apk" >/dev/null
    reset_app "$1"
}

reset_app() { # port
    local s="emulator-$1"
    is_ours "$1" || return 1

    "$adb" -s "$s" shell pm clear "$app" >/dev/null
    # The test build then checks the other phone of a new chat at once, instead of after 2 to 12 minutes. Until then calls and
    # files go through a server, and pictures and invites to groups wait.
    "$adb" -s "$s" shell run-as "$app" sh -c "'mkdir -p files; touch files/records-soon'"
    [ "$https" != yes ] || "$adb" -s "$s" shell "run-as $app sh -c 'mkdir -p shared_prefs && cat > shared_prefs/haydn_server_list.xml'" <"$run/list.xml"
    for p in POST_NOTIFICATIONS RECORD_AUDIO CAMERA; do
        # Before Android 13 nobody has to allow notifications.
        "$adb" -s "$s" shell pm grant "$app" "android.permission.$p" 2>/dev/null || [ "$p" = POST_NOTIFICATIONS ]
    done
    # The keyboard of older images asks for the contacts, on top of Haydn.
    "$adb" -s "$s" shell pm grant com.android.inputmethod.latin android.permission.READ_CONTACTS >/dev/null 2>&1 || true
    "$adb" -s "$s" shell input keyevent KEYCODE_WAKEUP
    unlock "$s"
}

locked() { # serial; also when the phone doesn't answer
    local windows
    # All of it first: when grep stops reading early, adb fails, and with pipefail a locked phone would count as unlocked.
    windows="$("$adb" -s "$1" shell dumpsys window)" && [ -n "$windows" ] || return 0
    grep -qE "(isKeyguardShowing|KeyguardShowing|mShowingLockscreen|isStatusBarKeyguard)=true|mCurrentFocus=.*(NotificationShade|Bouncer)" <<<"$windows"
}

unlock() { # serial
    for _ in 1 2 3 4 5; do
        # An open panel of the status bar looks like a lock screen.
        "$adb" -s "$1" shell cmd statusbar collapse
        locked "$1" || return 0
        "$adb" -s "$1" shell input keyevent KEYCODE_WAKEUP
        "$adb" -s "$1" shell wm dismiss-keyguard; sleep 2
        "$adb" -s "$1" shell input text "$pin"; "$adb" -s "$1" shell input keyevent KEYCODE_ENTER
        sleep 2
    done
    locked "$1" || return 0
    echo "$1 is still locked" >&2; return 1
}

both() { # function; runs it for each phone at the same time
    local jobs=() failed=0
    for i in 0 1; do "$1" $([ "$1" = boot ] && echo "${names[$i]}") "${ports[$i]}" & jobs+=($!); done
    for j in "${jobs[@]}"; do wait "$j" || failed=1; done
    return $failed
}

quick() { perl -e 'alarm shift; exec @ARGV' "$@" 2>/dev/null </dev/null | tr -d '\r'; } # seconds command...

fresh() { # name port
    local pid up; pid="$(pgrep -f -- "-avd $1 " | head -1 || true)"
    [ -n "$pid" ] || return 0
    up="$(quick 25 "$adb" -s "emulator-$2" shell cat /proc/uptime | cut -d. -f1 || true)"
    if [ -z "$up" ] || [ "$up" -gt "${HAYDN_EMULATOR_SECONDS:-5400}" ]; then
        if [ -n "$up" ]; then echo "$1 runs for $((up / 60)) minutes, starting it again"; else echo "$1 doesn't answer, starting it again"; fi
        kill "$pid" 2>/dev/null || true
        for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
        kill -9 "$pid" 2>/dev/null || true
        "$adb" disconnect "emulator-$2" >/dev/null 2>&1 || true
        return 0
    fi
    # After a start, an emulator can say that it is connected while nothing gets out.
    quick 20 "$adb" -s "emulator-$2" shell ping -c 1 -W 2 10.0.2.2 | grep -q " 1 received" && return 0
    echo "No network on $1, turning flight mode on and off"
    quick 60 "$adb" -s "emulator-$2" shell "cmd connectivity airplane-mode enable; sleep 3; cmd connectivity airplane-mode disable; sleep 12" || true
}

reset_apps() {
    both reset_app
    if [ "$("$adb" -s "emulator-$third_port" get-state 2>/dev/null || true)" = device ]; then reset_app "$third_port"; fi
}

case "${1:-}" in
    up) both boot; for p in "${ports[@]}"; do is_ours "$p"; done; start_servers; both prepare; "$adb" devices ;;
    boot) both boot; for p in "${ports[@]}"; do is_ours "$p"; unlock "emulator-$p"; done ;;
    servers) start_servers keep ;;
    stop) case "${2:-}" in relay|relay2|relay3|space|space2|turn) stop_pid "$2" ;; *) echo "Stop which server?" >&2; exit 2 ;; esac ;;
    pause|resume)
        case "${2:-}" in relay|relay2|relay3|space|space2) ;; *) echo "$1 which server?" >&2; exit 2 ;; esac
        is_running "$2" || { echo "$2 isn't running" >&2; exit 1; }
        if [ "$1" = pause ]; then kill -STOP "$(cat "$run/$2.pid")"; else kill -CONT "$(cat "$run/$2.pid")"; fi ;;
    third) boot "$third" "$third_port" 1536; prepare "$third_port" ;;
    reset)
        for p in "${ports[@]}"; do is_ours "$p"; done
        start_servers; reset_apps ;;
    apps) reset_apps ;;
    fresh) for i in 0 1; do fresh "${names[$i]}" "${ports[$i]}"; done ;;
    third-off) stop_pid "$third" ;;
    servers-off) for n in front relay3 relay relay2 space space2 turn; do stop_pid "$n"; done ;;
    down)
        failed=0
        for n in front relay3 relay relay2 space space2 turn "${names[@]}" "$third"; do stop_pid "$n" || failed=1; done
        exit $failed ;;
    *) echo "Usage: $0 up|third|boot|reset|apps|servers|servers-off|third-off|fresh|stop NAME|pause NAME|resume NAME|down" >&2; exit 2 ;;
esac
