package com.ark.agentcore.data.di

import androidx.room.Room
import com.ark.agentcore.data.db.AgentCoreDatabase
import com.ark.agentcore.data.repo.RoomSessionRepository
import com.ark.agentcore.data.vault.TinkCredentialVault
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.SessionRepository
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val dataModule = module {
    single {
        Room.databaseBuilder(
            androidContext(),
            AgentCoreDatabase::class.java,
            "agentcore.db",
        ).fallbackToDestructiveMigration(dropAllTables = true).build()
    }
    single<SessionRepository> { RoomSessionRepository(get()) }
    single<CredentialVaultPort> { TinkCredentialVault(androidContext()) }
}
