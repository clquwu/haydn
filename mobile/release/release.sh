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
type=${BUILD_TYPE:-release}
: "${RELEASE_KEY:?}" "${KEYSTORE:?}" "${KEY_ALIAS:?}" "${OUT:?}" "${SERVER_LIST:?}" "${LIST_KEYS:?}"
here=$(cd "$(dirname "$0")" && pwd)
mobile=$(dirname "$here")
tools=$(ls -d "${ANDROID_HOME:?}"/build-tools/* | sort -V | tail -1)
fail() { echo "$*" >&2; exit 1; }
case $version in *[!0-9.]* | '' | .* | *. | *..*) fail "The version must look like 0.3.0" ;; esac

# A test build can be opened up by anybody who holds the phone, and with HAYDN_ALLOW_CHANGES nobody checks what the app
# is made from. Neither ever goes to a server.
[ "$type" = release ] || [ -n "${HAYDN_ALLOW_CHANGES:-}" ] ||
  fail "BUILD_TYPE is $type. Only for a test on your own computer: with HAYDN_ALLOW_CHANGES=1 and without PUBLISH_TO"
[ -z "${HAYDN_ALLOW_CHANGES:-}" ] || [ -z "${PUBLISH_TO:-}" ] ||
  fail "HAYDN_ALLOW_CHANGES is set. Only for a test on your own computer, without PUBLISH_TO"

case ${HAYDN_SPACE:-} in "" | haydn://space/*"?code="*"&hub=https"*) ;; *) fail "HAYDN_SPACE isn't an invite link to a Space on a server with https" ;; esac

mkdir -p "$OUT"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# What the app is made from. Asked again after it was built, because that takes minutes.
check_source() {
  [ -z "${HAYDN_ALLOW_CHANGES:-}" ] || return 0
  changes=$(git -C "$mobile" status --porcelain) || fail "Git can't say whether everything is committed. Look at the message above"
  [ -z "$changes" ] || fail "Commit your changes first, so the release can be traced to its source"
  # The libraries aren't in the repository, so nobody would notice old or foreign ones.
  core=$mobile/../core
  libraries=$mobile/shared/src/androidMain/jniLibs/arm64-v8a
  python3 -I "$core/scripts/verify_coppice_pin.py" || fail "core/vendor/coppice-client isn't what this app was checked with. Look at the message above"
  {
    git -C "$core/vendor/coppice-client" rev-parse HEAD
    for library in libcoppice_mobile.so libcoppice_mobile_jni.so; do openssl dgst -sha256 -r "$libraries/$library" | cut -d' ' -f1; done
  } > "$work/built-from"
  cmp -s "$work/built-from" "$libraries/built-from" ||
    fail "The encryption library wasn't built from core/vendor/coppice-client as it is now. Build it with core/scripts/build_android_coppice.sh arm64-v8a, then run this script again"
  sh "$core/scripts/quil_built_from.sh" "$libraries/libhaydn_quil_delivery.so" > "$work/quil-built-from" &&
    cmp -s "$work/quil-built-from" "$libraries/quil-built-from" ||
    fail "The library for Quilibrium wasn't built from core as it is now. Build it with core/scripts/build_android_quil.sh arm64-v8a, then run this script again"
  sh "$core/scripts/photo_built_from.sh" "$libraries/libhaydn_photo.so" > "$work/photo-built-from" &&
    cmp -s "$work/photo-built-from" "$libraries/photo-built-from" ||
    fail "The library for photos wasn't built from core/haydn-photo as it is now. Build it with core/scripts/build_android_photo.sh arm64-v8a, then run this script again"
  commit=$(git -C "$mobile" rev-parse HEAD) || fail "Git can't say which commit this is. Look at the message above"
}
check_source
started_from=${commit:-}
# Two releases at once would get the same number, and phones would ignore one of them.
mkdir "$OUT/.running" || fail "Another release is being made. If that isn't so, one was cut off: delete the folder $OUT/.running and try again"
trap 'rm -rf "$work" "$OUT/.running"' EXIT
# And two into different folders would take each other's app, because there is one build folder.
building=$mobile/androidApp/build/.release-running
mkdir -p "${building%/*}"
mkdir "$building" || fail "Another release is being built here. If that isn't so, one was cut off: delete the folder $building and try again"
trap 'rm -rf "$work" "$OUT/.running" "$building"' EXIT
last=0
[ ! -e "$OUT/last-version-code" ] || last=$(cat "$OUT/last-version-code")
# With a zero in front, the shell would read it as another number.
case $last in '' | *[!0-9]* | 0?*) fail "$OUT/last-version-code is damaged. Write the highest number into it that a file haydn-NUMBER.apk in $OUT has" ;; esac
# After a restore, the number can be older than the files. Phones ignore an app with a number they already have.
highest=0
for built in "$OUT"/haydn-*.apk; do
  number=${built##*/haydn-}
  number=${number%.apk}
  case $number in '' | *[!0-9]*) continue ;; esac
  [ "$number" -le "$highest" ] || highest=$number
