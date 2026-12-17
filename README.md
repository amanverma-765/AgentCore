# AgentCore

On-device Android backend & MVI SDK for running AI coding agents (**Claude Code**, **Codex**, **OpenCode**, **Cursor**, **Pi**, **Muse**, **OMP**, **Devin**, **Grok**, **Fx**, **Hermes**, **Antigravity**) inside an isolated Ubuntu 24.04 PRoot guest runtime—without root access.

AgentCore pairs [prootkit](third_party/prootkit) (PRoot process/PTY supervision & Android Foreground Service lifecycle) with `agentcore-bridge`, a Rust WebSocket JSON-RPC 2.0 daemon wrapping [zeron](third_party/zeron)'s `zeron-harness` and `zeron-proto` crates, wired into a modular Clean Architecture Android codebase using **Orbit MVI** and **Koin 4.x**.

```mermaid
flowchart LR
    App[":app\nKoin Root & Startup"] --> MVI[":core:mvi\nSessionCoordinator, WorkspaceStore,\nAccountStore, HarnessCatalogStore, WorkspaceGitStore"]
    MVI --> Domain[":core:domain\nTyped Models, AgentEvent & Ports"]
    RPC[":core:engine-rpc\nWebSocketAgentBridge (1:1 zeron DTOs)"] --> Domain
    Proot[":core:proot\nProotGuestRuntime & Attachments"] --> Domain
    Data[":core:data\nRoom v2 + Tink Vault"] --> Domain
    Proot --> ProotKit[":prootkit & :prootkit-terminal"]
    RPC <-->|"127.0.0.1 WS + Bearer Token"| Bridge["agentcore-bridge\n(Rust + zeron-harness + git + auth)"]
    Bridge --> Guest["Ubuntu 24.04 Guest Rootfs\n(PRoot)"]
```

## Quick Start

```bash
git clone --recurse-submodules https://github.com/amanverma-765/AgentCore.git
cd AgentCore

# Run Rust bridge tests
cargo test --manifest-path bridge/Cargo.toml

# Run Kotlin/Android unit tests and build debug APK
./gradlew :core:domain:test :core:mvi:test :core:engine-rpc:test :core:proot:testDebugUnitTest :core:data:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

## Documentation

- **[Setup, Architecture & Operations Guide](docs/architecture-and-setup.md)** — Canonical reference for prerequisites, module seams, JSON-RPC 2.0 wire protocol, Room v2 schema, credential isolation, crash/Doze recovery, and device packaging scripts.
- **[Glossary](GLOSSARY.md)** — Canonical domain terms (`Transcript Content`, `Tool Call`, `Plan Usage`, `Execution Config`, `Approval Mode`, `Worktree`, `OAuth Login Session`, etc.).
- **[Agent Issue Tracker](docs/agents/issue-tracker.md)**, **[Triage Labels](docs/agents/triage-labels.md)**, and **[Domain Docs](docs/agents/domain.md)** — Contributor and agent workflow conventions.
