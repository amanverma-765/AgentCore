package com.ark.agentcore.di

import com.ark.agentcore.domain.concurrency.ApplicationScope
import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.proot.ProotRuntimeConfig
import com.ark.proot.RootfsSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.dsl.module

private class DefaultDispatcherProvider : DispatcherProvider {
    override val io: CoroutineDispatcher = Dispatchers.IO
    override val default: CoroutineDispatcher = Dispatchers.Default
    override val main: CoroutineDispatcher = Dispatchers.Main
}

val appModule = module {
    single<DispatcherProvider> { DefaultDispatcherProvider() }
    single { ApplicationScope(CoroutineScope(SupervisorJob() + get<DispatcherProvider>().default)) }
    single {
        ProotRuntimeConfig(
            rootfsSource = RootfsSource.PerAbi(
                mapOf(
                    "arm64-v8a" to RootfsSource.Remote(
                        "https://github.com/amanverma-765/AgentCore/releases/latest/download/manifest-arm64-v8a.json",
                    ),
                    "x86_64" to RootfsSource.Remote(
                        "https://github.com/amanverma-765/AgentCore/releases/latest/download/manifest-x86_64.json",
                    ),
                ),
            ),
        )
    }
}
