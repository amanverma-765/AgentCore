package com.ark.agentcore.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        WorkspaceEntity::class,
        ThreadEntity::class,
        ProviderSessionRefEntity::class,
        TranscriptItemEntity::class,
        PendingInputEntity::class,
        AccountEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
internal abstract class AgentCoreDatabase : RoomDatabase() {
    abstract fun workspaceDao(): WorkspaceDao
    abstract fun threadDao(): ThreadDao
    abstract fun providerSessionRefDao(): ProviderSessionRefDao
    abstract fun transcriptDao(): TranscriptDao
    abstract fun pendingInputDao(): PendingInputDao
    abstract fun accountDao(): AccountDao
}
