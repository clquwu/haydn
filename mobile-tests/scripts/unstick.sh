#!/usr/bin/env bash
# Runs next to a set. Mobilewright's helper on the phone sometimes keeps Android's only connection for reading the screen, and then
# every test waits for nothing. This ends the helper, which Mobilewright starts again.
. "$(dirname "$0")/env.sh"
trap 'kill $(jobs -p) 2>/dev/null' EXIT TERM INT
for port in 5570 5572; do
    while sleep 1; do
        adb -s emulator-$port logcat -T 1 -v brief 2>/dev/null | grep --line-buffered "UiAutomationService.*already registered" | while read -r _; do
            adb -s emulator-$port shell 'pkill -9 -f com.mobilenext.mobilecli.DeviceServer' </dev/null; echo "helper ended on $port $(date +%T)"
        done
    done &
done
wait
