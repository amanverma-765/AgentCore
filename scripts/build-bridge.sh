#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles agentcore-bridge for Android ABIs (musl static) and copies
# libagentcore_bridge.so into app/src/main/jniLibs/<abi>/ for APK packaging.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BRIDGE_DIR="${ROOT_DIR}/bridge"
JNI_DIR="${ROOT_DIR}/app/src/main/jniLibs"

build_target() {
    local rust_target="$1"
    local android_abi="$2"
    echo "==> Building agentcore-bridge for ${rust_target} (${android_abi})"
    cargo build --manifest-path "${BRIDGE_DIR}/Cargo.toml" --release --target "${rust_target}"
    mkdir -p "${JNI_DIR}/${android_abi}"
    cp "${BRIDGE_DIR}/target/${rust_target}/release/agentcore-bridge" \
        "${JNI_DIR}/${android_abi}/libagentcore_bridge.so"
    chmod 0755 "${JNI_DIR}/${android_abi}/libagentcore_bridge.so"
}

build_target "aarch64-unknown-linux-musl" "arm64-v8a"
build_target "x86_64-unknown-linux-musl" "x86_64"
