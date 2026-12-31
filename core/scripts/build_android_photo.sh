#!/usr/bin/env bash
# Builds libhaydn_photo.so, which writes photos as progressive JPEGs with jpegli. The part of jpegli that reads JPEGs isn't in it.
# Usage: core/scripts/build_android_photo.sh [abi ...]   (default: arm64-v8a)
set -euo pipefail
export LC_ALL=C

core="$(cd "$(dirname "$0")/.." && pwd)"
ours="$core/haydn-photo"
out_jni_libs="$core/../mobile/shared/src/androidMain/jniLibs"
. "$ours/source.sh"

case "$(uname -s)" in
    Darwin) host_tag="darwin-x86_64"; default_sdk="$HOME/Library/Android/sdk" ;; # universal binaries
    Linux) host_tag="linux-x86_64"; default_sdk="$HOME/Android/Sdk" ;;
    *) echo "Unsupported host: $(uname -s)" >&2; exit 1 ;;
esac
# Another version makes other bytes, so nobody could check the library any more.
ndk_root="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$default_sdk}/ndk/$NDK}"
grep -q "^Pkg.Revision = $NDK\$" "$ndk_root/source.properties" 2>/dev/null ||
    { echo "Android NDK $NDK is needed in $ndk_root. Install it with: sdkmanager \"ndk;$NDK\"" >&2; exit 1; }
bin="$ndk_root/toolchains/llvm/prebuilt/$host_tag/bin"

source="$core/target/haydn-photo/source"
hash_of() { openssl dgst -sha256 -r "$@" | cut -d' ' -f1; }
source_hash() { (cd "$source" && find $SOURCE_FOLDERS -type f | sort | while read -r file; do echo "$(hash_of "$file") $file"; done | hash_of); }
get() { # folder, address, commit
    git init -q "$source/$1"
    git -C "$source/$1" fetch -q --depth 1 "$2" "$3"
    git -C "$source/$1" -c advice.detachedHead=false checkout -q FETCH_HEAD
}
if [ ! -d "$source" ] || [ "$(source_hash)" != "$SOURCE_SHA256" ]; then
    rm -rf "$core/target/haydn-photo/source"
    mkdir -p "$source"
    get jpegli https://github.com/google/jpegli "$JPEGLI"
    get highway https://github.com/google/highway "$HIGHWAY"
    get libjpeg https://github.com/libjpeg-turbo/libjpeg-turbo "$LIBJPEG"
    is="$(source_hash)"
    [ "$is" = "$SOURCE_SHA256" ] || { echo "This isn't the source that was checked: $is" >&2; exit 1; }
fi

[ "$#" -gt 0 ] || set -- arm64-v8a
for abi in "$@"; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
        *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
    esac
    work="$(mktemp -d)"
    trap 'rm -rf "$work"' EXIT
    built_from="$(sh "$core/scripts/photo_built_from.sh" "$ours/source.sh" | sed '$d')"
    # The folder names would end up in the library, and be others on every computer.
    flags=(-std=c++17 -O2 -fPIC -fno-exceptions -fno-rtti -fvisibility=hidden -ffunction-sections -fdata-sections -w -DHWY_COMPILE_ONLY_STATIC
        "-ffile-prefix-map=$source=." "-ffile-prefix-map=$ours=." -I"$source/jpegli" -I"$source/highway" -I"$source/libjpeg" -I"$ours")
    objects=()
    for file in $(for part in $JPEGLI_PARTS; do echo "$source/jpegli/lib/jpegli/$part.cc"; done) \
        $(for part in $HIGHWAY_PARTS; do echo "$source/highway/hwy/$part.cc"; done) "$ours/writer.cc"; do
        object="$work/${#objects[@]}.o"
        "$bin/${target}28-clang++" "${flags[@]}" -c "$file" -o "$object"
        objects+=("$object")
    done
    if "$bin/llvm-nm" --defined-only "${objects[@]}" | grep -E "jpegli_(create_decompress|CreateDecompress|read_|start_decompress|consume_input)"; then
        echo "The library would contain code that reads JPEGs" >&2; exit 1
    fi
    "$bin/${target}28-clang++" -shared "${objects[@]}" -static-libstdc++ -ljnigraphics -Wl,--gc-sections,--no-undefined,--build-id=none \
        -Wl,-soname,libhaydn_photo.so "-Wl,--version-script=$ours/exports.map" -Wl,-z,max-page-size=16384,-z,common-page-size=16384 -o "$work/lib.so"
    [ "$(sh "$core/scripts/photo_built_from.sh" "$ours/source.sh" | sed '$d')" = "$built_from" ] || { echo "The source was changed during the build. Build it again" >&2; exit 1; }
    mkdir -p "$out_jni_libs/$abi"
    # Moved into place in one step, so a build never sees half a file.
    "$bin/llvm-strip" --strip-unneeded "$work/lib.so" -o "$out_jni_libs/$abi/.photo.new"
    mv "$out_jni_libs/$abi/.photo.new" "$out_jni_libs/$abi/libhaydn_photo.so"
    sh "$core/scripts/photo_built_from.sh" "$out_jni_libs/$abi/libhaydn_photo.so" > "$out_jni_libs/$abi/photo-built-from"
    ls -l "$out_jni_libs/$abi/libhaydn_photo.so"
done
