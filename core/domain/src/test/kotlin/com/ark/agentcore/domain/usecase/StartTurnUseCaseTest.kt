package com.ark.agentcore.domain.usecase

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AuthKind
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
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartTurnUseCaseTest {

    @Test
    fun `starts turn with oauth profile dir and resume ref`() = runTest {
        val repo = FakeSessionRepository()
        val workspaceId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-1")
        val harnessId = HarnessId("claude")
        val accountId = AccountId("acc-1")

        repo.saveWorkspace(Workspace(workspaceId, "app", "/root/app", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, workspaceId, "Fix bug", harnessId, "claude-sonnet", TurnStatus.IDLE, 1L))
        repo.saveProviderSessionRef(ProviderSessionRef(threadId, harnessId, "prov-sess-99"))
        repo.saveAccount(Account(accountId, harnessId, AuthKind.OAUTH, "work", isDefault = true))

        val runtime = FakeGuestRuntimePort()
        val bridge = FakeAgentBridgePort()
        val vault = FakeCredentialVaultPort()

        val useCase = StartTurnUseCase(runtime, bridge, repo, vault, clockMs = { 100L })
        val result = useCase(threadId, "Please fix the bug")

        assertTrue(result.isSuccess)
        assertEquals(TurnId("turn-1"), result.getOrNull())
        assertEquals(TurnStatus.RUNNING, repo.getThread(threadId)?.turnStatus)
        val req = bridge.lastStartRequest!!
        assertEquals("prov-sess-99", req.providerSessionId)
        assertEquals("/var/lib/agentcore/accounts/claude/acc-1", req.env["CLAUDE_CONFIG_DIR"])
    }

    @Test
    fun `marks thread failed when bridge startTurn fails`() = runTest {
        val repo = FakeSessionRepository()
        val workspaceId = WorkspaceId("ws-1")
        val threadId = ThreadId("th-1")
        repo.saveWorkspace(Workspace(workspaceId, "app", "/root/app", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, workspaceId, "Fix bug", HarnessId("codex"), "gpt-5", TurnStatus.IDLE, 1L))

        val bridge = FakeAgentBridgePort(failStartTurn = true)
        val useCase = StartTurnUseCase(FakeGuestRuntimePort(), bridge, repo, FakeCredentialVaultPort(), clockMs = { 200L })

        val result = useCase(threadId, "hello")
        assertTrue(result.isFailure)
        assertEquals(TurnStatus.FAILED, repo.getThread(threadId)?.turnStatus)
    }

    @Test
    fun `reconcile startup sweeps orphans and reconciles stale turns`() = runTest {
        val repo = FakeSessionRepository(reconcileCount = 2)
        val runtime = FakeGuestRuntimePort()
        val useCase = ReconcileStartupUseCase(runtime, repo)

        val reconciled = useCase()
        assertTrue(runtime.orphanSwept)
        assertEquals(2, reconciled)
    }
}

private class FakeGuestRuntimePort : GuestRuntimePort {
    var orphanSwept = false
    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Uninitialized)
    override val runtimeState: StateFlow<RuntimeState> = _state
    override val batteryOptimizationRecommended: Flow<Unit> = emptyFlow()

    override suspend fun ensureReady(): Result<BridgeEndpoint> =
        Result.success(BridgeEndpoint(port = 43210, bearerToken = "tok"))

    override suspend fun stop() {}
    override suspend fun runOrphanSweep() {
        orphanSwept = true
    }

    override suspend fun prepareOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): Result<String> =
        Result.success("/var/lib/agentcore/accounts/${harnessId.value}/${accountId.value}")
}

private class FakeAgentBridgePort(
    private val failStartTurn: Boolean = false,
) : AgentBridgePort {
    var lastStartRequest: StartTurnRequest? = null
    override val events: Flow<BridgeEventEnvelope> = MutableSharedFlow()

    override suspend fun connect(endpoint: BridgeEndpoint): Result<Unit> = Result.success(Unit)
    override suspend fun disconnect() {}
    override suspend fun health(): Result<Boolean> = Result.success(true)
    override suspend fun listHarnesses(): Result<List<HarnessDescriptor>> = Result.success(emptyList())
    override suspend fun listModels(harnessId: HarnessId): Result<List<String>> = Result.success(emptyList())
    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> {
        lastStartRequest = request
        return if (failStartTurn) Result.failure(IllegalStateException("rpc error")) else Result.success(TurnId("turn-1"))
    }
    override suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit> = Result.success(Unit)
    override suspend fun interruptTurn(threadId: ThreadId): Result<Unit> = Result.success(Unit)
    override suspend fun respondInput(threadId: ThreadId, requestId: RequestId, responseJson: String): Result<Unit> = Result.success(Unit)
}

private class FakeCredentialVaultPort : CredentialVaultPort {
    private val keys = mutableMapOf<AccountId, String>()
    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) { keys[accountId] = apiKey }
    override suspend fun getApiKey(accountId: AccountId): String? = keys[accountId]
    override suspend fun deleteApiKey(accountId: AccountId) { keys.remove(accountId) }
    override suspend fun buildTurnEnv(account: Account): Map<String, String> =
        if (account.authKind == AuthKind.OAUTH && account.guestProfilePath != null) {
            mapOf("CLAUDE_CONFIG_DIR" to account.guestProfilePath!!)
        } else {
            emptyMap()
        }
}

private class FakeSessionRepository(
    private val reconcileCount: Int = 0,
) : SessionRepository {
    private val workspaces = mutableMapOf<WorkspaceId, Workspace>()
    private val threads = mutableMapOf<ThreadId, Thread>()
    private val refs = mutableMapOf<Pair<ThreadId, HarnessId>, ProviderSessionRef>()
    private val accounts = mutableListOf<Account>()

    override fun observeWorkspaces(): Flow<List<Workspace>> = emptyFlow()
    override fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>> = emptyFlow()
    override fun observeThread(threadId: ThreadId): Flow<Thread?> = emptyFlow()
    override fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>> = emptyFlow()
    override fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>> = emptyFlow()
    override fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> = emptyFlow()

    override suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace? = workspaces[workspaceId]
    override suspend fun saveWorkspace(workspace: Workspace) { workspaces[workspace.id] = workspace }
    override suspend fun getThread(threadId: ThreadId): Thread? = threads[threadId]
    override suspend fun saveThread(thread: Thread) { threads[thread.id] = thread }
    override suspend fun updateTurnStatus(threadId: ThreadId, status: TurnStatus, updatedAtEpochMs: Long) {
        threads[threadId]?.let { threads[threadId] = it.copy(turnStatus = status, updatedAtEpochMs = updatedAtEpochMs) }
    }
    override suspend fun getProviderSessionRef(threadId: ThreadId, harnessId: HarnessId): ProviderSessionRef? =
        refs[threadId to harnessId]
    override suspend fun saveProviderSessionRef(ref: ProviderSessionRef) {
        refs[ref.threadId to ref.harnessId] = ref
    }
    override suspend fun appendTranscriptItem(item: TranscriptItem) {}
    override suspend fun savePendingInput(input: PendingInput) {}
    override suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus) {}
    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? =
        accounts.firstOrNull { it.harnessId == harnessId && it.isDefault }
    override suspend fun saveAccount(account: Account) { accounts.add(account) }
    override suspend fun reconcileInterruptedOnStartup(): Int = reconcileCount
}
