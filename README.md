# AgentCore

On-device Android backend for running AI coding agents (**Claude Code**, **Codex**, **OpenCode**, **Cursor**, **Pi**, **Muse**, **OMP**) inside an isolated Ubuntu 24.04 PRoot guest runtime—without root access.

AgentCore pairs [prootkit](third_party/prootkit) (PRoot process/PTY supervision & Android Foreground Service lifecycle) with `agentcore-bridge`, a thin Rust WebSocket JSON-RPC 2.0 daemon wrapping [zeron](third_party/zeron)'s `zeron-harness` and `zeron-proto` crates, wired into a 6-module Clean Architecture Android codebase using **Orbit MVI** and **Koin 4.x**.

---

## Architecture at a Glance

```mermaid
flowchart LR
    App[":app\nKoin Root & Startup"] --> MVI[":core:mvi\nOrbit MVI Stores"]
    MVI --> Domain[":core:domain\nPure Kotlin Ports & UseCases"]
    RPC[":core:engine-rpc\nOkHttp WS JSON-RPC 2.0"] --> Domain
    Proot[":core:proot\nProotGuestRuntime"] --> Domain
    Data[":core:data\nRoom + Tink Vault"] --> Domain
    Proot --> ProotKit[":prootkit & :prootkit-terminal"]
    RPC <-->|"127.0.0.1 WS + Bearer Token"| Bridge["agentcore-bridge\n(Rust + zeron-harness)"]
    Bridge --> Guest["Ubuntu 24.04 Guest Rootfs\n(PRoot)"]
```

| Module / Component | Role | Tech Stack |
|---|---|---|
| [`:core:domain`](core/domain) | Domain models, `AgentEvent` contract, ports, use cases | Pure Kotlin JVM, Coroutines, Koin |
| [`:core:mvi`](core/mvi) | `RuntimeStore`, per-`ThreadId` `SessionStore`, `SessionCoordinator` | Orbit MVI (`orbit-core`), Koin |
| [`:core:engine-rpc`](core/engine-rpc) | `WebSocketAgentBridge` JSON-RPC 2.0 client & event mapper | OkHttp WebSocket, `kotlinx.serialization` |
| [`:core:proot`](core/proot) | Rootfs provisioning, `agentcore-bridge` supervisor, WakeLock, orphan sweep | `:prootkit`, `:prootkit-terminal`, Koin |
| [`:core:data`](core/data) | Room persistence, startup turn reconciliation, encrypted API key vault | Room (KSP), Tink AEAD + DataStore |
| [`:app`](app) | Koin composition root (`AgentCoreApp`), `ApplicationScope`, Manifest | Android, Koin Android |
| [`bridge/`](bridge) | `agentcore-bridge` WebSocket daemon inside PRoot | Rust (2024), `tokio-tungstenite`, `zeron-harness`, `zeron-proto` |
| [`scripts/`](scripts) | Standalone Ubuntu rootfs & musl cross-compile build scripts | Bash, Docker/chroot, Cargo |

---

## Quick Start

### 1. Prerequisites

- **JDK 11+** & **Android SDK** (compileSdk 37, minSdk 29, NDK `29.0.13113456` for `:prootkit`)
- **Rust toolchain** (edition 2024, tested with `rustc 1.100.1`)
- Optional for device cross-compilation:
  ```bash
  rustup target add aarch64-unknown-linux-musl x86_64-unknown-linux-musl
  ```

### 2. Clone with Submodules

```bash
git clone --recurse-submodules https://github.com/amanverma-765/AgentCore.git
cd AgentCore
```

If already cloned without submodules:
```bash
git submodule update --init --recursive --depth 1
```

### 3. Run Tests & Build APK

```bash
# Run Rust bridge protocol tests
cargo test --manifest-path bridge/Cargo.toml

# Run Kotlin/Android unit tests and build debug APK
./gradlew :core:domain:test :core:mvi:test :core:engine-rpc:test :core:data:testDebugUnitTest :app:assembleDebug
```

### 4. Package Native Bridge & Guest Rootfs (for Device Deployment)

```bash
# Cross-compile libagentcore_bridge.so into app/src/main/jniLibs/<abi>/
./scripts/build-bridge.sh

# Build Ubuntu 24.04 LTS rootfs tarballs + SHA-256 manifest JSONs
./scripts/build-rootfs.sh all dist/rootfs
```

---

## Documentation

- **[Setup, Architecture & Operations Guide](docs/architecture-and-setup.md)** — End-to-end documentation covering submodules, module boundaries, JSON-RPC 2.0 wire protocol, Room schema, credential isolation, crash/Doze recovery, and CI/release pipelines.
- **[Agent Issue Tracker](docs/agents/issue-tracker.md)** & **[Domain Docs](docs/agents/domain.md)** — Contributor and agent workflow conventions.