done
[ "$highest" -le "$last" ] || fail "$OUT/last-version-code says $last, but haydn-$highest.apk is there. Write $highest into it"
# Somebody who lost this folder would start again at 1. Phones ignore such an update, and nothing would compare the keys.
[ -n "${FIRST_VERSION_CODE:-}" ] || [ -e "$OUT/last-version-code" ] || [ -e "$OUT/latest.json" ] || [ "$highest" != 0 ] ||
  fail "There is no earlier release in $OUT. If Haydn was never released, set FIRST_VERSION_CODE=1. Otherwise bring that folder back from a backup, or put latest.json from one of your servers and its version_code as last-version-code into it"
case ${FIRST_VERSION_CODE:-1} in *[!0-9]* | 0*) fail "FIRST_VERSION_CODE must be a number from 1" ;; esac
code=$((last > ${FIRST_VERSION_CODE:-1} - 1 ? last + 1 : ${FIRST_VERSION_CODE:-1}))
# Phones refuse a release that breaks these rules, see AppRelease.kt. Nobody would get the update.
case ${MIN_VERSION_CODE:-0} in *[!0-9]* | 0?*) fail "MIN_VERSION_CODE must be a number" ;; esac
[ "${MIN_VERSION_CODE:-0}" -le "$code" ] || fail "MIN_VERSION_CODE is ${MIN_VERSION_CODE:-0}, but this release is only $code"
"$here/with-key.sh" public "$RELEASE_KEY" > "$work/public"
public=$(sed '/^-/d' "$work/public" | tr -d '\n')
[ -n "$public" ] || fail "The release key can't be read"
# How a public key of this kind begins. openssl signs with others too, but phones would refuse every update after this one.
p256=MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE
case $public in "$p256"*) ;; *) fail "RELEASE_KEY isn't a key for P-256. Phones would refuse its signatures. Make one with make-key.sh" ;; esac
# Phones only take an update that is signed with the same two keys as the app they have.
other_key="Phones that have Haydn would refuse this release. Correct the settings"
if [ -e "$OUT/latest.json" ]; then
  python3 -I - "$OUT/latest.json" "$work" <<'P'
import base64, json, sys
from pathlib import Path
file, work = json.load(open(sys.argv[1])), Path(sys.argv[2])
(work / "last").write_bytes(b"haydn-app-release-v1\n" + base64.b64decode(file["release"]))
(work / "last-signature").write_bytes(base64.b64decode(file["signature"]))
release = json.loads(base64.b64decode(file["release"]))
(work / "last-number").write_text(str(release["version_code"]))
(work / "last-signer").write_text(release["signer"])
P
  openssl dgst -sha256 -verify "$work/public" -signature "$work/last-signature" "$work/last" > /dev/null 2>&1 ||
    fail "RELEASE_KEY isn't the key of the last release in $OUT. $other_key"
  # The app itself may be missing after a restore.
  [ "$(cat "$work/last-number")" -lt "$code" ] || fail "$OUT/latest.json is release $(cat "$work/last-number"), so phones would ignore release $code. Write $(cat "$work/last-number") into $OUT/last-version-code"
fi

