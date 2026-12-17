package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
    private val stores = ConcurrentHashMap<ThreadId, SessionStore>()
    private val startupReady = CompletableDeferred<Unit>()
    private val startupLaunched = AtomicBoolean(false)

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
            OrbitSessionStore(
                scope = appScope,
                threadId = threadId,
                runtimePort = runtimePort,
                bridgePort = bridgePort,
                sessionRepository = sessionRepository,
                credentialVault = credentialVault,
                awaitStartup = { if (startupLaunched.get()) startupReady.await() },
                clockMs = clockMs,
            )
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
}
