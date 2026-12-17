package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TranscriptKind
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.usecase.StartTurnUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import java.util.UUID

data class SessionMviState(
    val threadId: ThreadId,
    val turnStatus: TurnStatus = TurnStatus.IDLE,
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val transcript: List<TranscriptItem> = emptyList(),
    val pendingInputs: List<PendingInput> = emptyList(),
)

sealed interface SessionSideEffect {
    data class Error(val message: String) : SessionSideEffect
}

interface SessionStore : ContainerHost<SessionMviState, SessionSideEffect> {
    fun sendMessage(prompt: String): Job
    fun steer(message: String): Job
    fun interrupt(): Job
    fun respondInput(requestId: RequestId, responseJson: String): Job
}

internal class OrbitSessionStore(
    scope: CoroutineScope,
    private val threadId: ThreadId,
    private val startTurn: StartTurnUseCase,
    private val bridgePort: AgentBridgePort,
    private val sessionRepository: SessionRepository,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : SessionStore {

    override val container: Container<SessionMviState, SessionSideEffect> =
        scope.container(SessionMviState(threadId = threadId))

    init {
        scope.launch {
            sessionRepository.observeTranscript(threadId).collect { items ->
                intent { reduce { state.copy(transcript = items) } }
            }
        }
        scope.launch {
            sessionRepository.observePendingInputs(threadId).collect { pending ->
                intent { reduce { state.copy(pendingInputs = pending) } }
            }
        }
        scope.launch {
            sessionRepository.observeThread(threadId).collect { thread ->
                if (thread != null) {
                    intent { reduce { state.copy(turnStatus = thread.turnStatus) } }
                }
            }
        }
        scope.launch {
            bridgePort.events
                .filter { it.threadId == threadId }
                .map { it.event }
                .collect { event -> intent { handleBridgeEvent(event) } }
        }
    }

    override fun sendMessage(prompt: String) = intent {
        val now = clockMs()
        sessionRepository.appendTranscriptItem(
            TranscriptItem(
                id = UUID.randomUUID().toString(),
                threadId = threadId,
                seq = now,
                kind = TranscriptKind.USER,
                contentJson = """{"text":${orgJsonString(prompt)}}""",
                createdAtEpochMs = now,
            ),
        )
        reduce { state.copy(streamingText = "", streamingReasoning = "", turnStatus = TurnStatus.RUNNING) }
        startTurn(threadId, prompt).onFailure { err ->
            reduce { state.copy(turnStatus = TurnStatus.FAILED) }
            postSideEffect(SessionSideEffect.Error(err.message ?: "Failed to start turn"))
        }
    }

    override fun steer(message: String) = intent {
        bridgePort.steerTurn(threadId, message).onFailure { err ->
            postSideEffect(SessionSideEffect.Error(err.message ?: "Steer failed"))
        }
    }

    override fun interrupt() = intent {
        bridgePort.interruptTurn(threadId).onFailure { err ->
            postSideEffect(SessionSideEffect.Error(err.message ?: "Interrupt failed"))
        }
    }

    override fun respondInput(requestId: RequestId, responseJson: String) = intent {
        bridgePort.respondInput(threadId, requestId, responseJson)
            .onSuccess {
                sessionRepository.updatePendingInputStatus(requestId, PendingInputStatus.ANSWERED)
            }
            .onFailure { err ->
                postSideEffect(SessionSideEffect.Error(err.message ?: "Input response failed"))
            }
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionMviState, SessionSideEffect>.handleBridgeEvent(
        event: AgentEvent,
    ) {
        when (event) {
            is AgentEvent.TurnStarted -> {
                val thread = sessionRepository.getThread(threadId)
                if (thread != null && event.providerSessionId != null) {
                    sessionRepository.saveProviderSessionRef(
                        ProviderSessionRef(threadId, thread.activeHarnessId, event.providerSessionId!!),
                    )
                }
                reduce { state.copy(turnStatus = TurnStatus.RUNNING, streamingText = "", streamingReasoning = "") }
            }

            is AgentEvent.TextDelta -> {
                reduce { state.copy(streamingText = state.streamingText + event.text) }
            }

            is AgentEvent.ReasoningDelta -> {
                reduce { state.copy(streamingReasoning = state.streamingReasoning + event.text) }
            }

            is AgentEvent.ToolCallStarted -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = event.callId,
                        threadId = threadId,
                        seq = event.seq,
                        kind = TranscriptKind.TOOL_CALL,
                        contentJson = """{"callId":${orgJsonString(event.callId)},"tool":${orgJsonString(event.toolName)},"input":${event.inputJson}}""",
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.ToolCallFinished -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = "${event.callId}:result",
                        threadId = threadId,
                        seq = event.seq,
                        kind = TranscriptKind.TOOL_CALL,
                        contentJson = """{"callId":${orgJsonString(event.callId)},"output":${event.outputJson},"isError":${event.isError}}""",
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.PlanUpdated -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = UUID.randomUUID().toString(),
                        threadId = threadId,
                        seq = event.seq,
                        kind = TranscriptKind.PLAN,
                        contentJson = event.planJson,
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.InputRequested -> {
                sessionRepository.savePendingInput(
                    PendingInput(
                        id = UUID.randomUUID().toString(),
                        threadId = threadId,
                        requestId = event.requestId,
                        payloadJson = event.payloadJson,
                        status = PendingInputStatus.PENDING,
                    ),
                )
            }

            is AgentEvent.TurnCompleted -> {
                val finalText = state.streamingText
                if (finalText.isNotEmpty()) {
                    sessionRepository.appendTranscriptItem(
                        TranscriptItem(
                            id = UUID.randomUUID().toString(),
                            threadId = threadId,
                            seq = event.seq,
                            kind = TranscriptKind.ASSISTANT,
                            contentJson = """{"text":${orgJsonString(finalText)}}""",
                            providerMetaJson = event.providerMetaJson,
                            createdAtEpochMs = clockMs(),
                        ),
                    )
                }
                val thread = sessionRepository.getThread(threadId)
                if (thread != null && event.providerSessionId != null) {
                    sessionRepository.saveProviderSessionRef(
                        ProviderSessionRef(threadId, thread.activeHarnessId, event.providerSessionId!!),
                    )
                }
                sessionRepository.updateTurnStatus(threadId, TurnStatus.IDLE, clockMs())
                reduce { state.copy(turnStatus = TurnStatus.IDLE, streamingText = "", streamingReasoning = "") }
            }

            is AgentEvent.TurnFailed -> {
                sessionRepository.updateTurnStatus(threadId, TurnStatus.FAILED, clockMs())
                reduce { state.copy(turnStatus = TurnStatus.FAILED) }
                postSideEffect(SessionSideEffect.Error(event.message))
            }

            is AgentEvent.TurnInterrupted -> {
                sessionRepository.updateTurnStatus(threadId, TurnStatus.INTERRUPTED, clockMs())
                reduce { state.copy(turnStatus = TurnStatus.INTERRUPTED) }
            }
        }
    }

    private fun orgJsonString(value: String): String {
        val escaped = buildString(value.length + 2) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
        return escaped
    }
}
