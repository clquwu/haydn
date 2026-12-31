#!/bin/sh
# What libhaydn_photo.so is built from, and the hash of the one given. The build saves this next to the library, and
# mobile/release/release.sh compares it. Usage: photo_built_from.sh LIBRARY
set -eu
core=$(cd "$(dirname "$0")/.." && pwd)
# On lines of their own, because only there a failure of Git ends the script.
changes=$(git -C "$core" status --porcelain -- haydn-photo)
git -C "$core" rev-parse --verify --quiet HEAD:./haydn-photo || echo "haydn-photo isn't committed"
[ -z "$changes" ] || echo changed
hash=$(openssl dgst -sha256 -r "$1")
echo "${hash%% *}"
