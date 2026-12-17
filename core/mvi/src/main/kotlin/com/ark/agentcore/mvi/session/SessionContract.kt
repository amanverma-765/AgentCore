package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.ExecutionConfig
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.ToolCallStatus
import com.ark.agentcore.domain.model.TranscriptContent
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnOverrides
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UsageWindow
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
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
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
    val planUsage: List<UsageWindow> = emptyList(),
    val transcript: List<TranscriptItem> = emptyList(),
    val pendingInputs: List<PendingInput> = emptyList(),
)

sealed interface SessionSideEffect {
    data class Error(val message: String) : SessionSideEffect
}

interface SessionStore : ContainerHost<SessionMviState, SessionSideEffect> {
    fun sendMessage(
        prompt: String,
        attachments: List<String> = emptyList(),
        overrides: TurnOverrides? = null,
    ): Job

    fun steer(message: String): Job
    fun interrupt(): Job
    fun respondInput(requestId: RequestId, answers: List<UserInputAnswer>): Job
}

internal class OrbitSessionStore(
    scope: CoroutineScope,
    private val threadId: ThreadId,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVaultPort,
    private val awaitStartup: suspend () -> Unit = {},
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

    override fun sendMessage(
        prompt: String,
        attachments: List<String>,
        overrides: TurnOverrides?,
    ) = intent {
        awaitStartup()
        val thread = sessionRepository.getThread(threadId)
        if (thread == null) {
            postSideEffect(SessionSideEffect.Error("Unknown thread: ${threadId.value}"))
            return@intent
        }
        val workspace = sessionRepository.getWorkspace(thread.workspaceId)
        if (workspace == null) {
            postSideEffect(SessionSideEffect.Error("Unknown workspace: ${thread.workspaceId.value}"))
            return@intent
        }

        val effectiveConfig = mergeExecutionConfig(thread.executionConfig, overrides)
        val now = clockMs()
        sessionRepository.appendTranscriptItem(
            TranscriptItem(
                id = UUID.randomUUID().toString(),
                threadId = threadId,
                seq = 0L,
                content = TranscriptContent.User(prompt),
                createdAtEpochMs = now,
            ),
        )
        sessionRepository.updateTurnStatus(threadId, TurnStatus.RUNNING, now)
        reduce { state.copy(streamingText = "", streamingReasoning = "", turnStatus = TurnStatus.RUNNING) }

        val startResult = runCatching {
            val endpoint = runtimePort.ensureReady().getOrThrow()
            val account = sessionRepository.getDefaultAccount(thread.activeHarnessId)
            val env = if (account != null) {
                credentialVault.resolveTurnEnv(account, runtimePort::prepareOAuthProfileDir).getOrThrow()
            } else {
                emptyMap()
            }
            bridgePort.connect(endpoint).getOrThrow()
            val sessionRef = sessionRepository.getProviderSessionRef(threadId, thread.activeHarnessId)
            bridgePort.startTurn(
                StartTurnRequest(
                    threadId = threadId,
                    harnessId = thread.activeHarnessId,
                    model = thread.activeModel,
                    prompt = prompt,
                    workingDir = thread.worktree?.path ?: workspace.guestPath,
                    providerSessionId = sessionRef?.providerSessionId,
                    executionConfig = effectiveConfig,
                    attachments = attachments,
                    systemInstructions = thread.systemInstructions ?: workspace.systemInstructions,
                    mcpServers = thread.mcpServers ?: workspace.mcpServers,
                    env = env,
                ),
            ).getOrThrow()
        }

        startResult.onFailure { err ->
            sessionRepository.updateTurnStatus(threadId, TurnStatus.FAILED, clockMs())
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

    override fun respondInput(requestId: RequestId, answers: List<UserInputAnswer>) = intent {
        bridgePort.respondInput(threadId, requestId, answers)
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
                sessionRepository.upsertTranscriptItem(
                    TranscriptItem(
                        id = event.callId,
                        threadId = threadId,
                        seq = event.seq,
                        content = TranscriptContent.ToolCall(
                            callId = event.callId,
                            toolKind = event.toolKind,
                            title = event.title,
                            inputJson = event.inputJson,
                            status = ToolCallStatus.RUNNING,
                        ),
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.ToolCallFinished -> {
                val existing = state.transcript
                    .firstOrNull { it.id == event.callId }
                    ?.content as? TranscriptContent.ToolCall
                val merged = (existing ?: TranscriptContent.ToolCall(callId = event.callId, toolKind = "tool")).copy(
                    status = if (event.isError) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                    output = event.output,
                    diff = event.diff,
                    previewPaths = event.previewPaths,
                    exitCode = event.exitCode,
                )
                sessionRepository.upsertTranscriptItem(
                    TranscriptItem(
                        id = event.callId,
                        threadId = threadId,
                        seq = event.seq,
                        content = merged,
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.ToolReviewed -> {
                val existing = state.transcript
                    .firstOrNull { it.id == event.callId }
                    ?.content as? TranscriptContent.ToolCall
                if (existing != null) {
                    sessionRepository.upsertTranscriptItem(
                        TranscriptItem(
                            id = event.callId,
                            threadId = threadId,
                            seq = event.seq,
                            content = existing.copy(review = event.review),
                            providerMetaJson = event.providerMetaJson,
                            createdAtEpochMs = clockMs(),
                        ),
                    )
                }
            }

            is AgentEvent.PlanUsage -> {
                reduce { state.copy(planUsage = event.windows) }
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = UUID.randomUUID().toString(),
                        threadId = threadId,
                        seq = event.seq,
                        content = TranscriptContent.PlanUsage(
                            windows = event.windows,
                            planLabel = event.planLabel,
                        ),
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.ContextUsage -> {
                reduce { state.copy(contextTokens = event.tokens, contextWindow = event.window) }
            }

            is AgentEvent.TokenUsage,
            is AgentEvent.AvailableCommands,
            is AgentEvent.SubagentEvent -> Unit

            is AgentEvent.GeneratedImage -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = event.imageId,
                        threadId = threadId,
                        seq = event.seq,
                        content = TranscriptContent.GeneratedImage(
                            imageId = event.imageId,
                            path = event.path,
                            name = event.name,
                            mimeType = event.mimeType,
                        ),
                        providerMetaJson = event.providerMetaJson,
                        createdAtEpochMs = clockMs(),
                    ),
                )
            }

            is AgentEvent.VisualArtifact -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = event.artifactId,
                        threadId = threadId,
                        seq = event.seq,
                        content = TranscriptContent.VisualArtifact(
                            artifactId = event.artifactId,
                            path = event.path,
                            title = event.title,
                        ),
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
                        questions = event.questions,
                        status = PendingInputStatus.PENDING,
                    ),
                )
            }

            is AgentEvent.TurnCompleted -> {
                flushStreamingBuffers(event.seq, event.providerMetaJson)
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
                flushStreamingBuffers(event.seq, event.providerMetaJson)
                sessionRepository.updateTurnStatus(threadId, TurnStatus.FAILED, clockMs())
                reduce { state.copy(turnStatus = TurnStatus.FAILED, streamingText = "", streamingReasoning = "") }
                postSideEffect(SessionSideEffect.Error(event.message))
            }

            is AgentEvent.TurnInterrupted -> {
                flushStreamingBuffers(event.seq, event.providerMetaJson)
                sessionRepository.updateTurnStatus(threadId, TurnStatus.INTERRUPTED, clockMs())
                reduce { state.copy(turnStatus = TurnStatus.INTERRUPTED, streamingText = "", streamingReasoning = "") }
            }
        }
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionMviState, SessionSideEffect>.flushStreamingBuffers(
        seq: Long,
        providerMetaJson: String?,
    ) {
        val reasoning = state.streamingReasoning
        if (reasoning.isNotEmpty()) {
            sessionRepository.appendTranscriptItem(
                TranscriptItem(
                    id = UUID.randomUUID().toString(),
                    threadId = threadId,
                    seq = seq,
                    content = TranscriptContent.Reasoning(reasoning),
                    providerMetaJson = providerMetaJson,
                    createdAtEpochMs = clockMs(),
                ),
            )
        }
        val finalText = state.streamingText
        if (finalText.isNotEmpty()) {
            sessionRepository.appendTranscriptItem(
                TranscriptItem(
                    id = UUID.randomUUID().toString(),
                    threadId = threadId,
                    seq = seq,
                    content = TranscriptContent.Assistant(finalText),
                    providerMetaJson = providerMetaJson,
                    createdAtEpochMs = clockMs(),
                ),
            )
        }
    }

    private fun mergeExecutionConfig(
        base: ExecutionConfig,
        overrides: TurnOverrides?,
    ): ExecutionConfig = if (overrides == null) {
        base
    } else {
        base.copy(
            planMode = overrides.planMode ?: base.planMode,
            reasoningLevel = overrides.reasoningLevel ?: base.reasoningLevel,
            approvalMode = overrides.approvalMode ?: base.approvalMode,
            modelOptionsJson = overrides.modelOptionsJson ?: base.modelOptionsJson,
            codeMode = overrides.codeMode ?: base.codeMode,
            zeronMcpOnly = overrides.zeronMcpOnly ?: base.zeronMcpOnly,
            disableNativeSubagents = overrides.disableNativeSubagents ?: base.disableNativeSubagents,
        )
    }
}
