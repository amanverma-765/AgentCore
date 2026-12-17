package com.ark.agentcore.domain.model

sealed interface AgentEvent {
    val seq: Long
    val providerMetaJson: String?

    data class TurnStarted(
        override val seq: Long,
        val turnId: TurnId,
        val providerSessionId: String? = null,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class TextDelta(
        override val seq: Long,
        val text: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ReasoningDelta(
        override val seq: Long,
        val text: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ToolCallStarted(
        override val seq: Long,
        val callId: String,
        val toolName: String,
        val inputJson: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ToolCallFinished(
        override val seq: Long,
        val callId: String,
        val outputJson: String,
        val isError: Boolean,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class PlanUpdated(
        override val seq: Long,
        val planJson: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class InputRequested(
        override val seq: Long,
        val requestId: RequestId,
        val payloadJson: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class TurnCompleted(
        override val seq: Long,
        val turnId: TurnId,
        val providerSessionId: String? = null,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class TurnFailed(
        override val seq: Long,
        val message: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class TurnInterrupted(
        override val seq: Long,
        override val providerMetaJson: String? = null,
    ) : AgentEvent
}

data class BridgeEventEnvelope(
    val threadId: ThreadId,
    val event: AgentEvent,
)

data class StartTurnRequest(
    val threadId: ThreadId,
    val harnessId: HarnessId,
    val model: String,
    val prompt: String,
    val workingDir: String,
    val providerSessionId: String? = null,
    val env: Map<String, String> = emptyMap(),
)
