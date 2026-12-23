#!/bin/sh
# Tests release.sh with stand-ins for Gradle, Android's tools and ssh. Run it without arguments. It builds and sends nothing.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fail() { echo "FAILED: $*" >&2; cat "$work/said" >&2; exit 1; }
is() { [ "$1" = "$2" ] || fail "$3: expected '$2', got '$1'"; }
export WORK="$work" ANDROID_HOME="$work/sdk" HAYDN_ALLOW_CHANGES=1 PATH="$work/bin:$PATH"
mkdir -p "$work/bin" "$work/sdk/build-tools/1" "$work/mobile" "$work/fi" "$work/pl"
cp -R "$here" "$work/mobile/release"

cat > "$work/mobile/gradlew" <<'S'
case "$*" in
*:shared:testAndroidHostTest*) [ ! -e "$WORK/refuse" ] || exit 1; echo ok > "$HAYDN_CHECK_LIST.accepted" ;;
*) [ ! -e "$WORK/no-build" ] || exit 1
  mkdir -p androidApp/build/outputs/apk/release; echo "$*" > androidApp/build/outputs/apk/release/app.apk ;;
esac
S
cat > "$work/sdk/build-tools/1/zipalign" <<'S'
#!/bin/sh
exec cp "$5" "$6"
S
cat > "$work/sdk/build-tools/1/apksigner" <<'S'
#!/bin/sh
[ "$1" = sign ] || exit 0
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

openssl ecparam -name prime256v1 -genkey -noout -out "$work/key"
openssl pkey -in "$work/key" -pubout -out "$work/key.pub"
printf '{"version":1,"made_at_ms":1,"servers":[{"address":"https://fi.example"}]}' > "$work/list"
{ printf 'haydn-list-release-v1\n'; cat "$work/list"; } | openssl dgst -sha256 -sign "$work/key" > "$work/signature"
printf '{"list":"%s","signatures":["%s"]}' "$(openssl base64 -A -in "$work/list")" "$(openssl base64 -A -in "$work/signature")" > "$work/servers.json"
cat > "$work/settings" <<S
RELEASE_KEY=$work/key KEYSTORE=$work/none KEY_ALIAS=haydn OUT=$work/out SERVER_LIST=$work/servers.json LIST_KEYS=$work/key.pub
SERVERS=https://fi.example PUBLISH_TO="fi:. pl:."
S
release() { sh "$work/mobile/release/release.sh" "$work/settings" 0.3.0 "New" > "$work/said" 2>&1; }
# The number that a phone sees on a server
seen() { sed 's/.*"release":"\([^"]*\)".*/\1/' "$work/$1/latest.json" | openssl base64 -d -A | sed 's/.*"version_code": \([0-9]*\).*/\1/'; }

release || fail "a release"
is "$(seen fi) $(seen pl)" "1 1" "the first release"
grep -q "haydn.versionCode=1 " "$work/fi/haydn-1.apk" || fail "the app has another number"

: > "$work/refuse"
! release || fail "released with a list that the app refuses"
rm "$work/refuse"
grep -q "doesn't accept" "$work/said" || fail "nothing said about the list"
is "$(ls "$work/out")" "$(printf 'haydn-1.apk\nindex.html\nlast-version-code\nlatest.json')" "after a refused list"

for file in haydn-2.apk index.html latest.json; do
  echo "$file" > "$work/no-copy"
  echo 1 > "$work/out/last-version-code"
  ! release || fail "went on without $file"
  is "$(seen fi)" 1 "after $file could not be copied"
done
rm "$work/no-copy"

# A number is never used twice, whatever went wrong after it was taken.
: > "$work/no-build"
! release || fail "released without a build"
rm "$work/no-build"
release || fail "after a failed build"
is "$(seen fi)" 4 "the number after a failed copy and a failed build"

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
echo "All release tests passed"
