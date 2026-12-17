package com.ark.agentcore

import android.app.Application
import com.ark.agentcore.data.di.dataModule
import com.ark.agentcore.di.appModule
import com.ark.agentcore.enginerpc.engineRpcModule
import com.ark.agentcore.mvi.session.SessionCoordinator
import com.ark.agentcore.mvi.session.mviModule
import com.ark.agentcore.proot.prootModule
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
                mviModule,
                engineRpcModule,
                prootModule,
                dataModule,
            )
        }

        get<SessionCoordinator>().launchStartupReconciliation()
    }
}
