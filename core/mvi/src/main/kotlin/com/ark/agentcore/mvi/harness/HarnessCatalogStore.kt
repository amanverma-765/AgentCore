package com.ark.agentcore.mvi.harness

import com.ark.agentcore.domain.model.HarnessCommandsResult
import com.ark.agentcore.domain.model.HarnessDescriptor
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container

data class HarnessCatalogMviState(
    val harnesses: List<HarnessDescriptor> = emptyList(),
    val modelsByHarness: Map<HarnessId, List<String>> = emptyMap(),
    val commandsByHarness: Map<HarnessId, HarnessCommandsResult> = emptyMap(),
    val isRefreshing: Boolean = false,
    val installingHarnessId: HarnessId? = null,
)

sealed interface HarnessCatalogSideEffect {
    data class Error(val message: String) : HarnessCatalogSideEffect
}

interface HarnessCatalogStore : ContainerHost<HarnessCatalogMviState, HarnessCatalogSideEffect> {
    fun refresh(): Job
    fun loadModels(harnessId: HarnessId): Job
    fun loadWorkspaceCommands(harnessId: HarnessId, workingDir: String): Job
    fun installHarness(harnessId: HarnessId): Job
}

internal class OrbitHarnessCatalogStore(
    scope: CoroutineScope,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
) : HarnessCatalogStore {

    override val container: Container<HarnessCatalogMviState, HarnessCatalogSideEffect> =
        scope.container(HarnessCatalogMviState())

    override fun refresh() = intent {
        reduce { state.copy(isRefreshing = true) }
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.listHarnesses().getOrThrow()
        }.onSuccess { list ->
            reduce { state.copy(harnesses = list, isRefreshing = false) }
        }.onFailure { err ->
            reduce { state.copy(isRefreshing = false) }
            postSideEffect(HarnessCatalogSideEffect.Error(err.message ?: "Failed to load harnesses"))
        }
    }

    override fun loadModels(harnessId: HarnessId) = intent {
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.listModels(harnessId).getOrThrow()
        }.onSuccess { models ->
            reduce { state.copy(modelsByHarness = state.modelsByHarness + (harnessId to models)) }
        }.onFailure { err ->
            postSideEffect(HarnessCatalogSideEffect.Error(err.message ?: "Failed to load models"))
        }
    }

    override fun loadWorkspaceCommands(harnessId: HarnessId, workingDir: String) = intent {
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.listCommands(harnessId, workingDir).getOrThrow()
        }.onSuccess { cmds ->
            reduce { state.copy(commandsByHarness = state.commandsByHarness + (harnessId to cmds)) }
        }.onFailure { err ->
            postSideEffect(HarnessCatalogSideEffect.Error(err.message ?: "Failed to load commands"))
        }
    }

    override fun installHarness(harnessId: HarnessId) = intent {
        reduce { state.copy(installingHarnessId = harnessId) }
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.installHarness(harnessId).getOrThrow()
            bridgePort.listHarnesses().getOrThrow()
        }.onSuccess { updated ->
            reduce { state.copy(harnesses = updated, installingHarnessId = null) }
        }.onFailure { err ->
            reduce { state.copy(installingHarnessId = null) }
            postSideEffect(HarnessCatalogSideEffect.Error(err.message ?: "Install failed"))
        }
    }
}