# Everything below uses this copy, whatever happens to the file meanwhile.
cp "$SERVER_LIST" "$work/servers.json"
# A new user gets their first servers from this list, so the app is useless without a list that it accepts.
listed=$(python3 -I - "$work/servers.json" "$work" "$type" <<'P'
import base64, json, sys
from pathlib import Path
file, work = json.load(open(sys.argv[1])), Path(sys.argv[2])
text = base64.b64decode(file["list"])
(work / "list").write_bytes(b"haydn-list-release-v1\n" + text)
for n, signature in enumerate(file["signatures"]):
    (work / f"list-signature-{n}").write_bytes(base64.b64decode(signature))
servers = json.loads(text)["servers"]
# Released apps refuse to talk without encryption.
bad = [a for s in servers for a in (s["address"], s.get("spaces") or "https://") if sys.argv[3] == "release" and not a.startswith("https://")]
if bad:
    sys.exit("Not with https://: " + ", ".join(bad))
print(", ".join(s["address"] for s in servers))
P
) && [ -n "$listed" ] || fail "$SERVER_LIST names no server, or one that the app can't reach"
# Phones ignore a list that is older than theirs, but new users would get their first servers from it.
if [ -s "$OUT/servers.json" ]; then
  older=$(python3 -I - "$OUT/servers.json" "$work/list" <<'P'
import base64, json, sys
last = base64.b64decode(json.load(open(sys.argv[1]))["list"])
new = open(sys.argv[2], "rb").read().split(b"\n", 1)[1]
before, now = json.loads(last)["version"], json.loads(new)["version"]
if now < before or now == before and new != last:
    print(f"has number {now}, and the one of the last release has {before}")
P
) || fail "$OUT/servers.json can't be read"
  [ -z "$older" ] || fail "$SERVER_LIST $older. Make and sign a list with a higher number with list.sh"
fi
list_keys='' keys=0 signed=0
for key in $LIST_KEYS; do
  [ -r "$key" ] || fail "LIST_KEYS names $key, and there is no such file that can be read"
  public_key=$(sed '/^-/d' "$key" | tr -d '\n')
  case $public_key in "$p256"*) ;; *) fail "LIST_KEYS names a key that isn't for P-256. Phones would refuse its signatures: $key" ;; esac
  # The same key twice would let one person decide alone.
  case ",$list_keys," in *",$public_key,"*) fail "LIST_KEYS names the same key twice: $key" ;; esac
  list_keys="$list_keys${list_keys:+,}$public_key"
  keys=$((keys + 1))
  for signature in "$work"/list-signature-*; do
    openssl dgst -sha256 -verify "$key" -signature "$signature" "$work/list" > /dev/null 2>&1 && signed=$((signed + 1)) && break
  done
