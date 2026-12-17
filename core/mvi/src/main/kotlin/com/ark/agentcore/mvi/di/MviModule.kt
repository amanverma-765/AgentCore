package com.ark.agentcore.mvi.di

import com.ark.agentcore.domain.concurrency.ApplicationScope
import com.ark.agentcore.mvi.runtime.OrbitRuntimeStore
import com.ark.agentcore.mvi.runtime.RuntimeStore
import com.ark.agentcore.mvi.session.SessionCoordinator
import org.koin.dsl.module

val mviModule = module {
    single<RuntimeStore> {
        OrbitRuntimeStore(
            scope = get<ApplicationScope>(),
            runtimePort = get(),
        )
    }
    single {
        SessionCoordinator(
            appScope = get(),
            startTurn = get(),
            bridgePort = get(),
            sessionRepository = get(),
        )
    }
}
