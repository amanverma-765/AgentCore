package com.ark.agentcore

import android.app.Application
import com.ark.agentcore.data.di.dataModule
import com.ark.agentcore.di.appModule
import com.ark.agentcore.domain.concurrency.ApplicationScope
import com.ark.agentcore.domain.di.domainModule
import com.ark.agentcore.domain.usecase.ReconcileStartupUseCase
import com.ark.agentcore.enginerpc.di.engineRpcModule
import com.ark.agentcore.mvi.di.mviModule
import com.ark.agentcore.proot.di.prootModule
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class AgentCoreApp : Application() {

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@AgentCoreApp)
            modules(
                appModule,
                domainModule,
                mviModule,
                engineRpcModule,
                prootModule,
                dataModule,
            )
        }

        val appScope: ApplicationScope = get()
        val reconcileStartup: ReconcileStartupUseCase = get()
        appScope.launch {
            reconcileStartup()
        }
    }
}
