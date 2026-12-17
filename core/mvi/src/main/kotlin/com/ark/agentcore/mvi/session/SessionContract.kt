package com.ark.agentcore.mvi.session

import com.ark.agentcore.domain.model.PendingInput
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TranscriptItem
import com.ark.agentcore.domain.model.TurnOverrides
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.UsageWindow
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.port.SessionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container

data class SessionMviState(
    val threadId: ThreadId,
    val turnStatus: TurnStatus = TurnStatus.IDLE,
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
    val planUsage: List<UsageWindow> = emptyList(),
    val transcript: List<TranscriptItem> = emptyList(),
    val pendingInputs: List<PendingInput> = emptyList(),
)

sealed interface SessionSideEffect {
    data class Error(val message: String) : SessionSideEffect
}

interface SessionStore : ContainerHost<SessionMviState, SessionSideEffect> {
    fun sendMessage(
        prompt: String,
        attachments: List<String> = emptyList(),
        overrides: TurnOverrides? = null,
    ): Job

    fun steer(message: String): Job
    fun interrupt(): Job
    fun respondInput(requestId: RequestId, answers: List<UserInputAnswer>): Job
}

internal class OrbitSessionStore(
    scope: CoroutineScope,
    private val threadId: ThreadId,
    private val coordinator: SessionCoordinator,
    private val sessionRepository: SessionRepository,
) : SessionStore {

    override val container: Container<SessionMviState, SessionSideEffect> =
        scope.container(SessionMviState(threadId = threadId))

    init {
        scope.launch {
            sessionRepository.observeTranscript(threadId).collect { items ->
                intent { reduce { state.copy(transcript = items) } }
            }
        }
        scope.launch {
            sessionRepository.observePendingInputs(threadId).collect { pending ->
                intent { reduce { state.copy(pendingInputs = pending) } }
            }
        }
        scope.launch {
            sessionRepository.observeThread(threadId).collect { thread ->
                if (thread != null) {
                    intent { reduce { state.copy(turnStatus = thread.turnStatus) } }
                }
            }
        }
        scope.launch {
            coordinator.observeLiveState(threadId).collect { live ->
                intent {
                    reduce {
                        state.copy(
                            streamingText = live.streamingText,
                            streamingReasoning = live.streamingReasoning,
                            contextTokens = live.contextTokens,
                            contextWindow = live.contextWindow,
                            planUsage = live.planUsage,
                        )
                    }
                }
            }
        }
        scope.launch {
            coordinator.errors
                .filter { it.first == threadId }
                .collect { (_, message) ->
                    intent { postSideEffect(SessionSideEffect.Error(message)) }
                }
        }
    }

    override fun sendMessage(
        prompt: String,
        attachments: List<String>,
        overrides: TurnOverrides?,
    ) = intent {
        coordinator.sendMessage(threadId, prompt, attachments, overrides)
    }

    override fun steer(message: String) = intent {
        coordinator.steer(threadId, message)
    }

    override fun interrupt() = intent {
        coordinator.interrupt(threadId)
    }

    override fun respondInput(requestId: RequestId, answers: List<UserInputAnswer>) = intent {
        coordinator.respondInput(threadId, requestId, answers)
    }
}
