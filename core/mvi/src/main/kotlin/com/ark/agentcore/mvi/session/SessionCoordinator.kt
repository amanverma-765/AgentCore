package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.mvi.account.AccountStore
import com.ark.agentcore.mvi.account.OrbitAccountStore
import com.ark.agentcore.mvi.git.OrbitWorkspaceGitStore
import com.ark.agentcore.mvi.git.WorkspaceGitStore
import com.ark.agentcore.mvi.harness.HarnessCatalogStore
import com.ark.agentcore.mvi.harness.OrbitHarnessCatalogStore
import com.ark.agentcore.mvi.workspace.OrbitWorkspaceStore
import com.ark.agentcore.mvi.workspace.WorkspaceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns live per-ThreadId SessionStore instances on the application CoroutineScope so switching
 * threads never cancels active turns, and gates turn starts on startup reconciliation.
 */
class SessionCoordinator(
    private val appScope: CoroutineScope,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVaultPort,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class StoreEntry(
        val scope: CoroutineScope,
        val store: SessionStore,
    )

    private val stores = ConcurrentHashMap<ThreadId, StoreEntry>()
    private val startupReady = CompletableDeferred<Unit>()
    private val startupLaunched = AtomicBoolean(false)

    val runtimeState: StateFlow<RuntimeState> = runtimePort.runtimeState
    val batteryOptimizationRecommended: Flow<Unit> = runtimePort.batteryOptimizationRecommended

    fun launchStartupReconciliation() {
        if (startupLaunched.compareAndSet(false, true)) {
            appScope.launch {
                try {
                    reconcileStartup()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // startupReady is still completed in reconcileStartup()'s finally block.
                }
            }
        }
    }

    suspend fun reconcileStartup(): Int = try {
        runtimePort.runOrphanSweep()
        sessionRepository.reconcileInterruptedOnStartup()
    } finally {
        startupReady.complete(Unit)
    }

    fun storeFor(threadId: ThreadId): SessionStore =
        stores.getOrPut(threadId) {
            val childScope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]))
            StoreEntry(
                scope = childScope,
                store = OrbitSessionStore(
                    scope = childScope,
                    threadId = threadId,
                    runtimePort = runtimePort,
                    bridgePort = bridgePort,
                    sessionRepository = sessionRepository,
                    credentialVault = credentialVault,
                    awaitStartup = { if (startupLaunched.get()) startupReady.await() },
                    clockMs = clockMs,
                ),
            )
        }.store

    fun evict(threadId: ThreadId) {
        stores.remove(threadId)?.scope?.cancel()
    }
}

val mviModule = module {
    single {
        SessionCoordinator(
            appScope = get(named("app")),
            runtimePort = get(),
            bridgePort = get(),
            sessionRepository = get(),
            credentialVault = get(),
        )
    }
    single<WorkspaceStore> {
        OrbitWorkspaceStore(
            scope = get(named("app")),
            sessionRepository = get(),
            runtimePort = get(),
            bridgePort = get(),
            sessionCoordinator = get(),
        )
    }
    single<AccountStore> {
        OrbitAccountStore(
            scope = get(named("app")),
            sessionRepository = get(),
            credentialVault = get(),
            runtimePort = get(),
            bridgePort = get(),
        )
    }
    single<HarnessCatalogStore> {
        OrbitHarnessCatalogStore(
            scope = get(named("app")),
            runtimePort = get(),
            bridgePort = get(),
        )
    }
    single<WorkspaceGitStore> {
        OrbitWorkspaceGitStore(
            scope = get(named("app")),
            runtimePort = get(),
            bridgePort = get(),
        )
    }
}
