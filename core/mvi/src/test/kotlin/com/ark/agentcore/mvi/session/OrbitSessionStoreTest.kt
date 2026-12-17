package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.BridgeEventEnvelope
import com.ark.agentcore.domain.model.HarnessDescriptor
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.Thread
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TranscriptKind
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.usecase.StartTurnUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitSessionStoreTest {

    @Test
    fun `streams text deltas and persists assistant message on turn completed`() = runBlocking {
        val repo = InMemorySessionRepository()
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-1")
        val harnessId = HarnessId("claude")
        repo.saveWorkspace(Workspace(wsId, "repo", "/root/repo", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Test", harnessId, "claude-sonnet", TurnStatus.IDLE, 1L))

        val bridge = FakeBridgePort()
        val startTurn = StartTurnUseCase(FakeRuntimePort(), bridge, repo, FakeVaultPort(), clockMs = { 10L })
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = OrbitSessionStore(
                scope = storeScope,
                threadId = threadId,
                startTurn = startTurn,
                bridgePort = bridge,
                sessionRepository = repo,
                clockMs = { 10L },
            )

            // Wait for onCreate collectors to subscribe
            withTimeout(2_000) {
                while (bridge.subscriberCount == 0) delay(5)
            }

            store.sendMessage("Hi").join()
            assertEquals(TurnStatus.RUNNING, store.container.stateFlow.value.turnStatus)

            bridge.emit(threadId, AgentEvent.TextDelta(seq = 1L, text = "Hello "))
            bridge.emit(threadId, AgentEvent.TextDelta(seq = 2L, text = "world"))
            withTimeout(2_000) {
                store.container.stateFlow.first { it.streamingText == "Hello world" }
            }

            bridge.emit(threadId, AgentEvent.TurnCompleted(seq = 3L, turnId = TurnId("t-1"), providerSessionId = "p-123"))
            val state = withTimeout(2_000) {
                store.container.stateFlow.first { it.turnStatus == TurnStatus.IDLE && it.transcript.size == 2 }
            }

            assertEquals("", state.streamingText)
            assertEquals(TranscriptKind.USER, state.transcript[0].kind)
            assertEquals(1L, state.transcript[0].seq)
            assertEquals(TranscriptKind.ASSISTANT, state.transcript[1].kind)
            assertEquals(2L, state.transcript[1].seq)
            assertEquals("p-123", repo.getProviderSessionRef(threadId, harnessId)?.providerSessionId)
        } finally {
            storeScope.cancel()
        }
    }
}

private class FakeRuntimePort : GuestRuntimePort {
    override val runtimeState: StateFlow<RuntimeState> = MutableStateFlow(RuntimeState.Uninitialized)
    override val batteryOptimizationRecommended: Flow<Unit> = emptyFlow()
    override suspend fun ensureReady(): Result<BridgeEndpoint> = Result.success(BridgeEndpoint(port = 4000, bearerToken = "b"))
    override suspend fun stop() {}
    override suspend fun runOrphanSweep() {}
    override suspend fun prepareOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): Result<String> = Result.success("/tmp")
}

private class FakeBridgePort : AgentBridgePort {
    private val _events = MutableSharedFlow<BridgeEventEnvelope>(extraBufferCapacity = 32)
    override val events: Flow<BridgeEventEnvelope> = _events
    val subscriberCount: Int get() = _events.subscriptionCount.value

    suspend fun emit(threadId: ThreadId, event: AgentEvent) {
        _events.emit(BridgeEventEnvelope(threadId, event))
    }

    override suspend fun connect(endpoint: BridgeEndpoint): Result<Unit> = Result.success(Unit)
    override suspend fun disconnect() {}
    override suspend fun health(): Result<Boolean> = Result.success(true)
    override suspend fun listHarnesses(): Result<List<HarnessDescriptor>> = Result.success(emptyList())
    override suspend fun listModels(harnessId: HarnessId): Result<List<String>> = Result.success(emptyList())
    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> = Result.success(TurnId("t-1"))
    override suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit> = Result.success(Unit)
    override suspend fun interruptTurn(threadId: ThreadId): Result<Unit> = Result.success(Unit)
    override suspend fun respondInput(threadId: ThreadId, requestId: RequestId, responseJson: String): Result<Unit> = Result.success(Unit)
}

private class FakeVaultPort : CredentialVaultPort {
    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) {}
    override suspend fun getApiKey(accountId: AccountId): String? = null
    override suspend fun deleteApiKey(accountId: AccountId) {}
    override suspend fun buildTurnEnv(account: Account): Map<String, String> = emptyMap()
}

private class InMemorySessionRepository : SessionRepository {
    private val workspaces = mutableMapOf<WorkspaceId, Workspace>()
    private val threads = mutableMapOf<ThreadId, MutableStateFlow<Thread?>>()
    private val transcripts = mutableMapOf<ThreadId, MutableStateFlow<List<TranscriptItem>>>()
    private val refs = mutableMapOf<Pair<ThreadId, HarnessId>, ProviderSessionRef>()

    override fun observeWorkspaces(): Flow<List<Workspace>> = emptyFlow()
    override fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>> = emptyFlow()
    override fun observeThread(threadId: ThreadId): Flow<Thread?> =
        threads.getOrPut(threadId) { MutableStateFlow(null) }
    override fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>> =
        transcripts.getOrPut(threadId) { MutableStateFlow(emptyList()) }
    override fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>> = emptyFlow()
    override fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> = emptyFlow()

    override suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace? = workspaces[workspaceId]
    override suspend fun saveWorkspace(workspace: Workspace) { workspaces[workspace.id] = workspace }
    override suspend fun getThread(threadId: ThreadId): Thread? = threads[threadId]?.value
    override suspend fun saveThread(thread: Thread) {
        threads.getOrPut(thread.id) { MutableStateFlow(thread) }.value = thread
    }
    override suspend fun updateTurnStatus(threadId: ThreadId, status: TurnStatus, updatedAtEpochMs: Long) {
        threads[threadId]?.let { flow ->
            flow.value = flow.value?.copy(turnStatus = status, updatedAtEpochMs = updatedAtEpochMs)
        }
    }
    override suspend fun getProviderSessionRef(threadId: ThreadId, harnessId: HarnessId): ProviderSessionRef? =
        refs[threadId to harnessId]
    override suspend fun saveProviderSessionRef(ref: ProviderSessionRef) {
        refs[ref.threadId to ref.harnessId] = ref
    }
    override suspend fun appendTranscriptItem(item: TranscriptItem) {
        val flow = transcripts.getOrPut(item.threadId) { MutableStateFlow(emptyList()) }
        val nextSeq = (flow.value.maxOfOrNull { it.seq } ?: 0L) + 1L
        flow.value = flow.value + item.copy(seq = nextSeq)
    }
    override suspend fun savePendingInput(input: PendingInput) {}
    override suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus) {}
    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? = null
    override suspend fun saveAccount(account: Account) {}
    override suspend fun reconcileInterruptedOnStartup(): Int = 0
}
