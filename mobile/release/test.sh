#!/bin/sh
# Tests release.sh with stand-ins for Gradle, Android's tools and ssh. Run it without arguments. It builds and sends nothing.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fail() { echo "FAILED: $*" >&2; cat "$work/said" >&2; exit 1; }
is() { [ "$1" = "$2" ] || fail "$3: expected '$2', got '$1'"; }
export WORK="$work" ANDROID_HOME="$work/sdk" PATH="$work/bin:$PATH"
unset HAYDN_ALLOW_CHANGES
libraries=$work/mobile/shared/src/androidMain/jniLibs/arm64-v8a
mkdir -p "$work/bin" "$work/sdk/build-tools/1" "$work/mobile" "$work/fi" "$work/pl" "$libraries" "$work/core/scripts"
cp -R "$here" "$work/mobile/release"

cat > "$work/mobile/gradlew" <<'S'
case "$*" in
*:shared:testAndroidHostTest*) [ ! -e "$WORK/refuse" ] || exit 1; echo ok > "$HAYDN_CHECK_LIST.accepted"
  [ -e "$WORK/nobody-between" ] || echo https://club.example > "$HAYDN_CHECK_LIST.between" ;;
*) [ ! -e "$WORK/no-build" ] || exit 1
  [ ! -e "$WORK/change-list" ] || echo other > "$WORK/servers.json"
  [ ! -e "$WORK/change-source" ] || echo " M app.kt" > "$WORK/changes"
  [ ! -e "$WORK/change-commit" ] || echo second > "$WORK/commit"
  mkdir -p androidApp/build/outputs/apk/release androidApp/build/outputs/mapping/release
  [ -e "$WORK/no-names" ] || echo "chat.haydn.A -> a:" > androidApp/build/outputs/mapping/release/mapping.txt
  python3 -I - "$*" "$(cat "$WORK/no-library" 2>/dev/null)" "$(cat "$WORK/other-signer" 2>/dev/null || echo ours)" <<'P'
import sys, zipfile
with zipfile.ZipFile("androidApp/build/outputs/apk/release/app.apk", "w") as apk:
    apk.writestr("arguments", sys.argv[1] + "\n")
    apk.writestr("signer", sys.argv[3])
    for library in {"libcoppice_mobile.so", "libcoppice_mobile_jni.so", "libhaydn_quil_delivery.so", "libhaydn_photo.so"} - {sys.argv[2]}:
        apk.writestr("lib/arm64-v8a/" + library, "")
P
  ;;
esac
S
# What aapt2 says about the app that the stand-in for Gradle made
cat > "$work/sdk/build-tools/1/aapt2" <<'S'
#!/bin/sh
[ "$1 $2" = "dump badging" ] || exit 1
arguments=$(unzip -p "$3" arguments)
of() { echo "$arguments" | sed "s/.*-Phaydn\.$1=\([^ ]*\).*/\1/"; }
echo "package: name='chat.haydn.app' versionCode='$(cat "$WORK/other-code" 2>/dev/null || of versionCode)' versionName='$(of version)' platformBuildVersionName='16'"
echo "sdkVersion:'28'"
case $arguments in *"-Phaydn.updater=true"*) echo "uses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'" ;; esac
[ ! -e "$WORK/debuggable" ] || echo application-debuggable
S
cat > "$work/bin/git" <<'S'
#!/bin/sh
case "$*" in
*"status --porcelain") [ ! -e "$WORK/no-status" ] || exit 128; cat "$WORK/changes" 2>/dev/null || : ;;
*"coppice-client rev-parse HEAD") echo c0ffee ;;
*"rev-parse HEAD") cat "$WORK/commit" 2>/dev/null || echo first ;;
*) exit 1 ;;
esac
S
echo 'import os, sys; sys.exit(os.path.exists(os.environ["WORK"] + "/other-pin"))' > "$work/core/scripts/verify_coppice_pin.py"
echo 'echo c0ffee; cat "$1"' > "$work/core/scripts/quil_built_from.sh"
cp "$work/core/scripts/quil_built_from.sh" "$work/core/scripts/photo_built_from.sh"
cat > "$work/sdk/build-tools/1/zipalign" <<'S'
#!/bin/sh
exec cp "$5" "$6"
S
cat > "$work/sdk/build-tools/1/apksigner" <<'S'
#!/bin/sh
case "$*" in *--print-certs*) echo "Signer #1 certificate SHA-256 digest: $(for apk; do :; done; unzip -p "$apk" signer)"; exit ;; esac
[ "$1" = sign ] || exit 0
case "$*" in *env:KEYSTORE_PASSWORD*) [ -n "$(printenv KEYSTORE_PASSWORD)" ] || exit 1 ;; esac
while [ "$1" != --out ]; do shift; done
exec cp "$3" "$2"
S
cat > "$work/bin/ssh" <<'S'
#!/bin/sh
[ ! -e "$WORK/$1/down" ] || exit 255
cd "$WORK/$1" && exec sh -c "$2"
S
cat > "$work/bin/cp" <<'S'
#!/bin/sh
for to; do :; done
case $to in *"/$(cat "$WORK/no-copy" 2>/dev/null || echo nothing).part") echo "cp: disk full" >&2; exit 1 ;; esac
exec /bin/cp "$@"
S
chmod +x "$work/bin/"* "$work/sdk/build-tools/1/"*

