package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.TurnId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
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

internal object AgentEventMapper {

    fun mapSessionEvent(
        seq: Long,
        rawEvent: JsonObject,
        providerMeta: JsonObject?,
    ): AgentEvent? {
        val metaJson = providerMeta?.toString()
        val type = rawEvent["type"]?.jsonPrimitive?.contentOrNull ?: return null
        return when (type) {
            "sessionStarted" -> AgentEvent.TurnStarted(
                seq = seq,
                turnId = TurnId(rawEvent["assistantMessageId"]?.jsonPrimitive?.contentOrNull ?: "turn-$seq"),
                providerSessionId = rawEvent["sessionId"]?.jsonPrimitive?.contentOrNull,
                providerMetaJson = metaJson,
            )

            "textDelta" -> AgentEvent.TextDelta(
                seq = seq,
                text = rawEvent["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                providerMetaJson = metaJson,
            )

            "reasoningDelta" -> AgentEvent.ReasoningDelta(
                seq = seq,
                text = rawEvent["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                providerMetaJson = metaJson,
            )

            "toolCall" -> {
                val callId = rawEvent["id"]?.jsonPrimitive?.contentOrNull ?: "call-$seq"
                val callObj = rawEvent["call"]?.jsonObject
                val toolName = callObj?.get("type")?.jsonPrimitive?.contentOrNull ?: "tool"
                AgentEvent.ToolCallStarted(
                    seq = seq,
                    callId = callId,
                    toolName = toolName,
                    inputJson = callObj?.toString() ?: "{}",
                    providerMetaJson = metaJson,
                )
            }

            "toolResult" -> {
                val callId = rawEvent["id"]?.jsonPrimitive?.contentOrNull ?: "call-$seq"
                val isError = rawEvent["isError"]?.jsonPrimitive?.booleanOrNull ?: false
                val output = rawEvent["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
                AgentEvent.ToolCallFinished(
                    seq = seq,
                    callId = callId,
                    outputJson = JsonPrimitive(output).toString(),
                    isError = isError,
                    providerMetaJson = metaJson,
                )
            }

            "planUsage", "planUpdated" -> AgentEvent.PlanUpdated(
                seq = seq,
                planJson = rawEvent.toString(),
                providerMetaJson = metaJson,
            )

            "inputRequested" -> {
                val requestId = rawEvent["requestId"]?.jsonPrimitive?.contentOrNull ?: "req-$seq"
                val questions = rawEvent["questions"]?.toString() ?: "[]"
                AgentEvent.InputRequested(
                    seq = seq,
                    requestId = RequestId(requestId),
                    payloadJson = questions,
                    providerMetaJson = metaJson,
                )
            }

            "error" -> AgentEvent.TurnFailed(
                seq = seq,
                message = rawEvent["message"]?.jsonPrimitive?.contentOrNull ?: "Harness error",
                providerMetaJson = metaJson,
            )

            "done" -> {
                val status = rawEvent["status"]?.jsonPrimitive?.contentOrNull
                val sessionId = rawEvent["sessionId"]?.jsonPrimitive?.contentOrNull
                when (status) {
                    "interrupted" -> AgentEvent.TurnInterrupted(seq = seq, providerMetaJson = metaJson)
                    "errored" -> AgentEvent.TurnFailed(
                        seq = seq,
                        message = rawEvent["error"]?.jsonPrimitive?.contentOrNull ?: "Turn errored",
                        providerMetaJson = metaJson,
                    )
                    else -> AgentEvent.TurnCompleted(
                        seq = seq,
                        turnId = TurnId("turn-$seq"),
                        providerSessionId = sessionId,
                        providerMetaJson = metaJson,
                    )
                }
            }

            else -> null
        }
    }
}