done
[ "$type" != release ] || [ "$keys" -ge 3 ] || fail "LIST_KEYS names only $keys of the three people"
[ "$signed" -ge $((keys / 2 + 1)) ] || fail "Only $signed of $keys people have signed $SERVER_LIST"
echo "Servers in this release: $listed"
# Phones that lose all their servers find updates and new servers only here, and it can't be changed on them later.
# Without a / at the end, as the app compares them.
SERVERS=$(printf '%s\n' "${SERVERS:-}" | tr ',' '\n' | sed -e 's/^[[:space:]]*//' -e 's:[/[:space:]]*$::' -e '/^$/d' | paste -s -d , -)
[ -n "$SERVERS" ] || fail "SERVERS is empty. Name the servers that every phone can ask for updates"
case $SERVERS in *[[:space:]]*) fail "SERVERS needs a comma between two servers: $SERVERS" ;; esac
for server in $(printf '%s' "$SERVERS" | tr ',' ' '); do
  case $server in https://?*) ;; *) [ "$type" != release ] || fail "SERVERS names one that isn't with https://: $server" ;; esac
  # The app adds its own path.
  case ${server#*://} in *[/?#]*) fail "SERVERS needs only the address of the server, without what follows it: $server" ;; esac
done
# A report that went straight to the server that keeps it would show it the sender's address.
CRASH_REPORTS=${CRASH_REPORTS:-} CRASH_THROUGH=${CRASH_THROUGH:-}
if [ -n "$CRASH_REPORTS" ]; then
  [ -n "$CRASH_THROUGH" ] || fail "CRASH_REPORTS needs CRASH_THROUGH, another server that passes the reports on"
  for server in "$CRASH_REPORTS" $(printf '%s' "$CRASH_THROUGH" | tr ',' ' '); do
    case $server in https://?*) ;; *) [ "$type" != release ] || fail "This server for crash reports isn't with https://: $server" ;; esac
    case ${server#*://} in *[!A-Za-z0-9.:-]*) fail "CRASH_REPORTS and CRASH_THROUGH need only the address of a server: $server" ;; esac
  done
  case ",$CRASH_THROUGH," in *",$CRASH_REPORTS,"* | *[[:space:]]*) fail "CRASH_THROUGH needs other servers than CRASH_REPORTS, with a comma between two" ;; esac
fi
mkdir "$work/assets"
cp "$work/servers.json" "$work/assets/servers.json"
# The app's own code has the last word.
cp "$work/servers.json" "$work/list-to-check"
(cd "$mobile" && HAYDN_CHECK_LIST=$work/list-to-check HAYDN_CHECK_LIST_KEYS=$list_keys sh gradlew -q :shared:testAndroidHostTest --rerun \
  --tests chat.haydn.shared.SignedFilesTest.theListForARelease) && [ -s "$work/list-to-check.accepted" ] ||
  fail "The app doesn't accept $SERVER_LIST. Look for the reason above, then at the servers.txt that it was made from:
- Every server is there only once, and its addresses are in lower case, without a / or :443 at the end.
- The name of who runs it has at most 60 letters, and the country at most 40.
- The list's own number is 1 or more, and LIST_KEYS names each key only once.
Correct it, then make and sign the list again with list.sh."
# Otherwise our own servers pass requests on for each other, and whoever runs them sees both the IP address and the chat.
if [ -s "$work/list-to-check.between" ]; then
  echo "Passes requests on to ours: $(cat "$work/list-to-check.between")"
elif [ "${ONLY_OURS_PASS_ON:-}" = 1 ]; then
  echo "Nobody else passes requests on to our servers, as ONLY_OURS_PASS_ON says"
else
  fail "$SERVER_LIST names no server of somebody else that passes requests on, so our own servers would see both IP addresses and chats. Add one and sign the list again with list.sh. If it has to go without, set ONLY_OURS_PASS_ON=1"
fi

# This number is used up now, even if something goes wrong below.
echo "$code" > "$OUT/last-version-code.part"
mv "$OUT/last-version-code.part" "$OUT/last-version-code"

# An app from an earlier build must not be taken for the new one.
rm -f "$mobile/androidApp/build/outputs/apk/$type/"*.apk "$mobile/androidApp/build/outputs/mapping/$type/mapping.txt"
(cd "$mobile" && sh gradlew -q ":androidApp:assemble$(printf '%s' "$type" | cut -c1 | tr a-z A-Z)$(printf '%s' "$type" | cut -c2-)" \
  "-Phaydn.releaseKey=$public" "-Phaydn.releaseServers=$SERVERS" \
  -Phaydn.updater=true -Phaydn.linkedBrowser=false "-Phaydn.listKeys=$list_keys" "-Phaydn.serverList=$work/assets" "-Phaydn.space=${HAYDN_SPACE:-}" "-Phaydn.crashServer=$CRASH_REPORTS" "-Phaydn.crashForwarders=$CRASH_THROUGH" "-Phaydn.versionCode=$code" "-Phaydn.version=$version")
set -- "$mobile/androidApp/build/outputs/apk/$type/"*.apk
[ $# = 1 ] && [ -e "$1" ] || fail "Gradle made no app, or more than one: $*"
built=$1
check_source
[ "${commit:-}" = "$started_from" ] || fail "Another commit was checked out while the app was built. Nothing was published. Run this script again"
"$tools/aapt2" dump badging "$built" > "$work/badging"
[ "$type" != release ] || ! grep -q '^application-debuggable' "$work/badging" || fail "Gradle made a test build"
inside=$(sed -n 1p "$work/badging")
case $inside in
"package: name='chat.haydn.app' versionCode='$code' versionName='$version'"*) ;;
*) fail "Gradle made another app than version $version ($code): $inside" ;;
esac
grep -q "android.permission.REQUEST_INSTALL_PACKAGES" "$work/badging" || fail "Gradle made an app that can't update itself"
# They aren't in the repository, and Gradle builds an app without them that can't open any account.
for library in libcoppice_mobile.so libcoppice_mobile_jni.so libhaydn_quil_delivery.so libhaydn_photo.so; do
  python3 -I -c 'import sys, zipfile; sys.exit(sys.argv[2] not in zipfile.ZipFile(sys.argv[1]).namelist())' "$built" "lib/arm64-v8a/$library" ||
    fail "$library is missing in the app. Build it with core/scripts/build_android_coppice.sh, build_android_quil.sh or build_android_photo.sh arm64-v8a, then run this script again"
