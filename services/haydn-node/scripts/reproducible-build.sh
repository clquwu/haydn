#!/usr/bin/env bash
set -euo pipefail

# Deterministic reproducible build for haydn-node (services/haydn-relay)
export SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-1704067200}"
export RUSTFLAGS="--remap-path-prefix=$(pwd)=/haydn -C debuginfo=0 -C strip=symbols -C codegen-units=1"

REPO_ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$REPO_ROOT"

cargo build --release --locked --bin haydn-relay
BIN="$REPO_ROOT/target/release/haydn-relay"
SHA=$(sha256sum "$BIN" | awk '{print $1}')

echo "Built reproducible haydn-relay binary:"
echo "  Path:   $BIN"
echo "  SHA256: $SHA"
