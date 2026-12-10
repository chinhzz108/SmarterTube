#!/usr/bin/env bash
set -euo pipefail

# Builds libtubetube_rust.so for all Android ABIs packaged by TubeTube stmobile
# using the runner's preinstalled Android NDK + Rust toolchain (zero cargo-ndk install delay).

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
CRATE_DIR="$ROOT_DIR/rust/tubetube_core"
JNI_OUT="$ROOT_DIR/smarttubetv/src/stmobile/jniLibs"

# Locate Android NDK on GitHub Actions ubuntu-latest (or local ANDROID_NDK_HOME)
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
    SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
    if [ -d "$SDK_DIR/ndk" ]; then
        NDK_DIR="$(ls -d "$SDK_DIR"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
    fi
fi

if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
    echo "::error::Android NDK not found (checked ANDROID_NDK_HOME and ANDROID_HOME/ndk)"
    exit 1
fi

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -d "$TOOLCHAIN" ]; then
    echo "::error::NDK LLVM toolchain not found at $TOOLCHAIN"
    exit 1
fi

echo "Using Android NDK: $NDK_DIR"

# Run host Rust unit tests & release benchmarks before cross-compiling
echo "=== Running Rust unit tests + release benchmarks ==="
cargo test --manifest-path "$CRATE_DIR/Cargo.toml" --release -- --nocapture

# Ensure Android compilation targets are installed
rustup target add \
    aarch64-linux-android \
    armv7-linux-androideabi \
    i686-linux-android \
    x86_64-linux-android

build_abi() {
    local RUST_TARGET="$1"
    local ABI_DIR="$2"
    local CLANG_PREFIX="$3"
    local CARGO_ENV_TARGET="$4"
    local LINKER="$TOOLCHAIN/${CLANG_PREFIX}21-clang"

    if [ ! -x "$LINKER" ]; then
        echo "::error::Missing NDK clang linker: $LINKER"
        exit 1
    fi

    echo "=== Building libtubetube_rust.so for $ABI_DIR ($RUST_TARGET) ==="
    env \
        "CARGO_TARGET_${CARGO_ENV_TARGET}_LINKER=$LINKER" \
        "CC_${RUST_TARGET//-/_}=$LINKER" \
        "AR_${RUST_TARGET//-/_}=$TOOLCHAIN/llvm-ar" \
        cargo build --manifest-path "$CRATE_DIR/Cargo.toml" --release --target "$RUST_TARGET"

    mkdir -p "$JNI_OUT/$ABI_DIR"
    cp "$CRATE_DIR/target/$RUST_TARGET/release/libtubetube_rust.so" "$JNI_OUT/$ABI_DIR/libtubetube_rust.so"
    ls -lh "$JNI_OUT/$ABI_DIR/libtubetube_rust.so"
}

build_abi "aarch64-linux-android"    "arm64-v8a"   "aarch64-linux-android"  "AARCH64_LINUX_ANDROID"
build_abi "armv7-linux-androideabi"  "armeabi-v7a" "armv7a-linux-androideabi" "ARMV7_LINUX_ANDROIDEABI"
build_abi "i686-linux-android"       "x86"         "i686-linux-android"     "I686_LINUX_ANDROID"
build_abi "x86_64-linux-android"     "x86_64"      "x86_64-linux-android"   "X86_64_LINUX_ANDROID"

echo "=== Rust Android native libraries ready ==="
