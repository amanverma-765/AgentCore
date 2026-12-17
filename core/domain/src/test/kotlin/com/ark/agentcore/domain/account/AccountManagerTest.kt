package com.ark.agentcore.domain.account

import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentLoginMode
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
import com.ark.agentcore.domain.model.AgentLoginStatus
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.Thread
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TranscriptContent
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.port.ApiKeyStore
import com.ark.agentcore.domain.port.AuthBridgePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.storage.GuestWorkspaceFiles
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatchers = object : DispatcherProvider {
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    @Test
    fun `maps oauth and api key env vars per canonical harness`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val rootfs = tempFolder.newFolder("rootfs")
        val apiKeys = InMemoryApiKeyStore()
        val manager = AccountManager(
            scope = scope,
            sessionRepository = StubSessionRepo(),
            apiKeyStore = apiKeys,
            guestFiles = GuestWorkspaceFiles(rootfsDir = { rootfs }, dispatchers = testDispatchers),
            authBridge = StubAuthBridge(),
        )

        try {
            val claudeOauth = Account(
                id = AccountId("a1"),
                harnessId = HarnessId.CLAUDE_CODE,
                authKind = AuthKind.OAUTH,
                label = "work",
            )
            assertEquals(
                mapOf("CLAUDE_CONFIG_DIR" to "/var/lib/agentcore/accounts/claude-code/a1"),
                manager.resolveTurnEnvFor(claudeOauth).getOrThrow(),
            )

            apiKeys.storeApiKey(AccountId("a2"), "sk-123")
            val codexKey = Account(
                id = AccountId("a2"),
                harnessId = HarnessId.CODEX,
                authKind = AuthKind.API_KEY,
                label = "personal",
            )
            assertEquals(
                mapOf("OPENAI_API_KEY" to "sk-123"),
                manager.resolveTurnEnvFor(codexKey).getOrThrow(),
            )

            apiKeys.storeApiKey(AccountId("a3"), "sk-op")
            val opencodeKey = Account(
                id = AccountId("a3"),
                harnessId = HarnessId.OPENCODE,
                authKind = AuthKind.API_KEY,
                label = "fallback",
            )
            assertEquals(
                mapOf("AGENTCORE_API_KEY" to "sk-op"),
                manager.resolveTurnEnvFor(opencodeKey).getOrThrow(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `propagates oauth directory creation failure as Result failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val manager = AccountManager(
            scope = scope,
            sessionRepository = StubSessionRepo(),
            apiKeyStore = InMemoryApiKeyStore(),
            guestFiles = GuestWorkspaceFiles(
                rootfsDir = { throw IllegalStateException("rootfs unavailable") },
                dispatchers = testDispatchers,
            ),
            authBridge = StubAuthBridge(),
        )

        try {
            val acc = Account(
                id = AccountId("a4"),
                harnessId = HarnessId.CLAUDE_CODE,
                authKind = AuthKind.OAUTH,
                label = "broken",
            )
            assertTrue(manager.resolveTurnEnvFor(acc).isFailure)
        } finally {
            scope.cancel()
        }
    }
}

private class InMemoryApiKeyStore : ApiKeyStore {
    private val map = mutableMapOf<AccountId, String>()
    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) {
        map[accountId] = apiKey
    }
    override suspend fun getApiKey(accountId: AccountId): String? = map[accountId]
    override suspend fun deleteApiKey(accountId: AccountId) {
        map.remove(accountId)
    }
}

private class StubAuthBridge : AuthBridgePort {
    override suspend fun authStart(harnessId: HarnessId, accountId: AccountId, profileDir: String) =
        Result.success(AgentLoginStart("l1", "https://example.com", AgentLoginMode.PASTE_CODE))
    override suspend fun authPoll(loginId: String) = Result.success(AgentLoginPoll(AgentLoginStatus.DONE))
    override suspend fun authSubmitCode(loginId: String, code: String) = Result.success(AgentLoginPoll(AgentLoginStatus.DONE))
    override suspend fun authCancel(loginId: String) = Result.success(Unit)
}

private class StubSessionRepo : SessionRepository {
    override fun observeWorkspaces(): Flow<List<Workspace>> = emptyFlow()
    override fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>> = emptyFlow()
    override fun observeThread(threadId: ThreadId): Flow<Thread?> = emptyFlow()
    override fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>> = emptyFlow()
    override fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>> = emptyFlow()
    override fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> = emptyFlow()
    override suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace? = null
    override suspend fun saveWorkspace(workspace: Workspace) {}
    override suspend fun deleteWorkspace(workspaceId: WorkspaceId) {}
    override suspend fun getThread(threadId: ThreadId): Thread? = null
    override suspend fun saveThread(thread: Thread) {}
    override suspend fun deleteThread(threadId: ThreadId) {}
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
    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? = null
    override suspend fun saveAccount(account: Account) {}
    override suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) {}
    override suspend fun deleteAccount(accountId: AccountId) {}
    override suspend fun reconcileInterruptedOnStartup(): Int = 0
}
