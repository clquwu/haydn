#!/usr/bin/env bash
# macOS/Linux counterpart of build_android_coppice.ps1. Keep the two in step.
# Usage: core/scripts/build_android_coppice.sh [abi ...]   (default: arm64-v8a x86_64)
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/../.." && pwd)"
coppice_root="$repo_root/core/vendor/coppice-client"
# Cargo and the copy below have to use the same one.
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$coppice_root/target}"
out_jni_libs="$repo_root/mobile/shared/src/androidMain/jniLibs"

case "$(uname -s)" in
    Darwin) host_tag="darwin-x86_64"; default_sdk="$HOME/Library/Android/sdk" ;; # universal binaries
    Linux) host_tag="linux-x86_64"; default_sdk="$HOME/Android/Sdk" ;;
    *) echo "Unsupported host: $(uname -s) (use build_android_coppice.ps1 on Windows)" >&2; exit 1 ;;
esac

export ANDROID_HOME="${ANDROID_HOME:-$default_sdk}"
ndk_root="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$ndk_root" ]; then
    ndk_root="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1 || true)"
fi
[ -n "$ndk_root" ] || { echo "No Android NDK found under $ANDROID_HOME/ndk" >&2; exit 1; }

toolchain_bin="$ndk_root/toolchains/llvm/prebuilt/$host_tag/bin"
[ -d "$toolchain_bin" ] || { echo "NDK LLVM bin directory not found: $toolchain_bin" >&2; exit 1; }

export ANDROID_NDK_HOME="$ndk_root"
export CMAKE_GENERATOR=Ninja
export CMAKE_TOOLCHAIN_FILE="$coppice_root/mobile/android/rust-toolchain.cmake"

[ "$#" -gt 0 ] || set -- arm64-v8a x86_64

for abi in "$@"; do
    out="$out_jni_libs/$abi"
    old="$(dirname "$out_jni_libs")/.jniLibs-old-$abi"
    # An earlier run was cut off between the two moves at the end.
    if [ -d "$old" ] && [ ! -e "$out" ]; then mv "$old" "$out"; fi
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android; suffix=aarch64_linux_android; upper=AARCH64_LINUX_ANDROID ;;
        x86_64) target=x86_64-linux-android; suffix=x86_64_linux_android; upper=X86_64_LINUX_ANDROID ;;
        *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
    esac
    clang="$toolchain_bin/${target}28-clang"
    [ -x "$clang" ] || { echo "Missing compiler wrapper: $clang" >&2; exit 1; }

    # What they are built from, for mobile/release/release.sh. On lines of their own, because only there a failure of Git
    # ends the script.
    commit="$(git -C "$coppice_root" rev-parse HEAD)"
    changes="$(git -C "$coppice_root" status --porcelain)"
    echo "=== Building coppice-mobile for $abi ($target) ==="
    env COPPICE_ANDROID_ABI="$abi" \
        "CC_$suffix=$clang" "CXX_$suffix=$clang++" "AR_$suffix=$toolchain_bin/llvm-ar" \
        "CARGO_TARGET_${upper}_LINKER=$clang" \
        "CARGO_TARGET_${upper}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384" \
        cargo build --manifest-path "$coppice_root/Cargo.toml" -p coppice-mobile --target "$target" --release

    # Both libraries are made here and only then replace the old ones, because the two only work together. On the same
    # disk, so that a move that fails halfway can't cost the old ones, and in a folder that no other run uses.
    new="$(dirname "$out_jni_libs")/.jniLibs-new-$abi-$$"
    trap 'rm -rf "$new"' EXIT
    rm -rf "$new"
    mkdir -p "$new" "$out_jni_libs"
    cp "$CARGO_TARGET_DIR/$target/release/libcoppice_mobile.so" "$new/"

    "$clang" -std=c11 -fPIC -shared -Wall -Wextra -Werror \
        -Wl,--no-undefined -Wl,-z,relro,-z,now \
        -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
        -Wl,-soname,libcoppice_mobile_jni.so \
        -I "$coppice_root/include" \
        "$coppice_root/mobile/android/jni/coppice_mobile_jni.c" \
        "$coppice_root/mobile/android/jni/coppice_android_keystore.c" \
        -L "$new" -lcoppice_mobile \
        -o "$new/libcoppice_mobile_jni.so"
    now="$(git -C "$coppice_root" rev-parse HEAD)"
    [ "$now" = "$commit" ] || { echo "The source was changed during the build. Build it again" >&2; exit 1; }
    {
        echo "$commit${changes:+-changed}"
        for library in libcoppice_mobile.so libcoppice_mobile_jni.so; do
            openssl dgst -sha256 -r "$new/$library" | cut -d' ' -f1
        done
    } >"$new/built-from"
    # Built by build_android_quil.sh.
    for other in libhaydn_quil_delivery.so quil-built-from; do [ ! -e "$out/$other" ] || cp -p "$out/$other" "$new/"; done
    rm -rf "$old"
    [ ! -e "$out" ] || mv "$out" "$old"
    mv "$new" "$out" || { [ ! -e "$old" ] || mv "$old" "$out"; exit 1; }
    rm -rf "$old"
    ls -l "$out"
done
