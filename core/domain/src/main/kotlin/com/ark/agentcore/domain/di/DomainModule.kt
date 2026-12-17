package com.ark.agentcore.domain.di

import com.ark.agentcore.domain.usecase.ReconcileStartupUseCase
import com.ark.agentcore.domain.usecase.StartTurnUseCase
import org.koin.dsl.module

val domainModule = module {
    factory {
        StartTurnUseCase(
            runtimePort = get(),
            bridgePort = get(),
            sessionRepository = get(),
            credentialVault = get(),
        )
    }
    factory {
        ReconcileStartupUseCase(
            runtimePort = get(),
            sessionRepository = get(),
        )
    }
}
