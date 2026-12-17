package com.ark.agentcore.proot.di

import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.proot.ProotGuestRuntime
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val prootModule = module {
    single<GuestRuntimePort> {
        ProotGuestRuntime(
            context = androidContext(),
            runtimeConfig = get(),
            dispatchers = get(),
        )
    }
}
