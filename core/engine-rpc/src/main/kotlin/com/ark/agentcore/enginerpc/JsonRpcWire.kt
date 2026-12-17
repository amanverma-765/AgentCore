@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.ApprovalMode
import com.ark.agentcore.domain.model.HarnessCapability
import com.ark.agentcore.domain.model.HarnessCommandsResult
import com.ark.agentcore.domain.model.HarnessDescriptor
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.ReasoningLevel
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.SkillDescriptor
import com.ark.agentcore.domain.model.SlashCommand
import com.ark.agentcore.domain.model.ToolDiff
import com.ark.agentcore.domain.model.ToolReview
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.UsageWindow
import com.ark.agentcore.domain.model.UserInputQuestion
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

@Serializable
internal data class JsonRpcRequestDto(
    val jsonrpc: String = "2.0",
    val id: Long,
    val method: String,
    val params: JsonElement,
)

@Serializable
internal data class JsonRpcErrorDto(
    val code: Int,
    val message: String,
)

@Serializable
internal data class JsonRpcInboundDto(
    val jsonrpc: String = "2.0",
    val id: Long? = null,
    val method: String? = null,
    val params: JsonElement? = null,
    val result: JsonElement? = null,
    val error: JsonRpcErrorDto? = null,
)

@Serializable
internal data class HarnessListItemDto(
    val id: String,
    val name: String? = null,
    val installed: Boolean = false,
    val canInstall: Boolean = false,
    val supportsSteering: Boolean = false,
    val supportsPlan: Boolean = false,
    val accessModes: List<ApprovalMode> = emptyList(),
    val reasoningLevels: List<ReasoningLevel> = emptyList(),
) {
    fun toDomain(): HarnessDescriptor {
        val caps = buildSet {
            add(HarnessCapability.STREAMING)
            if (supportsSteering) add(HarnessCapability.STEER)
            if (supportsPlan) add(HarnessCapability.PLANNING)
            if (reasoningLevels.isNotEmpty()) add(HarnessCapability.REASONING)
        }
        return HarnessDescriptor(
            id = HarnessId(id),
            name = name ?: id,
            installed = installed,
            canInstall = canInstall,
            supportedApprovalModes = accessModes.toSet(),
            supportedReasoningLevels = reasoningLevels,
            capabilities = caps,
            models = emptyList(),
        )
    }
}

@Serializable
internal data class HarnessListResponseDto(
    val harnesses: List<HarnessListItemDto> = emptyList(),
)

@Serializable
internal data class HarnessCommandsResponseDto(
    val commands: List<SlashCommand> = emptyList(),
    val skills: List<SkillDescriptor> = emptyList(),
) {
    fun toDomain(): HarnessCommandsResult = HarnessCommandsResult(commands = commands, skills = skills)
}

@Serializable
@JsonClassDiscriminator("type")
internal sealed interface WireAgentEvent {
    @Serializable
    @SerialName("sessionStarted")
    data class SessionStarted(
        val sessionId: String? = null,
        val assistantMessageId: String? = null,
    ) : WireAgentEvent

    @Serializable
    @SerialName("textDelta")
    data class TextDelta(val text: String = "") : WireAgentEvent

    @Serializable
    @SerialName("reasoningDelta")
    data class ReasoningDelta(val text: String = "") : WireAgentEvent

    @Serializable
    @SerialName("toolCall")
    data class ToolCall(
        val id: String? = null,
        val call: JsonObject? = null,
    ) : WireAgentEvent

    @Serializable
    @SerialName("toolResult")
    data class ToolResult(
        val id: String? = null,
        val isError: Boolean = false,
        val output: String? = null,
        val diff: ToolDiff? = null,
        val previewPaths: List<String> = emptyList(),
        val exitCode: Int? = null,
    ) : WireAgentEvent

    @Serializable
    @SerialName("toolReviewed")
    data class ToolReviewed(
        val id: String? = null,
        val review: ToolReview,
    ) : WireAgentEvent

    @Serializable
    @SerialName("planUsage")
    data class PlanUsage(
        val windows: List<UsageWindow> = emptyList(),
        val planLabel: String? = null,
    ) : WireAgentEvent

    @Serializable
    @SerialName("contextUsage")
    data class ContextUsage(
        val tokens: Long? = null,
        val window: Long? = null,
    ) : WireAgentEvent

    @Serializable
    @SerialName("usage")
    data class Usage(
        val inputTokens: Long = 0L,
        val outputTokens: Long = 0L,
    ) : WireAgentEvent

    @Serializable
    @SerialName("availableCommands")
    data class AvailableCommands(
        val commands: List<SlashCommand> = emptyList(),
    ) : WireAgentEvent

    @Serializable
    @SerialName("subagent")
    data class Subagent(
        val parentToolUseId: String,
        val event: JsonObject,
    ) : WireAgentEvent

    @Serializable
    @SerialName("generatedImage")
    data class GeneratedImage(
        val id: String,
        val path: String,
        val name: String,
        val mimeType: String,
    ) : WireAgentEvent

