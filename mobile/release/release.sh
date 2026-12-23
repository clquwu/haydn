#!/bin/sh
# Builds, signs and publishes a release of the app. One command:
#   mobile/release/release.sh SETTINGS VERSION "What is new"
# SETTINGS is a file on your own computer, outside this repository. See settings.example.
# Android's own signing key and the release key are different keys. An update needs both.
set -eu
umask 077
settings=${1:?usage: release.sh SETTINGS VERSION NOTES}
version=${2:?usage: release.sh SETTINGS VERSION NOTES}
notes=${3:?usage: release.sh SETTINGS VERSION NOTES}
. "$settings"
: "${RELEASE_KEY:?}" "${KEYSTORE:?}" "${KEY_ALIAS:?}" "${OUT:?}" "${SERVER_LIST:?}" "${LIST_KEYS:?}"
here=$(cd "$(dirname "$0")" && pwd)
mobile=$(dirname "$here")
tools=$(ls -d "${ANDROID_HOME:?}"/build-tools/* | sort -V | tail -1)
fail() { echo "$*" >&2; exit 1; }
case $version in *[!0-9.]* | '') fail "The version must look like 0.3.0" ;; esac
[ -n "${HAYDN_ALLOW_CHANGES:-}" ] || [ -z "$(git -C "$mobile" status --porcelain)" ] || fail "Commit your changes first, so the release can be traced to its source"

mkdir -p "$OUT"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# Two releases at once would get the same number, and phones would ignore one of them.
mkdir "$OUT/.running" || fail "Another release is being made. If that isn't so, one was cut off: delete the folder $OUT/.running and try again"
trap 'rm -rf "$work" "$OUT/.running"' EXIT
last=0
[ ! -e "$OUT/last-version-code" ] || last=$(cat "$OUT/last-version-code")
case $last in '' | *[!0-9]*) fail "$OUT/last-version-code is damaged. Write the highest number into it that a file haydn-NUMBER.apk in $OUT has" ;; esac
code=$((last > ${FIRST_VERSION_CODE:-1} - 1 ? last + 1 : ${FIRST_VERSION_CODE:-1}))
# Phones refuse a release that breaks these rules, see AppRelease.kt. Nobody would get the update.
case ${MIN_VERSION_CODE:-0} in *[!0-9]*) fail "MIN_VERSION_CODE must be a number" ;; esac
[ "${MIN_VERSION_CODE:-0}" -le "$code" ] || fail "MIN_VERSION_CODE is ${MIN_VERSION_CODE:-0}, but this release is only $code"
"$here/with-key.sh" public "$RELEASE_KEY" > "$work/public"
public=$(sed '/^-/d' "$work/public" | tr -d '\n')
[ -n "$public" ] || fail "The release key can't be read"

# A new user gets their first servers from this list, so the app is useless without a list that it accepts.
listed=$(python3 -I - "$SERVER_LIST" "$work" <<'P'
import base64, json, sys
from pathlib import Path
file, work = json.load(open(sys.argv[1])), Path(sys.argv[2])
text = base64.b64decode(file["list"])
(work / "list").write_bytes(b"haydn-list-release-v1\n" + text)
for n, signature in enumerate(file["signatures"]):
    (work / f"list-signature-{n}").write_bytes(base64.b64decode(signature))
print(", ".join(s["address"] for s in json.loads(text)["servers"]))
P
) && [ -n "$listed" ] || fail "$SERVER_LIST names no server"
list_keys='' keys=0 signed=0
for key in $LIST_KEYS; do
  list_keys="$list_keys${list_keys:+,}$(sed '/^-/d' "$key" | tr -d '\n')"
  keys=$((keys + 1))
  for signature in "$work"/list-signature-*; do
    openssl dgst -sha256 -verify "$key" -signature "$signature" "$work/list" > /dev/null 2>&1 && signed=$((signed + 1)) && break
  done
done
[ "$signed" -ge $((keys / 2 + 1)) ] || fail "Only $signed of $keys people have signed $SERVER_LIST"
echo "Servers in this release: $listed"
# Phones that lose all their servers find updates and new servers only here, and it can't be changed on them later.
[ -n "${SERVERS:-}" ] || fail "SERVERS is empty. Name the servers that every phone can ask for updates"
mkdir "$work/assets"
cp "$SERVER_LIST" "$work/assets/servers.json"
# The app's own code has the last word.
cp "$SERVER_LIST" "$work/list-to-check"
(cd "$mobile" && HAYDN_CHECK_LIST=$work/list-to-check HAYDN_CHECK_LIST_KEYS=$list_keys sh gradlew -q :shared:testAndroidHostTest --rerun \
  --tests chat.haydn.shared.SignedFilesTest.theListForARelease) && [ -s "$work/list-to-check.accepted" ] ||
  fail "The app doesn't accept $SERVER_LIST. Look for the reason above, then at the servers.txt that it was made from:
- Every server is there only once, and its addresses are in lower case, without a / or :443 at the end.
- The name of who runs it has at most 60 letters, and the country at most 40.
- The list's own number is 1 or more, and LIST_KEYS names each key only once.
Correct it, then make and sign the list again with list.sh."

# This number is used up now, even if something goes wrong below.
echo "$code" > "$OUT/last-version-code.part"
mv "$OUT/last-version-code.part" "$OUT/last-version-code"

type=${BUILD_TYPE:-release}
(cd "$mobile" && sh gradlew -q ":androidApp:assemble$(printf '%s' "$type" | cut -c1 | tr a-z A-Z)$(printf '%s' "$type" | cut -c2-)" \
  "-Phaydn.releaseKey=$public" "-Phaydn.releaseServers=${SERVERS:-}" \
  "-Phaydn.listKeys=$list_keys" "-Phaydn.serverList=$work/assets" "-Phaydn.versionCode=$code" "-Phaydn.version=$version")
built=$(ls "$mobile/androidApp/build/outputs/apk/$type/"*.apk | head -1)
"$tools/zipalign" -f -P 16 4 "$built" "$work/aligned.apk"
apk=haydn-$code.apk
# The password comes from KEYSTORE_PASSWORD, or apksigner asks for it.
"$tools/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" ${KEYSTORE_PASSWORD:+--ks-pass env:KEYSTORE_PASSWORD} \
  --v4-signing-enabled false --out "$work/$apk" "$work/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 28 "$work/$apk"
[ "$(wc -c < "$work/$apk")" -le $((400 * 1024 * 1024)) ] || fail "The app is bigger than the 400 MB that phones accept"

python3 -I - "$code" "$version" "${MIN_VERSION_CODE:-0}" "$apk" "$work/$apk" "$notes" "${SERVERS:-}" > "$work/release.json" <<'P'
import hashlib, json, os, sys, time
code, version, oldest, name, path, notes, servers = sys.argv[1:]
with open(path, "rb") as f:
    digest = hashlib.file_digest(f, "sha256").hexdigest() if hasattr(hashlib, "file_digest") else hashlib.sha256(f.read()).hexdigest()
print(json.dumps({
    "version_code": int(code), "version": version, "min_version_code": int(oldest), "made_at_ms": int(time.time() * 1000),
    "file": name, "size": os.path.getsize(path), "sha256": digest, "notes": notes,
    "servers": [s.strip() for s in servers.split(",") if s.strip()],
}))
P
{ printf 'haydn-app-release-v1\n'; cat "$work/release.json"; } > "$work/text"
"$here/with-key.sh" sign "$RELEASE_KEY" < "$work/text" > "$work/signature"
openssl dgst -sha256 -verify "$work/public" -signature "$work/signature" "$work/text" > /dev/null || fail "The signature is wrong. Nothing was published."
printf '{"release":"%s","signature":"%s"}\n' "$(openssl base64 -A -in "$work/release.json")" "$(openssl base64 -A -in "$work/signature")" > "$work/latest.json"
hash=$(openssl dgst -sha256 -r "$work/$apk" | cut -d' ' -f1)
megabytes=$((($(wc -c < "$work/$apk") + 999999) / 1000000))
sed -e "s/@APK@/$apk/g" -e "s/@VERSION@/$version/g" -e "s/@SHA256@/$hash/g" -e "s/@SIZE@/$megabytes MB/g" "$here/download.html" > "$work/index.html"

for file in "$apk" index.html latest.json; do
  # On lines of their own: in `a && b`, sh goes on when a fails.
  cp "$work/$file" "$OUT/$file.part"
  chmod 644 "$OUT/$file.part"
  mv "$OUT/$file.part" "$OUT/$file"
done
echo "Version $version ($code) is in $OUT"

# The file that announces the release goes last, when every server already has the app itself.
for step in "$apk index.html" latest.json; do
  for target in ${PUBLISH_TO:-}; do
    host=${target%%:*}
    dir=${target#*:}
    for file in $step; do
      ssh "$host" "umask 022; cat > '$dir/$file.part' && mv '$dir/$file.part' '$dir/$file'" < "$OUT/$file" ||
        fail "$host didn't take $file, so this release isn't on every server. Look at the message above, then run this script again. The new release gets the next number"
    done
    echo "$host has: $step"
  done
done
