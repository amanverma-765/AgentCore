package com.ark.agentcore.data.repo

import androidx.room.withTransaction
import com.ark.agentcore.data.db.AccountEntity
import com.ark.agentcore.data.db.AgentCoreDatabase
import com.ark.agentcore.data.db.PendingInputEntity
import com.ark.agentcore.data.db.ProviderSessionRefEntity
import com.ark.agentcore.data.db.ThreadEntity
import com.ark.agentcore.data.db.TranscriptItemEntity
import com.ark.agentcore.data.db.WorkspaceEntity
import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.ExecutionConfig
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.McpServerConfig
import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.PendingInputStatus
import com.ark.agentcore.domain.model.ProviderSessionRef
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.Thread
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TranscriptContent
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UserInputQuestion
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.model.Worktree
import com.ark.agentcore.domain.port.SessionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal class RoomSessionRepository(
    private val db: AgentCoreDatabase,
) : SessionRepository {

    override fun observeWorkspaces(): Flow<List<Workspace>> =
        db.workspaceDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    override fun observeThreads(workspaceId: WorkspaceId): Flow<List<Thread>> =
        db.threadDao().observeByWorkspace(workspaceId.value).map { rows -> rows.map { it.toDomain() } }

    override fun observeThread(threadId: ThreadId): Flow<Thread?> =
        db.threadDao().observeById(threadId.value).map { it?.toDomain() }

    override fun observeTranscript(threadId: ThreadId): Flow<List<TranscriptItem>> =
        db.transcriptDao().observeByThread(threadId.value).map { rows -> rows.map { it.toDomain() } }

    override fun observePendingInputs(threadId: ThreadId): Flow<List<PendingInput>> =
        db.pendingInputDao().observePendingByThread(threadId.value).map { rows -> rows.map { it.toDomain() } }

    override fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> =
        db.accountDao().observeByHarness(harnessId.value).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getWorkspace(workspaceId: WorkspaceId): Workspace? =
        db.workspaceDao().getById(workspaceId.value)?.toDomain()

    override suspend fun saveWorkspace(workspace: Workspace) {
        db.workspaceDao().upsert(workspace.toEntity())
    }

    override suspend fun deleteWorkspace(workspaceId: WorkspaceId) {
        db.workspaceDao().deleteById(workspaceId.value)
    }

    override suspend fun getThread(threadId: ThreadId): Thread? =
        db.threadDao().getById(threadId.value)?.toDomain()

    override suspend fun saveThread(thread: Thread) {
        db.threadDao().upsert(thread.toEntity())
    }

    override suspend fun deleteThread(threadId: ThreadId) {
        db.threadDao().deleteById(threadId.value)
    }

    override suspend fun updateTurnStatus(
        threadId: ThreadId,
        status: TurnStatus,
        updatedAtEpochMs: Long,
    ) {
        db.threadDao().updateTurnStatus(threadId.value, status.name, updatedAtEpochMs)
    }

    override suspend fun getProviderSessionRef(threadId: ThreadId, harnessId: HarnessId): ProviderSessionRef? =
        db.providerSessionRefDao().get(threadId.value, harnessId.value)?.toDomain()

    override suspend fun saveProviderSessionRef(ref: ProviderSessionRef) {
        db.providerSessionRefDao().upsert(ref.toEntity())
    }

    override suspend fun appendTranscriptItem(item: TranscriptItem) {
        db.withTransaction {
            val nextSeq = (db.transcriptDao().maxSeq(item.threadId.value) ?: 0L) + 1L
            db.transcriptDao().upsert(item.copy(seq = nextSeq).toEntity())
        }
    }

    override suspend fun upsertTranscriptItem(item: TranscriptItem) {
        db.withTransaction {
            val existing = db.transcriptDao().getById(item.id)
            val seq = existing?.seq ?: ((db.transcriptDao().maxSeq(item.threadId.value) ?: 0L) + 1L)
            db.transcriptDao().upsert(item.copy(seq = seq).toEntity())
        }
    }

    override suspend fun upsertToolCall(
        threadId: ThreadId,
        callId: String,
        createdAtEpochMs: Long,
        providerMetaJson: String?,
        transform: (TranscriptContent.ToolCall?) -> TranscriptContent.ToolCall,
    ) {
        db.withTransaction {
            val existingEntity = db.transcriptDao().getById(callId)
            val existingCall = existingEntity?.toDomain()?.content as? TranscriptContent.ToolCall
            val merged = transform(existingCall)
            val seq = existingEntity?.seq ?: ((db.transcriptDao().maxSeq(threadId.value) ?: 0L) + 1L)
            db.transcriptDao().upsert(
                TranscriptItem(
                    id = callId,
                    threadId = threadId,
                    seq = seq,
                    content = merged,
                    providerMetaJson = providerMetaJson ?: existingEntity?.providerMetaJson,
                    createdAtEpochMs = existingEntity?.createdAtEpochMs ?: createdAtEpochMs,
                ).toEntity(),
            )
        }
    }

    override suspend fun savePendingInput(input: PendingInput) {
        db.pendingInputDao().upsert(input.toEntity())
    }

    override suspend fun updatePendingInputStatus(requestId: RequestId, status: PendingInputStatus) {
        db.pendingInputDao().updateStatus(requestId.value, status.name)
    }

    override suspend fun getDefaultAccount(harnessId: HarnessId): Account? =
        db.accountDao().getDefault(harnessId.value)?.toDomain()

    override suspend fun saveAccount(account: Account) {
        db.withTransaction {
            if (account.isDefault) {
                db.accountDao().clearDefault(account.harnessId.value)
            }
            db.accountDao().upsert(account.toEntity())
        }
    }

    override suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) {
        db.withTransaction {
            db.accountDao().clearDefault(harnessId.value)
            db.accountDao().setDefault(harnessId.value, accountId.value)
        }
    }

    override suspend fun deleteAccount(accountId: AccountId) {
        db.accountDao().deleteById(accountId.value)
    }

    override suspend fun reconcileInterruptedOnStartup(): Int =
        db.withTransaction {
            val interrupted = db.threadDao().markRunningAsInterrupted()
            db.pendingInputDao().expireAllPending()
            interrupted
        }
}

