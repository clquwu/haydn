# Sourced by the other scripts: where the Android tools are, and an adb that sees no real phone.
export DO_NOT_TRACK=1 ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
# Java 21 builds the app. Set JAVA_HOME yourself if it is somewhere else.
if [ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
# Mobilewright puts a helper program on every phone that it sees. This adb server sees no USB, so real phones are left alone.
export ANDROID_ADB_SERVER_PORT="${ANDROID_ADB_SERVER_PORT:-5038}"
if ! pgrep -f "adb -P $ANDROID_ADB_SERVER_PORT --one-device none" >/dev/null; then
    # One that adb started by itself would see them.
    if nc -z 127.0.0.1 "$ANDROID_ADB_SERVER_PORT" 2>/dev/null; then adb -P "$ANDROID_ADB_SERVER_PORT" kill-server; fi
    while nc -z 127.0.0.1 "$ANDROID_ADB_SERVER_PORT" 2>/dev/null; do sleep 0.5; done
    nohup adb -P "$ANDROID_ADB_SERVER_PORT" --one-device none nodaemon server >/dev/null 2>&1 &
    sleep 6
fi
if adb devices | tail -n +2 | grep -v "^emulator-" | grep -q .; then
    echo "A real phone is visible to the test tool. Stopping." >&2; exit 1
fi
