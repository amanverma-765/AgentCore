package com.ark.agentcore.domain.port

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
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
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.model.Worktree
import com.ark.agentcore.domain.model.WorktreeSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.InputStream

interface GuestRuntimePort {
    val runtimeState: StateFlow<RuntimeState>
    val batteryOptimizationRecommended: Flow<Unit>

    suspend fun ensureReady(): Result<BridgeEndpoint>
    suspend fun stop()
    suspend fun runOrphanSweep()
    suspend fun prepareOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): Result<String>
    suspend fun deleteOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): Result<Unit>
    suspend fun stageAttachment(
        threadId: ThreadId,
        fileName: String,
        openStream: () -> InputStream,
    ): Result<String>

    suspend fun deleteThreadAttachments(threadId: ThreadId): Result<Unit>
}

interface AgentBridgePort {
    val events: Flow<BridgeEventEnvelope>

    suspend fun connect(endpoint: BridgeEndpoint): Result<Unit>
    suspend fun disconnect()
    suspend fun health(): Result<Boolean>
    suspend fun listHarnesses(): Result<List<HarnessDescriptor>>
    suspend fun listModels(harnessId: HarnessId): Result<List<String>>
    suspend fun listCommands(harnessId: HarnessId, workingDir: String): Result<HarnessCommandsResult>
    suspend fun installHarness(harnessId: HarnessId): Result<Unit>
    suspend fun startTurn(request: StartTurnRequest): Result<TurnId>
    suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit>
    suspend fun interruptTurn(threadId: ThreadId): Result<Unit>
    suspend fun respondInput(
        threadId: ThreadId,
        requestId: RequestId,
        answers: List<UserInputAnswer>,
    ): Result<Unit>

    suspend fun gitStatus(repoPath: String): Result<GitStatusResult>
    suspend fun gitDiff(repoPath: String, path: String? = null): Result<String>
    suspend fun gitHistory(
        repoPath: String,
        limit: Int = 50,
        cursor: Int? = null,
    ): Result<GitHistoryPage>

    suspend fun worktreeCreate(spec: WorktreeSpec): Result<Worktree>
    suspend fun worktreeDelete(repoPath: String, worktreePath: String): Result<Unit>
    suspend fun worktreeList(repoPath: String): Result<List<Worktree>>

    suspend fun authStart(
        harnessId: HarnessId,
        accountId: AccountId,
        profileDir: String,
    ): Result<AgentLoginStart>

    suspend fun authPoll(loginId: String): Result<AgentLoginPoll>
    suspend fun authSubmitCode(loginId: String, code: String): Result<AgentLoginPoll>
    suspend fun authCancel(loginId: String): Result<Unit>
}

interface SessionRepository {
    fun observeWorkspaces(): Flow<List<Workspace>>
    fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>>
    fun observeThread(threadId: ThreadId): Flow<Thread?>
    fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>>
    fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>>
    fun observeAccounts(harnessId: HarnessId): Flow<List<Account>>

    suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace?
    suspend fun saveWorkspace(workspace: Workspace)
    suspend fun deleteWorkspace(workspaceId: WorkspaceId)
    suspend fun getThread(threadId: ThreadId): Thread?
    suspend fun saveThread(thread: Thread)
    suspend fun deleteThread(threadId: ThreadId)
    suspend fun updateTurnStatus(threadId: ThreadId, status: TurnStatus, updatedAtEpochMs: Long)
    suspend fun getProviderSessionRef(threadId: ThreadId, harnessId: HarnessId): ProviderSessionRef?
    suspend fun saveProviderSessionRef(ref: ProviderSessionRef)
    suspend fun appendTranscriptItem(item: TranscriptItem)
    suspend fun upsertTranscriptItem(item: TranscriptItem)
    suspend fun savePendingInput(input: PendingInput)
    suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus)
    suspend fun getDefaultAccount(harnessId: HarnessId): Account?
    suspend fun saveAccount(account: Account)
    suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId)
    suspend fun deleteAccount(accountId: AccountId)
    suspend fun reconcileInterruptedOnStartup(): Int
}

interface CredentialVaultPort {
    suspend fun storeApiKey(accountId: AccountId, apiKey: String)
    suspend fun getApiKey(accountId: AccountId): String?
    suspend fun deleteApiKey(accountId: AccountId)
    suspend fun resolveTurnEnv(
        account: Account,
        prepareOAuthDir: suspend (HarnessId, AccountId) -> Result<String>,
    ): Result<Map<String, String>>
}
