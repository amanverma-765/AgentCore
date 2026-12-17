package com.ark.agentcore.mvi.runtime

import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.port.GuestRuntimePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container

data class RuntimeMviState(
    val runtimeState: RuntimeState = RuntimeState.Uninitialized,
)

sealed interface RuntimeSideEffect {
    data object BatteryOptimizationRecommended : RuntimeSideEffect
    data class ProvisioningFailed(val message: String) : RuntimeSideEffect
}

interface RuntimeStore : ContainerHost<RuntimeMviState, RuntimeSideEffect> {
    fun ensureReady(): Job
    fun stop(): Job
}

internal class OrbitRuntimeStore(
    scope: CoroutineScope,
    private val runtimePort: GuestRuntimePort,
) : RuntimeStore {

    override val container: Container<RuntimeMviState, RuntimeSideEffect> =
        scope.container(RuntimeMviState(runtimePort.runtimeState.value))

    init {
        scope.launch {
            runtimePort.runtimeState.collect { rt ->
                intent { reduce { state.copy(runtimeState = rt) } }
            }
        }
        scope.launch {
            runtimePort.batteryOptimizationRecommended.collect {
                intent { postSideEffect(RuntimeSideEffect.BatteryOptimizationRecommended) }
            }
        }
    }

    override fun ensureReady() = intent {
        runtimePort.ensureReady().onFailure { err ->
            postSideEffect(RuntimeSideEffect.ProvisioningFailed(err.message ?: "Runtime failed"))
        }
    }

    override fun stop() = intent {
        runtimePort.stop()
    }
}
