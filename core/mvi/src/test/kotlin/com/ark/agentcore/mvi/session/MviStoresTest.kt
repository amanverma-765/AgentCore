package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentLoginMode
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
import com.ark.agentcore.domain.model.AgentLoginStatus
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.BridgeEventEnvelope
import com.ark.agentcore.domain.model.GitFileState
import com.ark.agentcore.domain.model.GitFileStatus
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
import com.ark.agentcore.domain.model.SlashCommand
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
import com.ark.agentcore.domain.port.HarnessCatalogPort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.port.TurnBridgePort
import com.ark.agentcore.domain.port.WorkspaceGitPort
import com.ark.agentcore.domain.storage.GuestWorkspaceFiles
import com.ark.agentcore.mvi.account.AccountSideEffect
import com.ark.agentcore.mvi.account.OrbitAccountStore
import com.ark.agentcore.mvi.git.OrbitWorkspaceGitStore
import com.ark.agentcore.mvi.harness.OrbitHarnessCatalogStore
import com.ark.agentcore.mvi.workspace.OrbitWorkspaceStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MviStoresTest {

    @Test
    fun `WorkspaceStore creates and deletes threads with worktree and attachment cleanup`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rootfs = Files.createTempDirectory("agentcore-mvi-test").toFile()
        val guestFiles = GuestWorkspaceFiles(
            rootfsDir = { rootfs },
            dispatchers = object : DispatcherProvider {
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
            },
        )
        val repo = TestRepo()
        val runtime = TestRuntime()
        val bridge = TestBridge()
        val accountManager = AccountManager(scope, repo, TestApiKeyStore(), guestFiles, bridge)
        val coordinator = SessionCoordinator(scope, runtime, bridge, repo, accountManager, guestFiles, bridge)
        val store = OrbitWorkspaceStore(scope, repo, bridge, coordinator)

        try {
            store.createWorkspace("app", "/root/app").join()
            val ws = store.container.stateFlow.first { it.workspaces.size == 1 }.workspaces.first()

            store.createThread(
                workspaceId = ws.id,
                title = "Feature",
                harnessId = HarnessId.CLAUDE_CODE,
                model = "claude-sonnet-4-5",
                worktreeSpec = WorktreeSpec(repoPath = "/root/app", base = "HEAD", spaceId = "t1"),
            ).join()

            val th = withTimeout(2_000) {
                store.container.stateFlow.first { it.threads.size == 1 }.threads.first()
            }
            assertEquals("/root/app/.agentcore-worktrees/t1", th.worktree?.path)

            val attachmentDir = File(rootfs, "var/lib/agentcore/attachments/${th.id.value}")
            attachmentDir.mkdirs()
            File(attachmentDir, "test.txt").writeText("hi")

            store.deleteThread(th.id).join()
            assertFalse(attachmentDir.exists())
            assertTrue(bridge.deletedWorktrees.contains("/root/app/.agentcore-worktrees/t1"))
        } finally {
            scope.cancel()
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `AccountStore drives headless OAuth login and emits OpenUrl without terminal`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rootfs = Files.createTempDirectory("agentcore-oauth-test").toFile()
        val guestFiles = GuestWorkspaceFiles(
            rootfsDir = { rootfs },
            dispatchers = object : DispatcherProvider {
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
            },
        )
        val repo = TestRepo()
        val bridge = TestBridge()
        val accountManager = AccountManager(scope, repo, TestApiKeyStore(), guestFiles, bridge, pollIntervalMs = 10L)
        val store = OrbitAccountStore(scope, accountManager)

        try {
            val openUrlDeferred = async {
                store.container.sideEffectFlow.first { it is AccountSideEffect.OpenUrl }
            }
            store.startOAuthLogin(HarnessId.CLAUDE_CODE, "work").join()
            val effect = withTimeout(2_000) { openUrlDeferred.await() } as AccountSideEffect.OpenUrl
            assertEquals("https://claude.ai/oauth/authorize", effect.url)

            store.submitOAuthCode("code-xyz").join()
            val accounts = withTimeout(2_000) {
                repo.observeAccounts(HarnessId.CLAUDE_CODE).first { it.size == 1 }
            }
            assertEquals(AuthKind.OAUTH, accounts.first().authKind)
            assertEquals("work", accounts.first().label)
        } finally {
            scope.cancel()
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `HarnessCatalogStore and WorkspaceGitStore surface harnesses, commands, status, and diffs`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = TestBridge()
        val catalog = OrbitHarnessCatalogStore(scope, bridge)
        val git = OrbitWorkspaceGitStore(scope, bridge)

        try {
            catalog.refresh().join()
            assertEquals(1, catalog.container.stateFlow.value.harnesses.size)
            catalog.loadWorkspaceCommands(HarnessId.CLAUDE_CODE, "/root/app").join()
            assertEquals(
                "review",
                catalog.container.stateFlow.value.commandsByHarness[HarnessId.CLAUDE_CODE]?.commands?.first()?.name,
            )

            git.setRepoPath("/root/app").join()
            assertEquals("main", git.container.stateFlow.value.branch)
            assertEquals(1, git.container.stateFlow.value.files.size)
            git.loadDiff("Main.kt").join()
            assertEquals("+val x = 1", git.container.stateFlow.value.selectedFileDiff)
        } finally {
            scope.cancel()
        }
    }
}

private class TestRuntime : GuestRuntimePort {
    override val runtimeState: StateFlow<RuntimeState> = MutableStateFlow(RuntimeState.Uninitialized)
    override val batteryOptimizationRecommended: Flow<Unit> = emptyFlow()
    override suspend fun ensureReady(): Result<BridgeEndpoint> = Result.success(BridgeEndpoint(port = 4000, bearerToken = "t"))
    override suspend fun stop() {}
    override suspend fun runOrphanSweep() {}
}

private class TestBridge : TurnBridgePort, HarnessCatalogPort, WorkspaceGitPort, AuthBridgePort {
    val deletedWorktrees = mutableListOf<String>()
    private var pollStatus = AgentLoginStatus.PENDING
    override val events: Flow<BridgeEventEnvelope> = emptyFlow()
    override suspend fun health(): Result<Boolean> = Result.success(true)
    override suspend fun listHarnesses(): Result<List<HarnessDescriptor>> =
        Result.success(listOf(HarnessDescriptor(id = HarnessId.CLAUDE_CODE, name = "Claude Code", installed = true)))
    override suspend fun listModels(harnessId: HarnessId): Result<List<String>> = Result.success(listOf("claude-sonnet-4-5"))
    override suspend fun listCommands(harnessId: HarnessId, workingDir: String): Result<HarnessCommandsResult> =
        Result.success(HarnessCommandsResult(commands = listOf(SlashCommand(name = "review"))))
    override suspend fun installHarness(harnessId: HarnessId): Result<Unit> = Result.success(Unit)
    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> = Result.success(TurnId("t-1"))
    override suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit> = Result.success(Unit)
    override suspend fun interruptTurn(threadId: ThreadId): Result<Unit> = Result.success(Unit)
    override suspend fun respondInput(threadId: ThreadId, requestId: RequestId, answers: List<UserInputAnswer>): Result<Unit> =
        Result.success(Unit)
    override suspend fun gitStatus(repoPath: String): Result<GitStatusResult> =
        Result.success(GitStatusResult(branch = "main", files = listOf(GitFileStatus("Main.kt", worktree = GitFileState.MODIFIED))))
    override suspend fun gitDiff(repoPath: String, path: String?): Result<String> = Result.success("+val x = 1")
    override suspend fun gitHistory(repoPath: String, limit: Int, cursor: Int?): Result<GitHistoryPage> =
        Result.success(GitHistoryPage())
    override suspend fun worktreeCreate(spec: WorktreeSpec): Result<Worktree> =
        Result.success(Worktree(spec.repoPath, "${spec.repoPath}/.agentcore-worktrees/${spec.spaceId}", "agentcore/${spec.spaceId}"))
    override suspend fun worktreeDelete(repoPath: String, worktreePath: String): Result<Unit> {
        deletedWorktrees.add(worktreePath)
        return Result.success(Unit)
    }
    override suspend fun worktreeList(repoPath: String): Result<List<Worktree>> = Result.success(emptyList())
    override suspend fun authStart(harnessId: HarnessId, accountId: AccountId, profileDir: String): Result<AgentLoginStart> =
        Result.success(AgentLoginStart("login-1", "https://claude.ai/oauth/authorize", AgentLoginMode.PASTE_CODE))
    override suspend fun authPoll(loginId: String): Result<AgentLoginPoll> =
        Result.success(AgentLoginPoll(status = pollStatus))
    override suspend fun authSubmitCode(loginId: String, code: String): Result<AgentLoginPoll> {
        pollStatus = AgentLoginStatus.DONE
        return Result.success(AgentLoginPoll(status = AgentLoginStatus.DONE))
    }
    override suspend fun authCancel(loginId: String): Result<Unit> = Result.success(Unit)
}

private class TestApiKeyStore : ApiKeyStore {
    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) {}
    override suspend fun getApiKey(accountId: AccountId): String? = null
    override suspend fun deleteApiKey(accountId: AccountId) {}
}

