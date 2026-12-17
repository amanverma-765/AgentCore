package com.ark.agentcore.domain.model

@JvmInline
value class WorkspaceId(val value: String)

@JvmInline
value class ThreadId(val value: String)

@JvmInline
value class HarnessId(val value: String) {
    companion object {
        val CLAUDE_CODE = HarnessId("claude-code")
        val CODEX = HarnessId("codex")
        val CURSOR = HarnessId("cursor")
        val OPENCODE = HarnessId("opencode")
        val PI = HarnessId("pi")
        val MUSE = HarnessId("muse")
        val OMP = HarnessId("omp")
    }
}

@JvmInline
value class AccountId(val value: String)

@JvmInline
value class RequestId(val value: String)

@JvmInline
value class TurnId(val value: String)

enum class TurnStatus {
    IDLE,
    RUNNING,
    INTERRUPTED,
    FAILED,
}

enum class TranscriptKind {
    USER,
    ASSISTANT,
    TOOL_CALL,
    PLAN,
    REASONING,
}

enum class PendingInputStatus {
    PENDING,
    ANSWERED,
    EXPIRED,
}

enum class AuthKind {
    OAUTH,
    API_KEY,
}

enum class HarnessCapability {
    STREAMING,
    TOOLS,
    PLANNING,
    REASONING,
    STEER,
    INTERRUPT,
    RESUME,
    INPUT_REQUEST,
}

data class Workspace(
    val id: WorkspaceId,
    val name: String,
    val guestPath: String,
    val gitRemote: String? = null,
    val createdAtEpochMs: Long,
)

data class Thread(
    val id: ThreadId,
    val workspaceId: WorkspaceId,
    val title: String,
    val activeHarnessId: HarnessId,
    val activeModel: String,
    val turnStatus: TurnStatus,
    val updatedAtEpochMs: Long,
)

data class ProviderSessionRef(
    val threadId: ThreadId,
    val harnessId: HarnessId,
    val providerSessionId: String,
)

data class TranscriptItem(
    val id: String,
    val threadId: ThreadId,
    val seq: Long,
    val kind: TranscriptKind,
    val contentJson: String,
    val providerMetaJson: String? = null,
    val createdAtEpochMs: Long,
)

data class PendingInput(
    val id: String,
    val threadId: ThreadId,
    val requestId: RequestId,
    val payloadJson: String,
    val status: PendingInputStatus,
)

data class Account(
    val id: AccountId,
    val harnessId: HarnessId,
    val authKind: AuthKind,
    val label: String,
    val guestProfilePath: String? = null,
    val isDefault: Boolean = false,
)

data class HarnessDescriptor(
    val id: HarnessId,
    val name: String,
    val capabilities: Set<HarnessCapability>,
    val models: List<String>,
)

data class BridgeEndpoint(
    val host: String = "127.0.0.1",
    val port: Int,
    val bearerToken: String,
)

sealed interface RuntimeState {
    data object Uninitialized : RuntimeState
    data class Provisioning(val progress: Float, val stage: String) : RuntimeState
    data object StartingBridge : RuntimeState
    data class Ready(val endpoint: BridgeEndpoint) : RuntimeState
    data class Degraded(val reason: String) : RuntimeState
    data object Stopped : RuntimeState
}
