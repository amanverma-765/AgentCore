# AgentCore Setup, Architecture & Process Guide

This document is the single source of truth for setting up, building, testing, and operating **AgentCore**'s on-device Android backend.

---

## 1. Repository & Submodule Setup

AgentCore uses shallow `git submodule` pins for its two external source dependencies:

| Path | Upstream | Purpose |
|---|---|---|
| `third_party/prootkit` | `amanverma-765/prootkit` | Android `:prootkit` & `:prootkit-terminal` Gradle library modules (PRoot binary, PTY JNI, `RootfsProvisioner`, `ProotForegroundService`, `ProotWakeGuard`, `ProotOrphanSweeper`) |
| `third_party/zeron` | `zeronsh/zeron` | Pure-Rust `zeron-harness` and `zeron-proto` crates used by `agentcore-bridge` |

### Prerequisites & Clone

- **JDK 11+** & **Android SDK** (`compileSdk = 37`, `minSdk = 29`, NDK `29.0.13113456` for `:prootkit`)
- **Rust toolchain** (edition 2024, tested with `rustc 1.100.1`; optional `aarch64-unknown-linux-musl` and `x86_64-unknown-linux-musl` targets for device builds)

```bash
git clone --recurse-submodules https://github.com/amanverma-765/AgentCore.git
cd AgentCore
# If already cloned without submodules:
git submodule update --init --recursive --depth 1
```

### Gradle & Build Configuration Notes

