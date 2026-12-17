package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.AgentLoginMode
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
import com.ark.agentcore.domain.model.AgentLoginStatus
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.BridgeEventEnvelope
import com.ark.agentcore.domain.model.GitHistoryPage
import com.ark.agentcore.domain.model.GitStatusResult
import com.ark.agentcore.domain.model.HarnessCommandsResult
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
import com.ark.agentcore.domain.model.TranscriptContent
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.model.Worktree
import com.ark.agentcore.domain.model.WorktreeSpec
import com.ark.agentcore.domain.account.AccountManager
import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.port.ApiKeyStore
import com.ark.agentcore.domain.port.AuthBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.port.TurnBridgePort
import com.ark.agentcore.domain.storage.GuestWorkspaceFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class OrbitSessionStoreTest {

    @Test
    fun `streams text deltas and persists assistant message on turn completed`() = runBlocking {
        val repo = InMemorySessionRepository()
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-1")
        val harnessId = HarnessId.CLAUDE_CODE
        repo.saveWorkspace(Workspace(wsId, "repo", "/root/repo", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Test", harnessId, "claude-sonnet", TurnStatus.IDLE, 1L))

        val bridge = FakeBridgePort()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = SessionCoordinator(
                appScope = storeScope,
                runtimePort = FakeRuntimePort(),
                bridgePort = bridge,
                sessionRepository = repo,
                accountManager = fakeAccountManager(storeScope, repo),
                guestFiles = fakeGuestFiles(),
                gitPort = FakeGitPort(),
                clockMs = { 10L },
            )
            val store = coordinator.storeFor(threadId)

            withTimeout(2_000) {
                while (bridge.subscriberCount == 0) delay(5)
            }

            store.sendMessage("Hi").join()
            withTimeout(2_000) {
                store.container.stateFlow.first { it.turnStatus == TurnStatus.RUNNING }
            }

            bridge.emit(threadId, AgentEvent.ReasoningDelta(seq = 1L, text = "Thinking... "))
            bridge.emit(threadId, AgentEvent.TextDelta(seq = 2L, text = "Hello "))
            bridge.emit(threadId, AgentEvent.TextDelta(seq = 3L, text = "world"))
            withTimeout(2_000) {
                store.container.stateFlow.first {
                    it.streamingReasoning == "Thinking... " && it.streamingText == "Hello world"
                }
            }

            bridge.emit(threadId, AgentEvent.TurnCompleted(seq = 4L, turnId = TurnId("t-1"), providerSessionId = "p-123"))
            val state = withTimeout(2_000) {
                store.container.stateFlow.first {
                    it.turnStatus == TurnStatus.IDLE && it.transcript.size == 3 && it.streamingText.isEmpty()
                }
            }

            assertEquals("", state.streamingText)
            assertEquals("", state.streamingReasoning)
            assertEquals(TranscriptContent.User("Hi"), state.transcript[0].content)
            assertEquals(1L, state.transcript[0].seq)
            assertEquals(TranscriptContent.Reasoning("Thinking... "), state.transcript[1].content)
            assertEquals(2L, state.transcript[1].seq)
            assertEquals(TranscriptContent.Assistant("Hello world"), state.transcript[2].content)
            assertEquals(3L, state.transcript[2].seq)
            assertEquals("p-123", repo.getProviderSessionRef(threadId, harnessId)?.providerSessionId)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `starts turn with oauth profile dir and resume ref`() = runBlocking {
        val repo = InMemorySessionRepository()
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-oauth")
        val harnessId = HarnessId.CLAUDE_CODE
        val accountId = AccountId("acc-1")

        repo.saveWorkspace(Workspace(wsId, "app", "/root/app", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Fix bug", harnessId, "claude-sonnet", TurnStatus.IDLE, 1L))
        repo.saveProviderSessionRef(ProviderSessionRef(threadId, harnessId, "prov-sess-99"))
        repo.saveAccount(Account(accountId, harnessId, AuthKind.OAUTH, "work", isDefault = true))

        val bridge = FakeBridgePort()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val accountManager = AccountManager(
                scope = storeScope,
                sessionRepository = repo,
                apiKeyStore = FakeApiKeyStore(),
                guestFiles = fakeGuestFiles(),
                authBridge = FakeAuthBridge(),
            )
            val coordinator = SessionCoordinator(
                appScope = storeScope,
                runtimePort = FakeRuntimePort(),
                bridgePort = bridge,
                sessionRepository = repo,
                accountManager = accountManager,
                guestFiles = fakeGuestFiles(),
                gitPort = FakeGitPort(),
                clockMs = { 100L },
            )
            val store = coordinator.storeFor(threadId)
            store.sendMessage("Please fix the bug").join()

            assertEquals(TurnStatus.RUNNING, repo.getThread(threadId)?.turnStatus)
            val req = bridge.lastStartRequest!!
            assertEquals("prov-sess-99", req.providerSessionId)
            assertEquals("/var/lib/agentcore/accounts/claude-code/acc-1", req.env["CLAUDE_CONFIG_DIR"])
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `marks thread failed in Room when startTurn fails`(): Unit = runBlocking {
        val repo = InMemorySessionRepository()
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-fail")
        repo.saveWorkspace(Workspace(wsId, "app", "/root/app", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Fix bug", HarnessId.CODEX, "gpt-5", TurnStatus.IDLE, 1L))

        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = SessionCoordinator(
                appScope = storeScope,
                runtimePort = FakeRuntimePort(),
                bridgePort = FakeBridgePort(failStartTurn = true),
                sessionRepository = repo,
                accountManager = fakeAccountManager(storeScope, repo),
                guestFiles = fakeGuestFiles(),
                gitPort = FakeGitPort(),
                clockMs = { 200L },
            )
            val store = coordinator.storeFor(threadId)
            store.sendMessage("hello").join()
            assertEquals(TurnStatus.FAILED, repo.getThread(threadId)?.turnStatus)
            withTimeout(2_000) {
                store.container.stateFlow.first { it.turnStatus == TurnStatus.FAILED }
            }
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `preserves partial streaming text in Room on turn interrupted`() = runBlocking {
        val repo = InMemorySessionRepository()
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-int")
        repo.saveWorkspace(Workspace(wsId, "repo", "/root/repo", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Test", HarnessId.CLAUDE_CODE, "claude-sonnet", TurnStatus.IDLE, 1L))

        val bridge = FakeBridgePort()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = SessionCoordinator(
                appScope = storeScope,
                runtimePort = FakeRuntimePort(),
                bridgePort = bridge,
                sessionRepository = repo,
                accountManager = fakeAccountManager(storeScope, repo),
                guestFiles = fakeGuestFiles(),
                gitPort = FakeGitPort(),
                clockMs = { 10L },
            )
            val store = coordinator.storeFor(threadId)
            withTimeout(2_000) {
                while (bridge.subscriberCount == 0) delay(5)
            }

            store.sendMessage("Hi").join()
            bridge.emit(threadId, AgentEvent.TextDelta(seq = 1L, text = "Partial answer"))
            withTimeout(2_000) {
                store.container.stateFlow.first { it.streamingText == "Partial answer" }
            }

            bridge.emit(threadId, AgentEvent.TurnInterrupted(seq = 2L))
            val state = withTimeout(2_000) {
                store.container.stateFlow.first {
                    it.turnStatus == TurnStatus.INTERRUPTED && it.transcript.size == 2 && it.streamingText.isEmpty()
                }
            }

            assertEquals("", state.streamingText)
            assertEquals(TranscriptContent.Assistant("Partial answer"), state.transcript[1].content)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `reconcileStartup sweeps orphans, reconciles stale turns, and gates sendMessage`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val repo = InMemorySessionRepository(reconcileCount = 2)
        val wsId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-gate")
        repo.saveWorkspace(Workspace(wsId, "repo", "/root/repo", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Test", HarnessId.CLAUDE_CODE, "claude-sonnet", TurnStatus.IDLE, 1L))

        val runtime = FakeRuntimePort(sweepGate = gate)
        val bridge = FakeBridgePort()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = SessionCoordinator(
                appScope = storeScope,
                runtimePort = runtime,
                bridgePort = bridge,
                sessionRepository = repo,
                accountManager = fakeAccountManager(storeScope, repo),
                guestFiles = fakeGuestFiles(),
                gitPort = FakeGitPort(),
            )
            coordinator.launchStartupReconciliation()
            val store = coordinator.storeFor(threadId)
            val sendJob = store.sendMessage("Wait for startup")

            delay(50)
            assertTrue(bridge.lastStartRequest == null)

            gate.complete(Unit)
            sendJob.join()
            assertTrue(runtime.orphanSwept)
            assertTrue(bridge.lastStartRequest != null)
        } finally {
            storeScope.cancel()
        }
    }
}

private fun fakeGuestFiles(): GuestWorkspaceFiles {
    val dir = Files.createTempDirectory("agentcore-session-test").toFile()
    return GuestWorkspaceFiles(
        rootfsDir = { dir },
        dispatchers = object : DispatcherProvider {
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
        },
    )
}

private class FakeRuntimePort(
    private val failEnsureReady: Boolean = false,
    private val sweepGate: CompletableDeferred<Unit>? = null,
) : GuestRuntimePort {
    var orphanSwept = false
    override val runtimeState: StateFlow<RuntimeState> = MutableStateFlow(RuntimeState.Uninitialized)
    override val batteryOptimizationRecommended: Flow<Unit> = emptyFlow()

    override suspend fun ensureReady(): Result<BridgeEndpoint> =
        if (failEnsureReady) {
            Result.failure(IllegalStateException("proot failed"))
        } else {
            Result.success(BridgeEndpoint(port = 4000, bearerToken = "b"))
        }

    override suspend fun stop() {}
    override suspend fun runOrphanSweep() {
        sweepGate?.await()
        orphanSwept = true
    }
}

private class FakeBridgePort(
    private val failStartTurn: Boolean = false,
) : TurnBridgePort {
    var lastStartRequest: StartTurnRequest? = null
    private val _events = MutableSharedFlow<BridgeEventEnvelope>(extraBufferCapacity = 32)
    override val events: Flow<BridgeEventEnvelope> = _events
    val subscriberCount: Int get() = _events.subscriptionCount.value

    suspend fun emit(threadId: ThreadId, event: AgentEvent) {
        _events.emit(BridgeEventEnvelope(threadId, event))
    }

    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> {
        if (failStartTurn) return Result.failure(IllegalStateException("bridge down"))
        lastStartRequest = request
        return Result.success(TurnId("t-1"))
    }
    override suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit> = Result.success(Unit)
    override suspend fun interruptTurn(threadId: ThreadId): Result<Unit> = Result.success(Unit)
    override suspend fun respondInput(
        threadId: ThreadId,
        requestId: RequestId,
        answers: List<UserInputAnswer>,
    ): Result<Unit> = Result.success(Unit)
}

private class FakeGitPort : com.ark.agentcore.domain.port.WorkspaceGitPort {
    override suspend fun gitStatus(repoPath: String) = Result.success(GitStatusResult())
    override suspend fun gitDiff(repoPath: String, path: String?) = Result.success("")
    override suspend fun gitHistory(repoPath: String, limit: Int, cursor: Int?) = Result.success(GitHistoryPage())
    override suspend fun worktreeCreate(spec: WorktreeSpec) =
        Result.success(Worktree(spec.repoPath, "${spec.repoPath}/.wt", "agentcore/wt"))
    override suspend fun worktreeDelete(repoPath: String, worktreePath: String) = Result.success(Unit)
    override suspend fun worktreeList(repoPath: String) = Result.success(emptyList<Worktree>())
}

private fun fakeAccountManager(scope: CoroutineScope, repo: SessionRepository): AccountManager =
    AccountManager(
        scope = scope,
        sessionRepository = repo,
        apiKeyStore = FakeApiKeyStore(),
        guestFiles = fakeGuestFiles(),
        authBridge = FakeAuthBridge(),
    )

private class FakeApiKeyStore : ApiKeyStore {
    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) {}
    override suspend fun getApiKey(accountId: AccountId): String? = null
    override suspend fun deleteApiKey(accountId: AccountId) {}
}

private class FakeAuthBridge : AuthBridgePort {
    override suspend fun authStart(harnessId: HarnessId, accountId: AccountId, profileDir: String) =
        Result.success(com.ark.agentcore.domain.model.AgentLoginStart("l1", "https://example.com", com.ark.agentcore.domain.model.AgentLoginMode.PASTE_CODE))
    override suspend fun authPoll(loginId: String) =
        Result.success(com.ark.agentcore.domain.model.AgentLoginPoll(com.ark.agentcore.domain.model.AgentLoginStatus.DONE))
    override suspend fun authSubmitCode(loginId: String, code: String) =
        Result.success(com.ark.agentcore.domain.model.AgentLoginPoll(com.ark.agentcore.domain.model.AgentLoginStatus.DONE))
    override suspend fun authCancel(loginId: String) = Result.success(Unit)
}

private class InMemorySessionRepository(
    private val reconcileCount: Int = 0,
) : SessionRepository {
    private val workspaces = mutableMapOf<WorkspaceId, Workspace>()
    private val threads = mutableMapOf<ThreadId, MutableStateFlow<Thread?>>()
    private val transcripts = mutableMapOf<ThreadId, MutableStateFlow<List<TranscriptItem>>>()
    private val refs = mutableMapOf<Pair<ThreadId, HarnessId>, ProviderSessionRef>()
    private val accounts = mutableListOf<Account>()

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
    override suspend fun deleteWorkspace(workspaceId: WorkspaceId) { workspaces.remove(workspaceId) }
    override suspend fun getThread(threadId: ThreadId): Thread? = threads[threadId]?.value
    override suspend fun saveThread(thread: Thread) {
        threads.getOrPut(thread.id) { MutableStateFlow(thread) }.value = thread
    }
    override suspend fun deleteThread(threadId: ThreadId) { threads.remove(threadId) }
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
    override suspend fun upsertTranscriptItem(item: TranscriptItem) {
        val flow = transcripts.getOrPut(item.threadId) { MutableStateFlow(emptyList()) }
        val existingIdx = flow.value.indexOfFirst { it.id == item.id }
        if (existingIdx >= 0) {
            val existingSeq = flow.value[existingIdx].seq
            flow.value = flow.value.toMutableList().also { it[existingIdx] = item.copy(seq = existingSeq) }
        } else {
            val nextSeq = (flow.value.maxOfOrNull { it.seq } ?: 0L) + 1L
            flow.value = flow.value + item.copy(seq = nextSeq)
        }
    }
    override suspend fun upsertToolCall(
        threadId: ThreadId,
        callId: String,
        createdAtEpochMs: Long,
        providerMetaJson: String?,
        transform: (TranscriptContent.ToolCall?) -> TranscriptContent.ToolCall,
    ) {
        val flow = transcripts.getOrPut(threadId) { MutableStateFlow(emptyList()) }
        val existingIdx = flow.value.indexOfFirst { it.id == callId }
        val existingItem = if (existingIdx >= 0) flow.value[existingIdx] else null
        val existingCall = existingItem?.content as? TranscriptContent.ToolCall
        val merged = transform(existingCall)
        if (existingIdx >= 0 && existingItem != null) {
            flow.value = flow.value.toMutableList().also {
                it[existingIdx] = existingItem.copy(
                    content = merged,
                    providerMetaJson = providerMetaJson ?: existingItem.providerMetaJson,
                )
            }
        } else {
            val nextSeq = (flow.value.maxOfOrNull { it.seq } ?: 0L) + 1L
            flow.value = flow.value + TranscriptItem(
                id = callId,
                threadId = threadId,
                seq = nextSeq,
                content = merged,
                providerMetaJson = providerMetaJson,
                createdAtEpochMs = createdAtEpochMs,
            )
        }
    }
    override suspend fun savePendingInput(input: PendingInput) {}
    override suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus) {}
    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? =
        accounts.firstOrNull { it.harnessId == harnessId && it.isDefault }
    override suspend fun saveAccount(account: Account) { accounts.add(account) }
    override suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) {}
    override suspend fun deleteAccount(accountId: AccountId) { accounts.removeAll { it.id == accountId } }
    override suspend fun reconcileInterruptedOnStartup(): Int = reconcileCount
}
