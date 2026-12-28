#!/usr/bin/env bash
# Two local emulators plus two local relays and two Space hubs for the Mobilewright tests.
#   up     create/boot both emulators, start the servers, install the debug APK, reset the app
#   third  add a third phone for three-people.test.ts. Needs about 5 GB of disk and 2 GB of free memory
#   boot   only boot and unlock the emulators, keeping the app's data
#   reset  clear the app on both emulators and restart the servers with empty data
#   apps   only clear the app on every phone, for new accounts on the running servers
#   servers  restart the servers but keep their data
#   stop NAME  stop one server: relay, relay2, space or space2
#   pause NAME, resume NAME  freeze one server and let it go on. It accepts connections but never answers
#   down   stop only what `up` started
# Everything stays on this machine. Emulators reach it at 10.0.2.2, not through `adb reverse`:
# adb drops its reverse tunnels whenever a busy emulator reconnects.
set -euo pipefail

here="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$here/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
adb="$ANDROID_HOME/platform-tools/adb"
emulator="$ANDROID_HOME/emulator/emulator"
image="${HAYDN_AVD_IMAGE:-system-images;android-36;google_apis_playstore;arm64-v8a}"
apk="${HAYDN_APK:-$repo/mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk}"
# The servers live in the haydn-nodes repository, expected next to this one.
bin="${HAYDN_BIN:-$repo/../haydn-nodes/target/release}"
app=chat.haydn.app
pin=1234
run="$here/.run"
# Another first phone, for example one with an older Android:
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

# After a restart of the computer, the number can belong to another program.
is_running() { # name; ours, and not one with the same number
    local what="$run/$1-data"
    case "$1" in turn) what="$run/turnserver.pid" ;; haydn_*) what="-avd $1 " ;; esac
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
    stop_pid relay; stop_pid relay2; stop_pid space; stop_pid space2; stop_pid turn
    for port in 8787 8788 8789 8791; do
        if lsof -nP -iTCP:$port -sTCP:LISTEN >/dev/null 2>&1; then
            echo "Port $port is already in use by another program. Stop it first." >&2; exit 1
        fi
    done
    # Only the data this script created.
    [ "${1:-}" = keep ] || rm -rf "$run/relay-data" "$run/relay2-data" "$run/space-data" "$run/space2-data"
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
    start_hub space 8788; start_hub space2 8789
    for port in 8787 8788 8789 8791; do
        # With very many messages a Space server reads for a while before it answers.
        for _ in $(seq 1 600); do nc -z 127.0.0.1 $port 2>/dev/null && continue 2; sleep 0.1; done
        echo "Nothing is listening on $port. See $run/*.log" >&2; exit 1
    done
}

start_relay() { # name port
    nohup "$bin/haydn-relay" --listen "127.0.0.1:$2" --public-origin "$host:$2" \
        --data-dir "$run/$1-data" --operator "Haydn-Test-$1" >"$run/$1.log" 2>&1 & echo $! >"$run/$1.pid"
}

start_hub() { # name port
    nohup "$bin/haydn-space-node" --listen "127.0.0.1:$2" --public-origin "http://$host:$2" \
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
            echo no | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n "$1" -d medium_phone -k "$image"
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

reset_apps() {
    both reset_app
    if [ "$("$adb" -s "emulator-$third_port" get-state 2>/dev/null || true)" = device ]; then reset_app "$third_port"; fi
}

case "${1:-}" in
    up) both boot; for p in "${ports[@]}"; do is_ours "$p"; done; start_servers; both prepare; "$adb" devices ;;
    boot) both boot; for p in "${ports[@]}"; do is_ours "$p"; unlock "emulator-$p"; done ;;
    servers) start_servers keep ;;
    stop) case "${2:-}" in relay|relay2|space|space2|turn) stop_pid "$2" ;; *) echo "Stop which server?" >&2; exit 2 ;; esac ;;
    pause|resume)
        case "${2:-}" in relay|relay2|space|space2) ;; *) echo "$1 which server?" >&2; exit 2 ;; esac
        is_running "$2" || { echo "$2 isn't running" >&2; exit 1; }
        if [ "$1" = pause ]; then kill -STOP "$(cat "$run/$2.pid")"; else kill -CONT "$(cat "$run/$2.pid")"; fi ;;
    third) boot "$third" "$third_port" 1536; prepare "$third_port" ;;
    reset)
        for p in "${ports[@]}"; do is_ours "$p"; done
        start_servers; reset_apps ;;
    apps) reset_apps ;;
    down)
        failed=0
        for n in relay relay2 space space2 turn "${names[@]}" "$third"; do stop_pid "$n" || failed=1; done
        exit $failed ;;
    *) echo "Usage: $0 up|third|boot|reset|apps|servers|stop NAME|pause NAME|resume NAME|down" >&2; exit 2 ;;
esac
