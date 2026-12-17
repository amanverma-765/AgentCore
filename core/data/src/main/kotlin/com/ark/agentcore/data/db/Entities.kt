package com.ark.agentcore.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "workspaces")
internal data class WorkspaceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val guestPath: String,
    val gitRemote: String?,
    val systemInstructions: String?,
    val mcpServersJson: String,
    val createdAtEpochMs: Long,
)

@Entity(
    tableName = "threads",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("workspaceId")],
)
internal data class ThreadEntity(
    @PrimaryKey val id: String,
    val workspaceId: String,
    val title: String,
    val activeHarnessId: String,
    val activeModel: String,
    val turnStatus: String,
    val executionConfigJson: String,
    val systemInstructions: String?,
    val mcpServersJson: String?,
    val worktreeJson: String?,
    val updatedAtEpochMs: Long,
)

@Entity(
    tableName = "provider_session_refs",
    primaryKeys = ["threadId", "harnessId"],
    foreignKeys = [
        ForeignKey(
            entity = ThreadEntity::class,
            parentColumns = ["id"],
            childColumns = ["threadId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
internal data class ProviderSessionRefEntity(
    val threadId: String,
    val harnessId: String,
    val providerSessionId: String,
)

@Entity(
    tableName = "transcript_items",
    foreignKeys = [
        ForeignKey(
            entity = ThreadEntity::class,
            parentColumns = ["id"],
            childColumns = ["threadId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("threadId", "seq")],
)
internal data class TranscriptItemEntity(
    @PrimaryKey val id: String,
    val threadId: String,
    val seq: Long,
    val contentJson: String,
    val providerMetaJson: String?,
    val createdAtEpochMs: Long,
)

@Entity(
    tableName = "pending_inputs",
    foreignKeys = [
        ForeignKey(
            entity = ThreadEntity::class,
            parentColumns = ["id"],
            childColumns = ["threadId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("threadId"), Index(value = ["requestId"], unique = true)],
)
internal data class PendingInputEntity(
    @PrimaryKey val id: String,
    val threadId: String,
    val requestId: String,
    val questionsJson: String,
    val status: String,
)

@Entity(
    tableName = "accounts",
    indices = [Index("harnessId")],
)
internal data class AccountEntity(
    @PrimaryKey val id: String,
    val harnessId: String,
    val authKind: String,
    val label: String,
    val guestProfilePath: String?,
    val isDefault: Boolean,
)