for key in key anna ben cleo; do
  openssl ecparam -name prime256v1 -genkey -noout -out "$work/$key"
  openssl pkey -in "$work/$key" -pubout -out "$work/$key.pub"
done
list_of() { # address, who signs it
  printf '{"version":%s,"made_at_ms":1,"servers":[{"address":"%s"}]}' "${list_number:-1}" "$1" > "$work/list"
  signatures=''
  shift
  for key; do
    { printf 'haydn-list-release-v1\n'; cat "$work/list"; } | openssl dgst -sha256 -sign "$work/$key" > "$work/signature"
    signatures="$signatures${signatures:+,}\"$(openssl base64 -A -in "$work/signature")\""
  done
  printf '{"list":"%s","signatures":[%s]}' "$(openssl base64 -A -in "$work/list")" "$signatures" > "$work/servers.json"
}
list_of https://fi.example anna ben
cat > "$work/settings" <<S
RELEASE_KEY=$work/key KEYSTORE=$work/none KEY_ALIAS=haydn KEYSTORE_PASSWORD=secret OUT=$work/out SERVER_LIST=$work/servers.json 
LIST_KEYS="$work/anna.pub $work/ben.pub $work/cleo.pub"
SERVERS="https://fi.example/, https://spare.example" PUBLISH_TO="fi:. pl:."
S
build_libraries() { # commit
  echo engine > "$libraries/libcoppice_mobile.so"
  echo jni > "$libraries/libcoppice_mobile_jni.so"
  echo quil > "$libraries/libhaydn_quil_delivery.so"
  printf 'c0ffee\nquil\n' > "$libraries/quil-built-from"
  echo photo > "$libraries/libhaydn_photo.so"
  printf 'c0ffee\nphoto\n' > "$libraries/photo-built-from"
  { echo "$1"; for l in libcoppice_mobile.so libcoppice_mobile_jni.so; do openssl dgst -sha256 -r "$libraries/$l" | cut -d' ' -f1; done; } > "$libraries/built-from"
}
build_libraries c0ffee
release() { sh "$work/mobile/release/release.sh" "$work/settings" 0.3.0 "New" > "$work/said" 2>&1; }
# The number that a phone sees on a server
seen() { sed 's/.*"release":"\([^"]*\)".*/\1/' "$work/$1/latest.json" | openssl base64 -d -A | sed 's/.*"version_code": \([0-9]*\).*/\1/'; }

# One field of the announcement on a server
announced() { python3 -I -c 'import base64, json, sys; print(json.loads(base64.b64decode(json.load(open(sys.argv[1]))["release"]))[sys.argv[2]])' "$work/$1/latest.json" "$2"; }

