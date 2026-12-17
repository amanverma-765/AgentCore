package com.ark.agentcore.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface WorkspaceDao {
    @Query("SELECT * FROM workspaces ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<WorkspaceEntity>>

    @Query("SELECT * FROM workspaces WHERE id = :id")
    suspend fun getById(id: String): WorkspaceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WorkspaceEntity)

    @Query("DELETE FROM workspaces WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
internal interface ThreadDao {
    @Query("SELECT * FROM threads WHERE workspaceId = :workspaceId ORDER BY updatedAtEpochMs DESC")
    fun observeByWorkspace(workspaceId: String): Flow<List<ThreadEntity>>

    @Query("SELECT * FROM threads WHERE id = :id")
    fun observeById(id: String): Flow<ThreadEntity?>

    @Query("SELECT * FROM threads WHERE id = :id")
    suspend fun getById(id: String): ThreadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ThreadEntity)

    @Query("UPDATE threads SET turnStatus = :status, updatedAtEpochMs = :updatedAtEpochMs WHERE id = :id")
    suspend fun updateTurnStatus(id: String, status: String, updatedAtEpochMs: Long)

    @Query("UPDATE threads SET turnStatus = 'INTERRUPTED' WHERE turnStatus = 'RUNNING'")
    suspend fun markRunningAsInterrupted(): Int

    @Query("DELETE FROM threads WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
internal interface ProviderSessionRefDao {
    @Query("SELECT * FROM provider_session_refs WHERE threadId = :threadId AND harnessId = :harnessId")
    suspend fun get(threadId: String, harnessId: String): ProviderSessionRefEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProviderSessionRefEntity)
}

@Dao
internal interface TranscriptDao {
    @Query("SELECT * FROM transcript_items WHERE threadId = :threadId ORDER BY seq ASC")
    fun observeByThread(threadId: String): Flow<List<TranscriptItemEntity>>

    @Query("SELECT MAX(seq) FROM transcript_items WHERE threadId = :threadId")
    suspend fun maxSeq(threadId: String): Long?

    @Query("SELECT * FROM transcript_items WHERE id = :id")
    suspend fun getById(id: String): TranscriptItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TranscriptItemEntity)
}

@Dao
internal interface PendingInputDao {
    @Query("SELECT * FROM pending_inputs WHERE threadId = :threadId AND status = 'PENDING'")
    fun observePendingByThread(threadId: String): Flow<List<PendingInputEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PendingInputEntity)

    @Query("UPDATE pending_inputs SET status = :status WHERE requestId = :requestId")
    suspend fun updateStatus(requestId: String, status: String)

    @Query("UPDATE pending_inputs SET status = 'EXPIRED' WHERE status = 'PENDING'")
    suspend fun expireAllPending(): Int
}

@Dao
internal interface AccountDao {
    @Query("SELECT * FROM accounts WHERE harnessId = :harnessId")
    fun observeByHarness(harnessId: String): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts WHERE harnessId = :harnessId AND isDefault = 1 LIMIT 1")
    suspend fun getDefault(harnessId: String): AccountEntity?

    @Query("UPDATE accounts SET isDefault = 0 WHERE harnessId = :harnessId")
    suspend fun clearDefault(harnessId: String)

    @Query("UPDATE accounts SET isDefault = 1 WHERE id = :id AND harnessId = :harnessId")
    suspend fun setDefault(harnessId: String, id: String)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AccountEntity)
}