- **AGP / Kotlin**: AGP `9.5.3`, Kotlin `2.2.10`, `compileSdk = 37`, `minSdk = 29` (matching `:prootkit`).
- **KSP + AGP Built-in Kotlin**: [gradle.properties](file:///home/ark/Work/projects/android-projects/AgentCore/gradle.properties) sets `android.disallowKotlinSourceSets=false` so Room's KSP-generated Kotlin sources in `:core:data` register cleanly with AGP 9.5.3's built-in Kotlin plugin.
- **Dependency Inversion**: `:app` depends on all five `:core:*` modules plus `:prootkit`. Core feature/infra modules (`:core:mvi`, `:core:engine-rpc`, `:core:proot`, `:core:data`) depend only on `:core:domain` (never on each other).

---

## 2. Module Seams & Dependency Injection (Koin 4.x)

All implementation classes inside `:core:*` are `internal`. Each implementation module exposes a single public Koin `Module`:

| Module | Public Entrypoint | Key Types |
|---|---|---|
| `:core:domain` | — (pure models & ports) | `HarnessId`, `AgentEvent`, `TranscriptContent`, `ExecutionConfig`, `ApprovalMode`, `UserInputQuestion`/`Answer`, `Worktree`, `AgentLoginStart`/`Poll`, `GuestRuntimePort`, `AgentBridgePort`, `SessionRepository`, `CredentialVaultPort` |
| `:core:mvi` | `mviModule` | `SessionCoordinator`, `SessionStore`, `WorkspaceStore`, `AccountStore`, `HarnessCatalogStore`, `WorkspaceGitStore` |
| `:core:engine-rpc` | `engineRpcModule` | `WebSocketAgentBridge`, `AgentEventMapper` (1:1 `@Serializable` `zeron_proto` DTOs) |
| `:core:proot` | `prootModule` | `ProotGuestRuntime`, `GuestRuntimeAdapter`, `ProotRuntimeConfig` |
| `:core:data` | `dataModule` | `AgentCoreDatabase` (v2), `RoomSessionRepository`, `TinkCredentialVault` |
| `:app` | `appModule`, `AgentCoreApp` | `DefaultDispatcherProvider`, `CoroutineScope(named("app"))`, `ProotRuntimeConfig` (`RootfsSource.PerAbi`) |

> **UI Status**: `MainActivity.kt` is currently the Compose template placeholder; `:core:mvi` provides the complete headless frontend facade (`WorkspaceStore`, `AccountStore`, `HarnessCatalogStore`, `WorkspaceGitStore`, `SessionCoordinator`).

### Thread Lifecycle & `:core:mvi` Facade

`SessionCoordinator` is a Koin `single` backed by the application `CoroutineScope(named("app"))` (`SupervisorJob() + Dispatchers.Default`). Calling `sessionCoordinator.storeFor(threadId)` returns a long-lived `SessionStore` (Orbit `ContainerHost<SessionMviState, SessionSideEffect>`) so switching threads or rotating/recreating an `Activity` never cancels an active agent turn or WebSocket stream; `evict(threadId)` cancels the per-thread child scope on thread deletion. `WorkspaceStore`, `AccountStore`, `HarnessCatalogStore`, and `WorkspaceGitStore` expose workspace/thread CRUD, headless OAuth/API-key account management, harness discovery/installation, and git status/diff/worktree operations.

---

## 3. `agentcore-bridge` (Rust Daemon) & Wire Protocol

`bridge/` is a standalone Cargo package (`edition = "2024"`) that compiles into a static Linux binary (`libagentcore_bridge.so` in `jniLibs/`). It registers twelve `zeron_harness` harnesses: seven native harnesses (`claude-code`, `codex`, `cursor`, `opencode`, `pi`, `muse`, `omp`) plus five `AcpHarness`es (`devin`, `grok`, `fx`, `hermes`, `antigravity`).

### Runtime Execution Model

1. `:core:proot` bind-mounts `nativeLibraryDir/libagentcore_bridge.so` to `/usr/local/bin/agentcore-bridge` inside PRoot.
2. `ProotGuestRuntime` generates a per-launch ephemeral UUID bearer token and launches `agentcore-bridge` with:
   - `AGENTCORE_BRIDGE_PORT=43210` (configurable via `ProotRuntimeConfig`)
   - `AGENTCORE_BRIDGE_TOKEN=<ephemeral-uuid>`
3. `agentcore-bridge` binds `127.0.0.1:<port>` and rejects any WebSocket upgrade missing `Authorization: Bearer <token>` with HTTP `401`.

### JSON-RPC 2.0 Methods & Notifications

**Client → Bridge Requests:**
- `bridge.health` → `{ "ok": true }`
- `harness.list` → `{ "harnesses": [{ "id", "name", "installed", "canInstall", "supportsSteering", "supportsPlan", "accessModes", "reasoningLevels" }] }`
- `harness.models` (`{ "harnessId" }`) → `{ "models": [...] }`
- `harness.commands` (`{ "harnessId", "cwd" }`) → `{ "commands": [...], "skills": [...] }`
- `harness.install` (`{ "harnessId" }`) → `{ "ok": true, "installed": true }`
- `session.run` (`threadId` + flattened `zeron_proto::RunRequest` + `mcp?`, `extraMcp`, `env`, `systemInstructions?`, `disableNativeSubagents`; bridge pins `sandbox = "danger-full-access"`) → `{ "turnId" }`
- `session.steer` (`{ "threadId", "message" }`) → `{ "ok": true }`
- `session.interrupt` (`{ "threadId" }`) → `{ "ok": true }`
- `session.respondInput` (alias `session.respond_input`; `{ "threadId", "requestId", "answers" }`) → `{ "ok": true }`
- `git.status` (`{ "repoPath" }`) → `{ "branch"?, "files": [GitFileStatus] }`
- `git.diff` (`{ "repoPath", "path"? }`) → `{ "diff" }`
- `git.history` (`{ "repoPath", "limit", "cursor"? }`) → `GitHistoryPage`
- `git.worktreeCreate` (`WorktreeSpec`), `git.worktreeDelete` (`{ "repoPath", "worktreePath" }`), `git.worktreeList` (`{ "repoPath" }`)
- `auth.start` (`{ "harnessId", "accountId", "profileDir" }`) → `AgentLoginStart` (`mode: "browser" | "paste-code"`)
- `auth.poll` (`{ "loginId" }`), `auth.submitCode` (`{ "loginId", "code" }`), `auth.cancel` (`{ "loginId" }`)

**Bridge → Client Server Notifications:**
- `session.event` (`{ "threadId", "seq", "event": <zeron_proto::AgentEvent>, "providerMeta"? }`) — decoded via 1:1 `@Serializable` `WireAgentEvent` DTOs in `JsonRpcWire.kt` (supporting `sessionStarted`, `textDelta`, `reasoningDelta`, `toolCall` tagged by `kind`, `toolResult` with `diff`/`previewPaths`/`exitCode`, `toolReviewed`, `planUsage`, `contextUsage`, `usage`, `availableCommands`, `subagent`, `generatedImage`, `visual`, `inputRequested`, `error`, `done`).
- `session.input_requested` (`{ "threadId", "requestId", "questions" }`) — `bridge/src/server.rs` inserts the `oneshot` sender into `pending_inputs` synchronously before sending the notification so immediate `session.respondInput` replies never race.

`agentcore-bridge` holds only active in-memory `TurnControl`, `CancellationToken`, `mpsc::Sender<SteerMessage>`, and pending `oneshot::Sender<Vec<UserInputAnswer>>` channels. It is stateless across restarts; Room in `:core:data` is the single source of truth.

---

## 4. Persistence & Credential Isolation (`:core:data`)

### Room Schema (`AgentCoreDatabase` v2)

- `workspaces` (`WorkspaceEntity`): `id`, `name`, `guestPath`, `gitRemote?`, `systemInstructions?`, `mcpServersJson`, `createdAtEpochMs`
- `threads` (`ThreadEntity`): `id`, `workspaceId`, `title`, `activeHarnessId`, `activeModel`, `turnStatus` (`IDLE` | `RUNNING` | `INTERRUPTED` | `FAILED`), `executionConfigJson`, `systemInstructions?`, `mcpServersJson?`, `worktreeJson?`, `updatedAtEpochMs`
- `provider_session_refs` (`ProviderSessionRefEntity`): composite PK `(threadId, harnessId)` → `providerSessionId` for resuming provider sessions or switching harnesses mid-thread
- `transcript_items` (`TranscriptItemEntity`): `id`, `threadId`, `seq` (monotonic per-thread sequence assigned transactionally by `RoomSessionRepository`; `ToolCall` items are upserted by `callId`), `contentJson` (`kotlinx.serialization` `TranscriptContent`), `providerMetaJson?`, `createdAtEpochMs`
- `pending_inputs` (`PendingInputEntity`): `id`, `threadId`, `requestId`, `questionsJson` (`List<UserInputQuestion>`), `status` (`PENDING` | `ANSWERED` | `EXPIRED`)
- `accounts` (`AccountEntity`): `id`, `harnessId`, `authKind` (`OAUTH` | `API_KEY`), `label`, `guestProfilePath?`, `isDefault`

### Credential Storage (`TinkCredentialVault`)

`TinkCredentialVault.resolveTurnEnv` owns both auth paths behind `CredentialVaultPort`:

- **API Keys**: Encrypted via Android Keystore-backed Tink `AES256_GCM` (`AndroidKeysetManager`) and stored in `DataStore<Preferences>` (`agentcore_credentials`). Injected per turn via `session.run.env` (`ANTHROPIC_API_KEY` for `claude-code`, `OPENAI_API_KEY` for `codex`, and `AGENTCORE_API_KEY` for other harnesses).
- **OAuth Accounts**: Isolated per-account guest directories created via the `GuestRuntimePort.prepareOAuthProfileDir` adapter at `/var/lib/agentcore/accounts/<harness>/<accountId>/` and passed per turn via `CLAUDE_CONFIG_DIR` (`claude-code`), `CODEX_HOME` (`codex`), or `XDG_DATA_HOME` (others).

---

## 5. Crash, OOM, and Doze Recovery

- **Bridge Restart Backoff & Mid-Session Disconnect**: `ProotGuestRuntime` (backed by its `GuestRuntimeAdapter` seam) retries bridge startup up to `maxBridgeRestarts` (default `3`) with exponential backoff (`500ms`, `1000ms`, ...). If the WebSocket drops unexpectedly mid-turn, `WebSocketAgentBridge` emits `AgentEvent.TurnInterrupted` for active threads so `OrbitSessionStore` flushes any partial `streamingReasoning` and `streamingText` and reconciles `RUNNING → INTERRUPTED` in Room immediately.
- **Foreground Service & WakeLock**: `ProotGuestRuntime` manages `:prootkit`'s `ProotForegroundService` (`prootEngine.sessions.autoManageForegroundService = false`) directly across `ensureReady()` and `stop()` so closing UI terminal tabs never stops the bridge service, paired with `ProotWakeGuard` (`PARTIAL_WAKE_LOCK` + `WifiLock`). If battery-optimization exemption is missing, `ProotGuestRuntime` emits `batteryOptimizationRecommended`.
- **Startup Reconciliation**: `AgentCoreApp.onCreate` triggers `SessionCoordinator.launchStartupReconciliation()`, which gates any new `sendMessage` until it:
  1. Calls `ProotOrphanSweeper.sweep()` to clean up orphaned PRoot/bridge processes from a previous crash/OOM.
  2. Marks any stale `threads` with `turnStatus == 'RUNNING'` as `'INTERRUPTED'` and expires any `'PENDING'` rows in `pending_inputs` (`'EXPIRED'`).

---

## 6. Build & Verification Process

### Local Development Checks

```bash
# 1. Rust bridge tests
cargo test --manifest-path bridge/Cargo.toml

# 2. All Kotlin/Android unit tests + Debug APK
./gradlew :core:domain:test :core:mvi:test :core:engine-rpc:test :core:proot:testDebugUnitTest :core:data:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

### Cross-Compiling `agentcore-bridge` for Android

Requires `aarch64-unknown-linux-musl` and `x86_64-unknown-linux-musl` Rust targets (and a musl linker such as `musl-gcc` / `lld` / `zig`):

```bash
./scripts/build-bridge.sh
```

Outputs:
- `app/src/main/jniLibs/arm64-v8a/libagentcore_bridge.so`
- `app/src/main/jniLibs/x86_64/libagentcore_bridge.so`

### Building Ubuntu 24.04 Guest Rootfs & Manifests

```bash
./scripts/build-rootfs.sh all dist/rootfs https://github.com/amanverma-765/AgentCore/releases/latest/download
```

Outputs per ABI (`arm64-v8a`, `x86_64`):
- `dist/rootfs/agentcore-ubuntu-24.04-<abi>.tar.gz`
- `dist/rootfs/manifest-<abi>.json` (`RootfsManifest` wrapped by `RootfsSource.PerAbi` / `RootfsSource.Remote` in `AppModule.kt`)
