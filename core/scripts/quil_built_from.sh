#!/bin/sh
# What libhaydn_quil_delivery.so is built from, and the hash of the one given. The build saves this next to the library, and
# mobile/release/release.sh compares it. Usage: quil_built_from.sh LIBRARY
set -eu
core=$(cd "$(dirname "$0")/.." && pwd)
source="haydn-quil-client haydn-quil-delivery haydn-sia-reader Cargo.toml Cargo.lock"
git -C "$core/vendor/coppice-client" rev-parse HEAD
# On lines of their own, because only there a failure of Git ends the script.
changes=$(git -C "$core" status --porcelain -- $source vendor/coppice-client)
for part in $source; do git -C "$core" rev-parse --verify --quiet "HEAD:./$part" || echo "$part isn't committed"; done
[ -z "$changes" ] || echo changed
hash=$(openssl dgst -sha256 -r "$1")
echo "${hash%% *}"