! release || fail "started at 1 without being told that nothing was released before"
grep -q "set FIRST_VERSION_CODE=1" "$work/said" || fail "nothing said about the first release"
echo "FIRST_VERSION_CODE=1" >> "$work/settings"
release || fail "a release"
sed -i.old '/^FIRST_VERSION_CODE/d' "$work/settings"
is "$(seen fi) $(seen pl)" "1 1" "the first release"
grep -q "haydn.versionCode=1 " "$work/fi/haydn-1.apk" || fail "the app has another number"
unzip -p "$work/fi/haydn-1.apk" arguments | grep -q "haydn.releaseServers=https://fi.example,https://spare.example " || fail "the app has other spare servers"
is "$(gzip -dc "$work/out/names-1.txt.gz")" "chat.haydn.A -> a:" "the names of the release"
[ ! -e "$work/fi/names-1.txt.gz" ] || fail "the names went to a server"
unzip -p "$work/fi/haydn-1.apk" arguments | grep -q "haydn.crashServer= -Phaydn.crashForwarders= " || fail "asks for crash reports that nobody wanted"
is "$(announced fi servers)" "['https://fi.example', 'https://spare.example']" "the spare servers"
is "$(announced fi sha256)" "$(openssl dgst -sha256 -r "$work/fi/haydn-1.apk" | cut -d' ' -f1)" "the checksum"

: > "$work/refuse"
! release || fail "released with a list that the app refuses"
rm "$work/refuse"
grep -q "doesn't accept" "$work/said" || fail "nothing said about the list"
is "$(ls "$work/out")" "$(printf 'haydn-1.apk\nindex.html\nlast-version-code\nlatest.json\nnames-1.txt.gz\nservers.json')" "after a refused list"

# With only our own servers in between, we would see both the IP address and the chat.
: > "$work/nobody-between"
! release || fail "released without a server of somebody else in between"
grep -q "names no server of somebody else" "$work/said" || fail "nothing said about a server in between"
is "$(ls "$work/out")" "$(printf 'haydn-1.apk\nindex.html\nlast-version-code\nlatest.json\nnames-1.txt.gz\nservers.json')" "without a server in between"
is "$(cat "$work/out/last-version-code")" 1 "the number without a server in between"
cp "$work/settings" "$work/settings-before"
echo "ONLY_OURS_PASS_ON=1" >> "$work/settings"
: > "$work/no-build"
! release || fail "released without a build"
grep -q "as ONLY_OURS_PASS_ON says" "$work/said" || fail "didn't go on although the settings allow it"
rm "$work/no-build" "$work/nobody-between"
mv "$work/settings-before" "$work/settings"
echo 1 > "$work/out/last-version-code"

for file in haydn-2.apk index.html servers.json latest.json; do
  echo "$file" > "$work/no-copy"
  echo 1 > "$work/out/last-version-code"
  rm -f "$work/out/haydn-2.apk"
  ! release || fail "went on without $file"
  grep -q "disk full" "$work/said" || fail "stopped for another reason than $file"
  is "$(seen fi)" 1 "after $file could not be copied"
done
rm "$work/no-copy"

# A number is never used twice, whatever went wrong after it was taken.
: > "$work/no-build"
! release || fail "released without a build"
rm "$work/no-build"
release || fail "after a failed build"
is "$(seen fi)" 4 "the number after a failed copy and a failed build"

for library in libcoppice_mobile.so libcoppice_mobile_jni.so libhaydn_quil_delivery.so libhaydn_photo.so; do
  echo "$library" > "$work/no-library"
  ! release || fail "released without $library"
  grep -q "$library is missing" "$work/said" || fail "nothing said about $library"
  is "$(seen fi)" 4 "announced without $library"
done
rm "$work/no-library"

