package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.concurrency.ApplicationScope
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.usecase.StartTurnUseCase
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns live per-ThreadId SessionStore instances on ApplicationScope so switching threads
 * never cancels active turns.
 */
class SessionCoordinator(
    private val appScope: ApplicationScope,
    private val startTurn: StartTurnUseCase,
    private val bridgePort: AgentBridgePort,
    private val sessionRepository: SessionRepository,
) {
    private val stores = ConcurrentHashMap<ThreadId, SessionStore>()

    fun storeFor(threadId: ThreadId): SessionStore =
        stores.getOrPut(threadId) {
            OrbitSessionStore(
                scope = appScope,
                threadId = threadId,
                startTurn = startTurn,
                bridgePort = bridgePort,
                sessionRepository = sessionRepository,
            )
        }
}
