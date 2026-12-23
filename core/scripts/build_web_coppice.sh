#!/bin/sh
# Builds the Coppice browser client from the pinned SDK and puts it where web/ loads it from.
# Needs: Rust with the wasm32-unknown-unknown target, zig, cmake, python3.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
sdk="$root/core/vendor/coppice-client/browser"
out=${COPPICE_WEB_BUILD:-"$root/target/coppice-web"}
dest="$root/web/vendor/coppice"

python3 -I "$root/core/scripts/verify_coppice_pin.py"
(cd "$sdk" && cargo fetch --locked --target wasm32-unknown-unknown)
# Newer Rust refuses functions supplied by the page unless told to expect them.
CARGO_TARGET_WASM32_UNKNOWN_UNKNOWN_RUSTFLAGS="-C link-arg=--allow-undefined" \
  python3 "$sdk/build.py" --client --output "$out"
mkdir -p "$dest"
cp "$out/coppice-client.wasm" "$sdk"/client/*.mjs "$dest/"
rm -f "$dest/node.mjs"
echo "Ready: $dest"
