#!/usr/bin/env bash
set -euo pipefail

# Builds Ubuntu 24.04 LTS Base Guest Rootfs tarballs and RootfsManifest JSONs
# for AgentCore's RootfsSource.Remote provisioning (outside Gradle).
# Usage: ./scripts/build-rootfs.sh [arm64|amd64|all] [out_dir] [base_url]

ARCH_ARG="${1:-all}"
OUT_DIR="${2:-dist/rootfs}"
BASE_URL="${3:-https://github.com/amanverma-765/AgentCore/releases/latest/download}"
UBUNTU_VERSION="24.04"
UBUNTU_TAG="24.04.1"

mkdir -p "${OUT_DIR}"

build_arch() {
    local deb_arch="$1"
    local abi="$2"
    local work_dir
    work_dir="$(mktemp -d)"
    trap 'rm -rf "${work_dir}"' RETURN

    local base_tar="ubuntu-base-${UBUNTU_TAG}-base-${deb_arch}.tar.gz"
    local base_url="https://cdimage.ubuntu.com/ubuntu-base/releases/${UBUNTU_VERSION}/release/${base_tar}"
    local root_dir="${work_dir}/rootfs"
    mkdir -p "${root_dir}"

    echo "==> Downloading ${base_url}"
    curl -fsSL "${base_url}" -o "${work_dir}/${base_tar}"
    tar -xzf "${work_dir}/${base_tar}" -C "${root_dir}"

    # Configure DNS & apt non-interactive for chroot/proot bootstrap
    printf "nameserver 8.8.8.8\nnameserver 1.1.1.1\n" > "${root_dir}/etc/resolv.conf"
    mkdir -p "${root_dir}/var/lib/agentcore/accounts" "${root_dir}/workspace"

    if command -v chroot >/dev/null 2>&1 && [[ "$(uname -m)" == "x86_64" && "${deb_arch}" == "amd64" || "$(uname -m)" == "aarch64" && "${deb_arch}" == "arm64" ]]; then
        DEBIAN_FRONTEND=noninteractive chroot "${root_dir}" /bin/bash -c "
            apt-get update &&
            apt-get install -y --no-install-recommends \
                bash ca-certificates curl git openssh-client ripgrep jq python3 build-essential &&
            curl -fsSL https://deb.nodesource.com/setup_lts.x | bash - &&
            apt-get install -y --no-install-recommends nodejs &&
            apt-get clean && rm -rf /var/lib/apt/lists/*
        "
    else
        echo "NOTE: Cross-arch host detected; skipping in-chroot apt bootstrap (handled by RootfsProvisioner bootstrapPackages on device)."
    fi

    local out_tar="${OUT_DIR}/agentcore-ubuntu-${UBUNTU_VERSION}-${abi}.tar.gz"
    tar -czf "${out_tar}" -C "${root_dir}" .

    local sha256 size_bytes
    sha256="$(sha256sum "${out_tar}" | awk '{print $1}')"
    size_bytes="$(stat -c%s "${out_tar}")"

    cat > "${OUT_DIR}/manifest-${abi}.json" <<EOF
{
  "id": "agentcore-ubuntu-${UBUNTU_VERSION}-${abi}",
  "distro": "ubuntu",
  "version": "${UBUNTU_VERSION}",
  "arch": "${abi}",
  "tarUrl": "${BASE_URL}/agentcore-ubuntu-${UBUNTU_VERSION}-${abi}.tar.gz",
  "sha256": "${sha256}",
  "sizeBytes": ${size_bytes}
}
EOF
    echo "==> Built ${out_tar} (sha256=${sha256}, size=${size_bytes})"
}

case "${ARCH_ARG}" in
    arm64) build_arch "arm64" "arm64-v8a" ;;
    amd64) build_arch "amd64" "x86_64" ;;
    all)
        build_arch "arm64" "arm64-v8a"
        build_arch "amd64" "x86_64"
        ;;
    *)
        echo "Usage: $0 [arm64|amd64|all] [out_dir] [base_url]" >&2
        exit 1
        ;;
esac
