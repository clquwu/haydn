#!/usr/bin/env bash
# Builds libhaydn_quil_delivery.so, which carries chats over Quilibrium and reads files from the Sia nodes.
# Usage: core/scripts/build_android_quil.sh [abi ...]   (default: arm64-v8a)
set -euo pipefail

core="$(cd "$(dirname "$0")/.." && pwd)"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$core/target}"
out_jni_libs="$core/../mobile/shared/src/androidMain/jniLibs"

case "$(uname -s)" in
    Darwin) host_tag="darwin-x86_64"; default_sdk="$HOME/Library/Android/sdk" ;; # universal binaries
    Linux) host_tag="linux-x86_64"; default_sdk="$HOME/Android/Sdk" ;;
    *) echo "Unsupported host: $(uname -s)" >&2; exit 1 ;;
esac
export ANDROID_HOME="${ANDROID_HOME:-$default_sdk}"
ndk_root="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
[ -n "$ndk_root" ] || ndk_root="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1 || true)"
bin="$ndk_root/toolchains/llvm/prebuilt/$host_tag/bin"
[ -d "$bin" ] || { echo "No Android NDK found under $ANDROID_HOME/ndk" >&2; exit 1; }
export ANDROID_NDK_HOME="$ndk_root" CMAKE_GENERATOR=Ninja
export CMAKE_TOOLCHAIN_FILE="$core/vendor/coppice-client/mobile/android/rust-toolchain.cmake"

[ "$#" -gt 0 ] || set -- arm64-v8a
for abi in "$@"; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
        *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
    esac
    suffix="${target//-/_}"
    upper="$(tr '[:lower:]' '[:upper:]' <<<"$suffix")"
    clang="$bin/${target}28-clang"
    # Without the last line, which is about the library.
    source_now() { sh "$core/scripts/quil_built_from.sh" "$core/Cargo.toml" | sed '$d'; }
    before="$(source_now)"
    env COPPICE_ANDROID_ABI="$abi" \
        "CC_$suffix=$clang" "CXX_$suffix=$clang++" "AR_$suffix=$bin/llvm-ar" \
        "CARGO_TARGET_${upper}_LINKER=$clang" \
        "CARGO_TARGET_${upper}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384" \
        cargo build --locked --manifest-path "$core/Cargo.toml" -p haydn-quil-delivery --lib --target "$target" --release
    [ "$(source_now)" = "$before" ] || { echo "The source was changed during the build. Build it again" >&2; exit 1; }
    mkdir -p "$out_jni_libs/$abi"
    # Moved into place in one step, so a build never sees half a file.
    "$bin/llvm-strip" --strip-unneeded "$CARGO_TARGET_DIR/$target/release/libhaydn_quil_delivery.so" -o "$out_jni_libs/$abi/.quil.new"
    mv "$out_jni_libs/$abi/.quil.new" "$out_jni_libs/$abi/libhaydn_quil_delivery.so"
    sh "$core/scripts/quil_built_from.sh" "$out_jni_libs/$abi/libhaydn_quil_delivery.so" >"$out_jni_libs/$abi/quil-built-from"
    ls -l "$out_jni_libs/$abi/libhaydn_quil_delivery.so"
done