# Nothing is built or signed with other libraries than the source belongs to.
refused() { # reason, what is said
  ! release || fail "released $1"
  grep -q "$2" "$work/said" || fail "nothing said $1"
  is "$(cat "$work/out/last-version-code")" 8 "the number $1"
}
echo other > "$libraries/libcoppice_mobile.so"
refused "with another library" "wasn't built from"
for commit in decade c0ffee-changed; do build_libraries $commit; refused "with a library from $commit" "wasn't built from"; done
rm "$libraries/built-from"
refused "with a library from nowhere" "wasn't built from"
build_libraries c0ffee
echo other > "$libraries/libhaydn_quil_delivery.so"
refused "with another library for Quilibrium" "library for Quilibrium wasn't built from"
build_libraries c0ffee
rm "$libraries/quil-built-from"
refused "with a library for Quilibrium from nowhere" "library for Quilibrium wasn't built from"
build_libraries c0ffee
echo other > "$libraries/libhaydn_photo.so"
refused "with another library for photos" "library for photos wasn't built from"
build_libraries c0ffee
rm "$libraries/photo-built-from"
refused "with a library for photos from nowhere" "library for photos wasn't built from"
build_libraries c0ffee
: > "$work/other-pin"
refused "with another source of the library" "isn't what this app was checked with"
rm "$work/other-pin"
echo " M app.kt" > "$work/changes"
refused "with changes" "Commit your changes"
rm "$work/changes"
# The number of an app that was built is used up.
while_built() { # what changes, what is said
  : > "$work/change-$1"
  ! release || fail "released although the $1 changed while it was built"
  grep -q "$2" "$work/said" || fail "nothing said about the changed $1"
  is "$(seen fi)" 4 "announced although the $1 changed"
  rm "$work/change-$1"
  echo 8 > "$work/out/last-version-code"
}
while_built source "Commit your changes"
rm "$work/changes"
while_built commit "Another commit was checked out"
rm "$work/commit"
for version in . 1..2 .1 1. 1a; do
  ! sh "$work/mobile/release/release.sh" "$work/settings" "$version" "New" > "$work/said" 2>&1 || fail "took the version $version"
  grep -q "must look like" "$work/said" || fail "another reason for the version $version"
done
: > "$work/no-status"
refused "without knowing the changes" "Git can't say"
rm "$work/no-status"

# Settings that phones would refuse, or that would let one person decide alone
cp "$work/settings" "$work/good-settings"
with() { cp "$work/good-settings" "$work/settings"; echo "$1" >> "$work/settings"; }
with "CRASH_REPORTS=https://fi.example"
refused "crash reports that go there directly" "needs CRASH_THROUGH"
with "CRASH_REPORTS=https://fi.example CRASH_THROUGH=https://pl.example,https://fi.example"
refused "crash reports that go through the server that keeps them" "needs other servers"
with "CRASH_REPORTS=http://fi.example CRASH_THROUGH=https://pl.example"
refused "crash reports without encryption" "isn't with https"
with "BUILD_TYPE=debug"
refused "a test build" "BUILD_TYPE is debug"
export HAYDN_ALLOW_CHANGES=1
refused "a test build to servers" "without PUBLISH_TO"
cp "$work/good-settings" "$work/settings"
echo other > "$libraries/libcoppice_mobile.so"
refused "an app to servers that nobody checked" "without PUBLISH_TO"
build_libraries c0ffee
unset HAYDN_ALLOW_CHANGES
with "SERVERS=http://fi.example"
refused "with a spare server without encryption" "isn't with https"
with "SERVERS=https://fi.example,https://spare.example/haydn/"
refused "with a path behind a spare server" "without what follows it: https://spare.example/haydn"
with "SERVERS='https://fi.example https://spare.example'"
refused "with two spare servers without a comma" "needs a comma"
openssl genpkey -algorithm RSA -out "$work/rsa" 2> /dev/null
openssl pkey -in "$work/rsa" -pubout -out "$work/rsa.pub"
with "RELEASE_KEY=$work/rsa"
refused "with a release key that phones can't check" "RELEASE_KEY isn't a key for P-256"
with "LIST_KEYS='$work/anna.pub $work/ben.pub $work/rsa.pub'"
refused "with a list key that phones can't check" "LIST_KEYS names a key that isn't for P-256"
with "RELEASE_KEY=$work/anna"
refused "with another release key" "isn't the key of the last release"
with "LIST_KEYS='$work/anna.pub $work/anna.pub $work/anna.pub'"
refused "with one key three times" "the same key twice"
with "LIST_KEYS='$work/anna.pub $work/ben.pub'"
refused "with two keys" "only 2 of the three"
cp "$work/good-settings" "$work/settings"
list_of https://fi.example anna
refused "with one signature" "Only 1 of 3"
list_of http://fi.example anna ben
refused "with a server without encryption" "Not with https"
list_of https://de.example anna ben
refused "with another list of the same number" "has number 1, and the one of the last release has 1"
list_number=2 list_of https://de.example anna ben
cp "$work/out/servers.json" "$work/published-list"
cp "$work/servers.json" "$work/out/servers.json"
list_number=1 list_of https://fi.example anna ben
refused "with an older list" "has number 1, and the one of the last release has 2"
cp "$work/published-list" "$work/out/servers.json"
for what in other-signer:KEYSTORE debuggable:"test build"; do
  echo theirs > "$work/${what%%:*}"
  ! release || fail "released with $what"
  rm "$work/${what%%:*}"
  grep -q "${what#*:}" "$work/said" || fail "nothing said about $what"
  is "$(seen fi)" 4 "announced with $what"
  echo 6 > "$work/out/last-version-code"