private val roomJson = Json { ignoreUnknownKeys = true }
private val mcpListSerializer = ListSerializer(McpServerConfig.serializer())
private val questionsListSerializer = ListSerializer(UserInputQuestion.serializer())

private fun WorkspaceEntity.toDomain() = Workspace(
    id = WorkspaceId(id),
    name = name,
    guestPath = guestPath,
    gitRemote = gitRemote,
    systemInstructions = systemInstructions,
    mcpServers = roomJson.decodeFromString(mcpListSerializer, mcpServersJson),
    createdAtEpochMs = createdAtEpochMs,
)

private fun Workspace.toEntity() = WorkspaceEntity(
    id = id.value,
    name = name,
    guestPath = guestPath,
    gitRemote = gitRemote,
    systemInstructions = systemInstructions,
    mcpServersJson = roomJson.encodeToString(mcpListSerializer, mcpServers),
    createdAtEpochMs = createdAtEpochMs,
)

private fun ThreadEntity.toDomain() = Thread(
    id = ThreadId(id),
    workspaceId = WorkspaceId(workspaceId),
    title = title,
    activeHarnessId = HarnessId(activeHarnessId),
    activeModel = activeModel,
    turnStatus = TurnStatus.valueOf(turnStatus),
    executionConfig = roomJson.decodeFromString(ExecutionConfig.serializer(), executionConfigJson),
    systemInstructions = systemInstructions,
    mcpServers = mcpServersJson?.let { roomJson.decodeFromString(mcpListSerializer, it) },
    worktree = worktreeJson?.let { roomJson.decodeFromString(Worktree.serializer(), it) },
    updatedAtEpochMs = updatedAtEpochMs,
)

private fun Thread.toEntity() = ThreadEntity(
    id = id.value,
    workspaceId = workspaceId.value,
    title = title,
    activeHarnessId = activeHarnessId.value,
    activeModel = activeModel,
    turnStatus = turnStatus.name,
    executionConfigJson = roomJson.encodeToString(ExecutionConfig.serializer(), executionConfig),
    systemInstructions = systemInstructions,
    mcpServersJson = mcpServers?.let { roomJson.encodeToString(mcpListSerializer, it) },
    worktreeJson = worktree?.let { roomJson.encodeToString(Worktree.serializer(), it) },
    updatedAtEpochMs = updatedAtEpochMs,
)

private fun ProviderSessionRefEntity.toDomain() = ProviderSessionRef(
    threadId = ThreadId(threadId),
    harnessId = HarnessId(harnessId),
    providerSessionId = providerSessionId,
)

private fun ProviderSessionRef.toEntity() = ProviderSessionRefEntity(
    threadId = threadId.value,
    harnessId = harnessId.value,
    providerSessionId = providerSessionId,
)

private fun TranscriptItemEntity.toDomain() = TranscriptItem(
    id = id,
    threadId = ThreadId(threadId),
    seq = seq,
    content = roomJson.decodeFromString(TranscriptContent.serializer(), contentJson),
    providerMetaJson = providerMetaJson,
    createdAtEpochMs = createdAtEpochMs,
)

private fun TranscriptItem.toEntity() = TranscriptItemEntity(
    id = id,
    threadId = threadId.value,
    seq = seq,
    contentJson = roomJson.encodeToString(TranscriptContent.serializer(), content),
    providerMetaJson = providerMetaJson,
    createdAtEpochMs = createdAtEpochMs,
)

private fun PendingInputEntity.toDomain() = PendingInput(
    id = id,
    threadId = ThreadId(threadId),
    requestId = RequestId(requestId),
    questions = roomJson.decodeFromString(questionsListSerializer, questionsJson),
    status = PendingInputStatus.valueOf(status),
)

private fun PendingInput.toEntity() = PendingInputEntity(
    id = id,
    threadId = threadId.value,
    requestId = requestId.value,
    questionsJson = roomJson.encodeToString(questionsListSerializer, questions),
    status = status.name,
)

private fun AccountEntity.toDomain() = Account(
    id = AccountId(id),
    harnessId = HarnessId(harnessId),
    authKind = AuthKind.valueOf(authKind),
    label = label,
    guestProfilePath = guestProfilePath,
    isDefault = isDefault,
)

private fun Account.toEntity() = AccountEntity(
    id = id.value,
    harnessId = harnessId.value,
    authKind = authKind.name,
    label = label,
    guestProfilePath = guestProfilePath,
    isDefault = isDefault,
)