done
"$tools/zipalign" -f -P 16 4 "$built" "$work/aligned.apk"
apk=haydn-$code.apk
# The password comes from KEYSTORE_PASSWORD, or apksigner asks for it.
[ -z "${KEYSTORE_PASSWORD:-}" ] || export KEYSTORE_PASSWORD
"$tools/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" ${KEYSTORE_PASSWORD:+--ks-pass env:KEYSTORE_PASSWORD} \
  --v4-signing-enabled false --out "$work/$apk" "$work/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 28 "$work/$apk"
signer_of() { # app
  "$tools/apksigner" verify --min-sdk-version 28 --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: *//p' | sort -u | paste -s -d ' ' -
}
signer=$(signer_of "$work/$apk")
[ -n "$signer" ] || fail "The certificate of the new app can't be read"
# The last app may be missing after a restore, but its announcement says who signed it.
last_signer=$(cat "$work/last-signer" 2> /dev/null || :)
if [ -e "$OUT/haydn-$highest.apk" ]; then
  kept_signer=$(signer_of "$OUT/haydn-$highest.apk")
  [ -n "$kept_signer" ] || fail "The certificate of $OUT/haydn-$highest.apk can't be read"
  [ "${last_signer:-$kept_signer}" = "$kept_signer" ] || fail "$OUT/haydn-$highest.apk isn't signed with the key that $OUT/latest.json names. Remove whichever isn't from the last release"
  last_signer=$kept_signer
fi
if [ -n "$last_signer" ]; then
  [ "$signer" = "$last_signer" ] || fail "KEYSTORE isn't the one of the last release in $OUT. $other_key"
fi
[ "$(wc -c < "$work/$apk")" -le $((400 * 1024 * 1024)) ] || fail "The app is bigger than the 400 MB that phones accept"

hash=$(openssl dgst -sha256 -r "$work/$apk" | cut -d' ' -f1)
[ "${#hash}" = 64 ] || fail "The app's checksum can't be made"
python3 -I - "$code" "$version" "${MIN_VERSION_CODE:-0}" "$apk" "$work/$apk" "$notes" "$SERVERS" "$signer" "$hash" > "$work/release.json" <<'P'
import json, os, sys, time
code, version, oldest, name, path, notes, servers, signer, digest = sys.argv[1:]
print(json.dumps({
    "version_code": int(code), "version": version, "min_version_code": int(oldest), "made_at_ms": int(time.time() * 1000),
    "file": name, "size": os.path.getsize(path), "sha256": digest, "notes": notes,
    "servers": servers.split(","), "signer": signer,
}))
P
{ printf 'haydn-app-release-v1\n'; cat "$work/release.json"; } > "$work/text"
"$here/with-key.sh" sign "$RELEASE_KEY" < "$work/text" > "$work/signature"
openssl dgst -sha256 -verify "$work/public" -signature "$work/signature" "$work/text" > /dev/null || fail "The signature is wrong. Nothing was published."
printf '{"release":"%s","signature":"%s"}\n' "$(openssl base64 -A -in "$work/release.json")" "$(openssl base64 -A -in "$work/signature")" > "$work/latest.json"
megabytes=$((($(wc -c < "$work/$apk") + 999999) / 1000000))
sed -e "s/@APK@/$apk/g" -e "s/@VERSION@/$version/g" -e "s/@SHA256@/$hash/g" -e "s/@SIGNER@/$signer/g" -e "s/@SIZE@/$megabytes MB/g" "$here/download.html" > "$work/index.html"

# Needed to read this release's crash reports, see README.md. It says nothing that isn't in the source, and stays here.
names=$mobile/androidApp/build/outputs/mapping/$type/mapping.txt
[ "$type" != release ] || [ -s "$names" ] || fail "Gradle didn't write down which names it shortened: $names"
[ ! -s "$names" ] || gzip -9 -c "$names" > "$OUT/names-$code.txt.gz"

for file in "$apk" index.html servers.json latest.json; do
  # On lines of their own: in `a && b`, sh goes on when a fails.
  cp "$work/$file" "$OUT/$file.part"
  chmod 644 "$OUT/$file.part"
  mv "$OUT/$file.part" "$OUT/$file"
done
echo "Version $version ($code) is in $OUT"
grep -qi "$signer" "$here/../../README.md" ||
  echo "People can't check their first download yet: put this certificate under \"Check your download\" in README.md and push it: $signer" >&2

# The file that announces the release goes last, when every server already has the app itself.
for step in "$apk index.html servers.json" latest.json; do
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
