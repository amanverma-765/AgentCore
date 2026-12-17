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
        val toolKind: String,
        val title: String? = null,
        val inputJson: String = "{}",
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ToolCallFinished(
        override val seq: Long,
        val callId: String,
        val output: String? = null,
        val isError: Boolean,
        val diff: ToolDiff? = null,
        val previewPaths: List<String> = emptyList(),
        val exitCode: Int? = null,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ToolReviewed(
        override val seq: Long,
        val callId: String,
        val review: ToolReview,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class PlanUsage(
        override val seq: Long,
        val windows: List<UsageWindow> = emptyList(),
        val planLabel: String? = null,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class ContextUsage(
        override val seq: Long,
        val tokens: Long? = null,
        val window: Long? = null,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class TokenUsage(
        override val seq: Long,
        val inputTokens: Long,
        val outputTokens: Long,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class AvailableCommands(
        override val seq: Long,
        val commands: List<SlashCommand> = emptyList(),
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class SubagentEvent(
        override val seq: Long,
        val parentToolUseId: String,
        val event: AgentEvent,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class GeneratedImage(
        override val seq: Long,
        val imageId: String,
        val path: String,
        val name: String,
        val mimeType: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class VisualArtifact(
        override val seq: Long,
        val artifactId: String,
        val path: String,
        val title: String,
        override val providerMetaJson: String? = null,
    ) : AgentEvent

    data class InputRequested(
        override val seq: Long,
        val requestId: RequestId,
        val questions: List<UserInputQuestion>,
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
    val executionConfig: ExecutionConfig = ExecutionConfig(),
    val attachments: List<String> = emptyList(),
    val worktree: WorktreeSpec? = null,
    val systemInstructions: String? = null,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)