done

# Nor is an app from another build announced.
echo 1 > "$work/other-code"
! release || fail "released an app with another number"
rm "$work/other-code"
grep -q "another app than version" "$work/said" || fail "nothing said about the app's number"
echo 6 > "$work/out/last-version-code"
echo old > "$work/mobile/androidApp/build/outputs/apk/release/a-old.apk"
: > "$work/no-library"

mkdir "$work/out/.running"
! release || fail "two releases at once"
grep -q "delete the folder" "$work/said" || fail "nothing said about the other release"
[ -e "$work/out/.running" ] || fail "the other release lost its place"
rmdir "$work/out/.running"

: > "$work/pl/down"
! release || fail "a server that is down went unnoticed"
grep -q "pl didn't take" "$work/said" || fail "nothing said about the server that is down"
is "$(seen fi)" 4 "announced before every server has the app"
rm "$work/pl/down"

: > "$work/out/last-version-code"
! release || fail "started again at 1"
for old in 2 none; do
  echo "$old" > "$work/out/last-version-code"
  [ "$old" != none ] || rm "$work/out/last-version-code"
  ! release || fail "used a number again"
  grep -q "haydn-7.apk is there" "$work/said" || fail "nothing said about the number"
done
# A zero in front would make it another number: 010 is 8 for the shell.
for old in 008 010; do
  echo "$old" > "$work/out/last-version-code"
  ! release || fail "took $old for a number"
  grep -q "last-version-code is damaged" "$work/said" || fail "nothing said about $old"
done
# After a restore the apps may be missing, but the last announcement still knows its number.
echo 2 > "$work/out/last-version-code"
mkdir "$work/kept"; mv "$work/out/"haydn-[3-9].apk "$work/kept/"
! release || fail "used a number again that only latest.json knows"
grep -q "phones would ignore release 3" "$work/said" || fail "nothing said about the last announcement"
# Nor does another Android key go unnoticed then.
mv "$work/out/"haydn-*.apk "$work/kept/"
echo 7 > "$work/out/last-version-code"
echo theirs > "$work/other-signer"
! release || fail "released with another KEYSTORE after a restore"
grep -q "KEYSTORE isn't the one" "$work/said" || fail "nothing said about KEYSTORE after a restore"
# Also when an app that was signed with it came back instead of the released one.
(cd "$work" && echo theirs > signer && zip -q out/haydn-7.apk signer)
! release || fail "trusted an app that isn't the announced one"
grep -q "isn't signed with the key that" "$work/said" || fail "nothing said about the app that isn't the announced one"
rm "$work/signer" "$work/out/haydn-7.apk"
rm "$work/other-signer"
# With the right one it goes on.
cp "$work/out/latest.json" "$work/kept/"
release || fail "a release after a restore without the apps"
is "$(announced fi signer)" ours "the signer"
grep -q "<code>ours</code>" "$work/out/index.html" || fail "the download page doesn't name the signer"
grep -q "Check your download.*ours" "$work/said" || fail "nothing said about the certificate in README.md"
rm "$work/out/"haydn-*.apk
mv "$work/kept/"* "$work/out/"

mkdir "$work/mobile/androidApp/build/.release-running"
echo 7 > "$work/out/last-version-code"
! release || fail "two releases in one build folder"
[ -d "$work/mobile/androidApp/build/.release-running" ] || fail "the other release lost its place in the build folder"
rmdir "$work/mobile/androidApp/build/.release-running"

# The list that was checked is the one in the app and on the servers.
cp "$work/servers.json" "$work/checked-list"
: > "$work/change-list"
release || fail "a release while the list changes"
cmp -s "$work/checked-list" "$work/fi/servers.json" || fail "published a list that nobody checked"
echo "All release tests passed"