private class TestRepo : SessionRepository {
    private val workspaces = MutableStateFlow<List<Workspace>>(emptyList())
    private val threads = MutableStateFlow<List<Thread>>(emptyList())
    private val accounts = MutableStateFlow<List<Account>>(emptyList())

    override fun observeWorkspaces(): Flow<List<Workspace>> = workspaces
    override fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>> =
        threads.map { list -> list.filter { it.workspaceId == workspaceId } }
    override fun observeThread(threadId: ThreadId): Flow<Thread?> =
        threads.map { list -> list.firstOrNull { it.id == threadId } }
    override fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>> = emptyFlow()
    override fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>> = emptyFlow()
    override fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> =
        accounts.map { list -> list.filter { it.harnessId == harnessId } }
    override suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace? = workspaces.value.firstOrNull { it.id == workspaceId }
    override suspend fun saveWorkspace(workspace: Workspace) {
        workspaces.value = workspaces.value.filterNot { it.id == workspace.id } + workspace
    }
    override suspend fun deleteWorkspace(workspaceId: WorkspaceId) {
        workspaces.value = workspaces.value.filterNot { it.id == workspaceId }
    }
    override suspend fun getThread(threadId: ThreadId): Thread? = threads.value.firstOrNull { it.id == threadId }
    override suspend fun saveThread(thread: Thread) {
        threads.value = threads.value.filterNot { it.id == thread.id } + thread
    }
    override suspend fun deleteThread(threadId: ThreadId) {
        threads.value = threads.value.filterNot { it.id == threadId }
    }
    override suspend fun updateTurnStatus(threadId: ThreadId, status: TurnStatus, updatedAtEpochMs: Long) {}
    override suspend fun getProviderSessionRef(threadId: ThreadId, harnessId: HarnessId): ProviderSessionRef? = null
    override suspend fun saveProviderSessionRef(ref: ProviderSessionRef) {}
    override suspend fun appendTranscriptItem(item: TranscriptItem) {}
    override suspend fun upsertTranscriptItem(item: TranscriptItem) {}
    override suspend fun upsertToolCall(
        threadId: ThreadId,
        callId: String,
        createdAtEpochMs: Long,
        providerMetaJson: String?,
        transform: (TranscriptContent.ToolCall?) -> TranscriptContent.ToolCall,
    ) {}
    override suspend fun savePendingInput(input: PendingInput) {}
    override suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus) {}
    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? =
        accounts.value.firstOrNull { it.harnessId == harnessId && it.isDefault }
    override suspend fun saveAccount(account: Account) {
        accounts.value = accounts.value.filterNot { it.id == account.id } + account
    }
    override suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) {}
    override suspend fun deleteAccount(accountId: AccountId) {
        accounts.value = accounts.value.filterNot { it.id == accountId }
    }
    override suspend fun reconcileInterruptedOnStartup(): Int = 0
}
