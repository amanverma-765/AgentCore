package com.ark.agentcore.domain.usecase

import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository

class StartTurnUseCase(
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVaultPort,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    suspend operator fun invoke(threadId: ThreadId, prompt: String): Result<TurnId> {
        val thread = sessionRepository.getThread(threadId)
            ?: return Result.failure(IllegalArgumentException("Unknown thread: ${threadId.value}"))
        val workspace = sessionRepository.getWorkspace(thread.workspaceId)
            ?: return Result.failure(IllegalArgumentException("Unknown workspace: ${thread.workspaceId.value}"))

        val endpoint = runtimePort.ensureReady().getOrElse { return Result.failure(it) }

        val account = sessionRepository.getDefaultAccount(thread.activeHarnessId)
        val env = buildMap {
            if (account != null) {
                if (account.authKind == AuthKind.OAUTH) {
                    val dir = runtimePort.prepareOAuthProfileDir(account.harnessId, account.id).getOrThrow()
                    putAll(credentialVault.buildTurnEnv(account.copy(guestProfilePath = dir)))
                } else {
                    putAll(credentialVault.buildTurnEnv(account))
                }
            }
        }

        bridgePort.connect(endpoint).getOrElse { return Result.failure(it) }

        val sessionRef = sessionRepository.getProviderSessionRef(threadId, thread.activeHarnessId)
        sessionRepository.updateTurnStatus(threadId, TurnStatus.RUNNING, clockMs())

        val result = bridgePort.startTurn(
            StartTurnRequest(
                threadId = threadId,
                harnessId = thread.activeHarnessId,
                model = thread.activeModel,
                prompt = prompt,
                workingDir = workspace.guestPath,
                providerSessionId = sessionRef?.providerSessionId,
                env = env,
            ),
        )
        if (result.isFailure) {
            sessionRepository.updateTurnStatus(threadId, TurnStatus.FAILED, clockMs())
        }
        return result
    }
}

class ReconcileStartupUseCase(
    private val runtimePort: GuestRuntimePort,
    private val sessionRepository: SessionRepository,
) {
    suspend operator fun invoke(): Int {
        runtimePort.runOrphanSweep()
        return sessionRepository.reconcileInterruptedOnStartup()
    }
}