    @Serializable
    @SerialName("visual")
    data class Visual(
        val id: String,
        val path: String,
        val title: String,
    ) : WireAgentEvent

    @Serializable
    @SerialName("inputRequested")
    data class InputRequested(
        val requestId: String? = null,
        val questions: List<UserInputQuestion> = emptyList(),
    ) : WireAgentEvent

    @Serializable
    @SerialName("error")
    data class Error(val message: String? = null) : WireAgentEvent

    @Serializable
    @SerialName("done")
    data class Done(
        val status: String? = null,
        val error: String? = null,
        val sessionId: String? = null,
    ) : WireAgentEvent
}

internal object AgentEventMapper {
    private val wireJson = Json { ignoreUnknownKeys = true }

    fun mapSessionEvent(
        seq: Long,
        rawEvent: JsonObject,
        providerMeta: JsonObject?,
    ): AgentEvent? {
        val metaJson = providerMeta?.toString()
        val wire = runCatching {
            wireJson.decodeFromJsonElement(WireAgentEvent.serializer(), rawEvent)
        }.getOrNull() ?: return null

        return when (wire) {
            is WireAgentEvent.SessionStarted -> AgentEvent.TurnStarted(
                seq = seq,
                turnId = TurnId(wire.assistantMessageId ?: "turn-$seq"),
                providerSessionId = wire.sessionId,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.TextDelta -> AgentEvent.TextDelta(
                seq = seq,
                text = wire.text,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.ReasoningDelta -> AgentEvent.ReasoningDelta(
                seq = seq,
                text = wire.text,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.ToolCall -> {
                val callObj = wire.call
                val toolKind = callObj?.get("kind")?.jsonPrimitive?.contentOrNull ?: "tool"
                val title = callObj?.get("title")?.jsonPrimitive?.contentOrNull
                    ?: callObj?.get("command")?.jsonPrimitive?.contentOrNull
                    ?: callObj?.get("path")?.jsonPrimitive?.contentOrNull
                AgentEvent.ToolCallStarted(
                    seq = seq,
                    callId = wire.id ?: "call-$seq",
                    toolKind = toolKind,
                    title = title,
                    inputJson = callObj?.toString() ?: "{}",
                    providerMetaJson = metaJson,
                )
            }

            is WireAgentEvent.ToolResult -> AgentEvent.ToolCallFinished(
                seq = seq,
                callId = wire.id ?: "call-$seq",
                output = wire.output,
                isError = wire.isError,
                diff = wire.diff,
                previewPaths = wire.previewPaths,
                exitCode = wire.exitCode,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.ToolReviewed -> AgentEvent.ToolReviewed(
                seq = seq,
                callId = wire.id ?: "call-$seq",
                review = wire.review,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.PlanUsage -> AgentEvent.PlanUsage(
                seq = seq,
                windows = wire.windows,
                planLabel = wire.planLabel,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.ContextUsage -> AgentEvent.ContextUsage(
                seq = seq,
                tokens = wire.tokens,
                window = wire.window,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.Usage -> AgentEvent.TokenUsage(
                seq = seq,
                inputTokens = wire.inputTokens,
                outputTokens = wire.outputTokens,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.AvailableCommands -> AgentEvent.AvailableCommands(
                seq = seq,
                commands = wire.commands,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.Subagent -> {
                val nested = mapSessionEvent(seq, wire.event, providerMeta) ?: return null
                AgentEvent.SubagentEvent(
                    seq = seq,
                    parentToolUseId = wire.parentToolUseId,
                    event = nested,
                    providerMetaJson = metaJson,
                )
            }

            is WireAgentEvent.GeneratedImage -> AgentEvent.GeneratedImage(
                seq = seq,
                imageId = wire.id,
                path = wire.path,
                name = wire.name,
                mimeType = wire.mimeType,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.Visual -> AgentEvent.VisualArtifact(
                seq = seq,
                artifactId = wire.id,
                path = wire.path,
                title = wire.title,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.InputRequested -> AgentEvent.InputRequested(
                seq = seq,
                requestId = RequestId(wire.requestId ?: "req-$seq"),
                questions = wire.questions,
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.Error -> AgentEvent.TurnFailed(
                seq = seq,
                message = wire.message ?: "Harness error",
                providerMetaJson = metaJson,
            )

            is WireAgentEvent.Done -> when (wire.status) {
                "interrupted" -> AgentEvent.TurnInterrupted(seq = seq, providerMetaJson = metaJson)
                "errored" -> AgentEvent.TurnFailed(
                    seq = seq,
                    message = wire.error ?: "Turn errored",
                    providerMetaJson = metaJson,
                )
                else -> AgentEvent.TurnCompleted(
                    seq = seq,
                    turnId = TurnId("turn-$seq"),
                    providerSessionId = wire.sessionId,
                    providerMetaJson = metaJson,
                )
            }
        }
    }
}
