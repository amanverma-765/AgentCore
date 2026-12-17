package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.account.AccountManager
import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.ExecutionConfig
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.ToolCallStatus
import com.ark.agentcore.domain.model.TranscriptContent
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnOverrides
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UsageWindow
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.port.TurnBridgePort
import com.ark.agentcore.domain.port.WorkspaceGitPort
import com.ark.agentcore.domain.storage.GuestWorkspaceFiles
import com.ark.agentcore.mvi.account.AccountStore
import com.ark.agentcore.mvi.account.OrbitAccountStore
import com.ark.agentcore.mvi.git.OrbitWorkspaceGitStore
import com.ark.agentcore.mvi.git.WorkspaceGitStore
import com.ark.agentcore.mvi.harness.HarnessCatalogStore
import com.ark.agentcore.mvi.harness.OrbitHarnessCatalogStore
import com.ark.agentcore.mvi.workspace.OrbitWorkspaceStore
import com.ark.agentcore.mvi.workspace.WorkspaceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LiveTurnState(
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
    val planUsage: List<UsageWindow> = emptyList(),
)

/**
 * Owns Turn execution, streaming buffers, Tool Call persistence, User Input Question transitions,
 * startup reconciliation, and thread cleanup on the application CoroutineScope.
 */
class SessionCoordinator(
    private val appScope: CoroutineScope,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: TurnBridgePort,
    private val sessionRepository: SessionRepository,
    private val accountManager: AccountManager,
    private val guestFiles: GuestWorkspaceFiles,
    private val gitPort: WorkspaceGitPort,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private class ThreadSession(
        val scope: CoroutineScope,
        val store: SessionStore,
        val liveState: MutableStateFlow<LiveTurnState> = MutableStateFlow(LiveTurnState()),
        val mutex: Mutex = Mutex(),
    )

    private val sessions = ConcurrentHashMap<ThreadId, ThreadSession>()
    private val liveStates = ConcurrentHashMap<ThreadId, MutableStateFlow<LiveTurnState>>()
    private val threadMutexes = ConcurrentHashMap<ThreadId, Mutex>()
    private val _errors = MutableSharedFlow<Pair<ThreadId, String>>(extraBufferCapacity = 64)
    val errors: Flow<Pair<ThreadId, String>> = _errors.asSharedFlow()

    private val startupReady = CompletableDeferred<Unit>()
    private val startupLaunched = AtomicBoolean(false)

    val runtimeState: StateFlow<RuntimeState> = runtimePort.runtimeState
    val batteryOptimizationRecommended: Flow<Unit> = runtimePort.batteryOptimizationRecommended

    init {
        appScope.launch {
            bridgePort.events.collect { envelope ->
                val mutex = threadMutexes.getOrPut(envelope.threadId) { Mutex() }
                mutex.withLock {
                    handleBridgeEvent(envelope.threadId, envelope.event)
                }
            }
        }
    }

    fun launchStartupReconciliation() {
        if (startupLaunched.compareAndSet(false, true)) {
            appScope.launch {
                try {
                    reconcileStartup()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // startupReady is still completed in reconcileStartup()'s finally block.
                }
            }
        }
    }

    suspend fun reconcileStartup(): Int = try {
        runtimePort.runOrphanSweep()
        sessionRepository.reconcileInterruptedOnStartup()
    } finally {
        startupReady.complete(Unit)
    }

    fun observeLiveState(threadId: ThreadId): StateFlow<LiveTurnState> =
        liveStates.getOrPut(threadId) { MutableStateFlow(LiveTurnState()) }.asStateFlow()

    fun storeFor(threadId: ThreadId): SessionStore =
        sessions.getOrPut(threadId) {
            val childScope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]))
            val live = liveStates.getOrPut(threadId) { MutableStateFlow(LiveTurnState()) }
            ThreadSession(
                scope = childScope,
                store = OrbitSessionStore(
                    scope = childScope,
                    threadId = threadId,
                    coordinator = this,
                    sessionRepository = sessionRepository,
                ),
                liveState = live,
                mutex = threadMutexes.getOrPut(threadId) { Mutex() },
            )
        }.store

    fun evict(threadId: ThreadId) {
        sessions.remove(threadId)?.scope?.cancel()
        liveStates.remove(threadId)
        threadMutexes.remove(threadId)
    }

    suspend fun deleteThread(threadId: ThreadId) {
        val thread = sessionRepository.getThread(threadId)
        evict(threadId)
        guestFiles.deleteThreadAttachments(threadId)
        val wt = thread?.worktree
        if (wt != null) {
            runCatching { gitPort.worktreeDelete(wt.repoPath, wt.path).getOrThrow() }
        }
        sessionRepository.deleteThread(threadId)
    }

    suspend fun sendMessage(
        threadId: ThreadId,
        prompt: String,
        attachments: List<String> = emptyList(),
        overrides: TurnOverrides? = null,
    ) {
        if (startupLaunched.get()) startupReady.await()
        val thread = sessionRepository.getThread(threadId)
        if (thread == null) {
            _errors.tryEmit(threadId to "Unknown thread: ${threadId.value}")
            return
        }
        val workspace = sessionRepository.getWorkspace(thread.workspaceId)
        if (workspace == null) {
            _errors.tryEmit(threadId to "Unknown workspace: ${thread.workspaceId.value}")
            return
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
        liveStateFor(threadId).update { it.copy(streamingText = "", streamingReasoning = "") }

        val startResult = runCatching {
            val env = accountManager.resolveTurnEnv(thread.activeHarnessId).getOrThrow()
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
            _errors.tryEmit(threadId to (err.message ?: "Failed to start turn"))
        }
    }

    suspend fun steer(threadId: ThreadId, message: String) {
        bridgePort.steerTurn(threadId, message).onFailure { err ->
            _errors.tryEmit(threadId to (err.message ?: "Steer failed"))
        }
    }

    suspend fun interrupt(threadId: ThreadId) {
        bridgePort.interruptTurn(threadId).onFailure { err ->
            _errors.tryEmit(threadId to (err.message ?: "Interrupt failed"))
        }
    }

    suspend fun respondInput(
        threadId: ThreadId,
        requestId: RequestId,
        answers: List<UserInputAnswer>,
    ) {
        bridgePort.respondInput(threadId, requestId, answers)
            .onSuccess {
                sessionRepository.updatePendingInputStatus(requestId, PendingInputStatus.ANSWERED)
            }
            .onFailure { err ->
                _errors.tryEmit(threadId to (err.message ?: "Input response failed"))
            }
    }

    private fun liveStateFor(threadId: ThreadId): MutableStateFlow<LiveTurnState> =
        liveStates.getOrPut(threadId) { MutableStateFlow(LiveTurnState()) }

    private suspend fun handleBridgeEvent(threadId: ThreadId, event: AgentEvent) {
        val live = liveStateFor(threadId)
        when (event) {
            is AgentEvent.TurnStarted -> {
                val thread = sessionRepository.getThread(threadId)
                if (thread != null && event.providerSessionId != null) {
                    sessionRepository.saveProviderSessionRef(
                        ProviderSessionRef(threadId, thread.activeHarnessId, event.providerSessionId!!),
                    )
                }
                sessionRepository.updateTurnStatus(threadId, TurnStatus.RUNNING, clockMs())
                live.update { it.copy(streamingText = "", streamingReasoning = "") }
            }

            is AgentEvent.TextDelta -> {
                live.update { it.copy(streamingText = it.streamingText + event.text) }
            }

            is AgentEvent.ReasoningDelta -> {
                live.update { it.copy(streamingReasoning = it.streamingReasoning + event.text) }
            }

            is AgentEvent.ToolCallStarted -> {
                sessionRepository.upsertToolCall(
                    threadId = threadId,
                    callId = event.callId,
                    createdAtEpochMs = clockMs(),
                    providerMetaJson = event.providerMetaJson,
                ) { existing ->
                    (existing ?: TranscriptContent.ToolCall(
                        callId = event.callId,
                        toolKind = event.toolKind,
                        title = event.title,
                        inputJson = event.inputJson,
                        status = ToolCallStatus.RUNNING,
                    )).copy(
                        toolKind = event.toolKind,
                        title = event.title,
                        inputJson = event.inputJson,
                    )
                }
            }

            is AgentEvent.ToolCallFinished -> {
                sessionRepository.upsertToolCall(
                    threadId = threadId,
                    callId = event.callId,
                    createdAtEpochMs = clockMs(),
                    providerMetaJson = event.providerMetaJson,
                ) { existing ->
                    (existing ?: TranscriptContent.ToolCall(callId = event.callId, toolKind = "tool")).copy(
                        status = if (event.isError) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                        output = event.output,
                        diff = event.diff,
                        previewPaths = event.previewPaths,
                        exitCode = event.exitCode,
                    )
                }
            }

            is AgentEvent.ToolReviewed -> {
                sessionRepository.upsertToolCall(
                    threadId = threadId,
                    callId = event.callId,
                    createdAtEpochMs = clockMs(),
                    providerMetaJson = event.providerMetaJson,
                ) { existing ->
                    (existing ?: TranscriptContent.ToolCall(callId = event.callId, toolKind = "tool"))
                        .copy(review = event.review)
                }
            }

            is AgentEvent.PlanUsage -> {
                live.update { it.copy(planUsage = event.windows) }
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = UUID.randomUUID().toString(),
                        threadId = threadId,
                        seq = 0L,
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
                live.update { it.copy(contextTokens = event.tokens, contextWindow = event.window) }
            }

            is AgentEvent.TokenUsage,
            is AgentEvent.AvailableCommands,
            is AgentEvent.SubagentEvent -> Unit

            is AgentEvent.GeneratedImage -> {
                sessionRepository.appendTranscriptItem(
                    TranscriptItem(
                        id = event.imageId,
                        threadId = threadId,
                        seq = 0L,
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
                        seq = 0L,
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
                flushStreamingBuffers(threadId, live, event.providerMetaJson)
                val thread = sessionRepository.getThread(threadId)
                if (thread != null && event.providerSessionId != null) {
                    sessionRepository.saveProviderSessionRef(
                        ProviderSessionRef(threadId, thread.activeHarnessId, event.providerSessionId!!),
                    )
                }
                live.update { it.copy(streamingText = "", streamingReasoning = "") }
                sessionRepository.updateTurnStatus(threadId, TurnStatus.IDLE, clockMs())
            }

            is AgentEvent.TurnFailed -> {
                flushStreamingBuffers(threadId, live, event.providerMetaJson)
                live.update { it.copy(streamingText = "", streamingReasoning = "") }
                sessionRepository.updateTurnStatus(threadId, TurnStatus.FAILED, clockMs())
                _errors.tryEmit(threadId to event.message)
            }

            is AgentEvent.TurnInterrupted -> {
                flushStreamingBuffers(threadId, live, event.providerMetaJson)
                live.update { it.copy(streamingText = "", streamingReasoning = "") }
                sessionRepository.updateTurnStatus(threadId, TurnStatus.INTERRUPTED, clockMs())
            }
        }
    }

    private suspend fun flushStreamingBuffers(
        threadId: ThreadId,
        live: MutableStateFlow<LiveTurnState>,
        providerMetaJson: String?,
    ) {
        val current = live.value
        if (current.streamingReasoning.isNotEmpty()) {
            sessionRepository.appendTranscriptItem(
                TranscriptItem(
                    id = UUID.randomUUID().toString(),
                    threadId = threadId,
                    seq = 0L,
                    content = TranscriptContent.Reasoning(current.streamingReasoning),
                    providerMetaJson = providerMetaJson,
                    createdAtEpochMs = clockMs(),
                ),
            )
        }
        if (current.streamingText.isNotEmpty()) {
            sessionRepository.appendTranscriptItem(
                TranscriptItem(
                    id = UUID.randomUUID().toString(),
                    threadId = threadId,
                    seq = 0L,
                    content = TranscriptContent.Assistant(current.streamingText),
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

val mviModule = module {
    single {
        AccountManager(
            scope = get(named("app")),
            sessionRepository = get(),
            apiKeyStore = get(),
            guestFiles = get(),
            authBridge = get(),
        )
    }
    single {
        SessionCoordinator(
            appScope = get(named("app")),
            runtimePort = get(),
            bridgePort = get(),
            sessionRepository = get(),
            accountManager = get(),
            guestFiles = get(),
            gitPort = get(),
        )
    }
    single<WorkspaceStore> {
        OrbitWorkspaceStore(
            scope = get(named("app")),
            sessionRepository = get(),
            gitPort = get(),
            sessionCoordinator = get(),
        )
    }
    single<AccountStore> {
        OrbitAccountStore(
            scope = get(named("app")),
            accountManager = get(),
        )
    }
    single<HarnessCatalogStore> {
        OrbitHarnessCatalogStore(
            scope = get(named("app")),
            catalogPort = get(),
        )
    }
    single<WorkspaceGitStore> {
        OrbitWorkspaceGitStore(
            scope = get(named("app")),
            gitPort = get(),
        )
    }
}
