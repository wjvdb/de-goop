#!/usr/bin/env bash
# Build libdegoop_dns.so (Rust DNS core) for Android and place it in
# dumbphone-dpc/app/src/main/jniLibs/<abi>/ so Gradle picks it up.
# Requires: rustup with the Android targets, an NDK in $ANDROID_HOME/ndk.
# Usage: scripts/build-rust.sh [aarch64-linux-android] [x86_64-linux-android]
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <target> [<target> ...]" >&2
  echo "Targets: aarch64-linux-android  x86_64-linux-android  armv7-linux-androideabi  i686-linux-android" >&2
  exit 1
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CRATE="$ROOT/dumbphone-dpc/rust/degoop-dns"
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/*/ 2>/dev/null | sort -V 2>/dev/null | tail -1)}"
[ -z "$NDK_DIR" ] && NDK_DIR="${ANDROID_HOME}/ndk/$(ls "$ANDROID_HOME/ndk" 2>/dev/null | sort -s | tail -1)"
[ -n "$NDK_DIR" ] || { echo "No NDK found under $ANDROID_HOME/ndk" >&2; exit 1; }
echo "Using NDK: $NDK_DIR"

# target:abi:clang-prefix (note: NDK clang for armv7 is armv7a-..., not armv7-)
ABI_MAP=" aarch64-linux-android:arm64-v8a:aarch64-linux-android x86_64-linux-android:x86_64:x86_64-linux-android armv7-linux-androideabi:armeabi-v7a:armv7a-linux-androideabi i686-linux-android:x86:i686-linux-android "
for target in "$@"; do
    abi=""
    clang_prefix=""
    for pair in $ABI_MAP; do
        [ "${pair%%:*}" = "$target" ] && abi="${pair#*:}" && abi="${abi%%:*}" && clang_prefix="${pair##*:}"
    done
    [ -n "$abi" ] || { echo "Unsupported target: $target" >&2; exit 1; }
    rustup target add "$target" >/dev/null
    clang="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/${clang_prefix}24-clang"
    [ -x "$clang" ] || { echo "Linker not found: $clang" >&2; exit 1; }
    echo "Building $target -> $abi"
    env_name="${target^^}"
    env_name="${env_name//-/_}"
    # Rust's armv7 default enables NEON; drop it so pre-NEON ARMv7 CPUs
    # (rare, but real) don't SIGILL on the hot path.
    rustflags=""
    [ "$target" = "armv7-linux-androideabi" ] && rustflags="-C target-feature=-neon"
    # NB: no array expansion here — bash 3.2 (macOS) errors on empty arrays under set -u.
    if [ -n "$rustflags" ]; then
      RUSTFLAGS="$rustflags" CC="$clang" CXX="${clang}++" \
        "CARGO_TARGET_${env_name}_LINKER=$clang" \
        "CARGO_TARGET_${env_name}_CC=$clang" \
        cargo build --release --manifest-path "$CRATE/Cargo.toml" --target "$target"
    else
      CC="$clang" CXX="${clang}++" \
        "CARGO_TARGET_${env_name}_LINKER=$clang" \
        "CARGO_TARGET_${env_name}_CC=$clang" \
        cargo build --release --manifest-path "$CRATE/Cargo.toml" --target "$target"
    fi
    out="$ROOT/dumbphone-dpc/app/src/main/jniLibs/$abi"
    mkdir -p "$out"
    cp "$CRATE/target/$target/release/libdegoop_dns.so" "$out/libdegoop_dns.so"
    echo "  -> $out/libdegoop_dns.so"
done
