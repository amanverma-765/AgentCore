package com.ark.agentcore.mvi.account

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentLoginMode
import com.ark.agentcore.domain.model.AgentLoginStatus
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import java.util.UUID

data class OAuthLoginState(
    val loginId: String,
    val harnessId: HarnessId,
    val accountId: AccountId,
    val mode: AgentLoginMode,
    val url: String,
    val status: AgentLoginStatus,
    val message: String? = null,
    val code: String? = null,
)

data class AccountMviState(
    val selectedHarnessId: HarnessId = HarnessId.CLAUDE_CODE,
    val accounts: List<Account> = emptyList(),
    val oauthLogin: OAuthLoginState? = null,
)

sealed interface AccountSideEffect {
    data class OpenUrl(val url: String) : AccountSideEffect
    data class Error(val message: String) : AccountSideEffect
}

interface AccountStore : ContainerHost<AccountMviState, AccountSideEffect> {
    fun selectHarness(harnessId: HarnessId): Job
    fun saveApiKeyAccount(
        harnessId: HarnessId,
        label: String,
        apiKey: String,
        isDefault: Boolean = true,
    ): Job

    fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId): Job
    fun deleteAccount(account: Account): Job
    fun startOAuthLogin(harnessId: HarnessId, label: String, isDefault: Boolean = true): Job
    fun submitOAuthCode(code: String): Job
    fun cancelOAuthLogin(): Job
}

internal class OrbitAccountStore(
    private val scope: CoroutineScope,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVaultPort,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
    private val pollIntervalMs: Long = 500L,
) : AccountStore {

    override val container: Container<AccountMviState, AccountSideEffect> =
        scope.container(AccountMviState())

    private var observerJob: Job? = null
    private var pollJob: Job? = null

    init {
        observeFor(HarnessId.CLAUDE_CODE)
    }

    private fun observeFor(harnessId: HarnessId) {
        observerJob?.cancel()
        observerJob = scope.launch {
            sessionRepository.observeAccounts(harnessId).collectLatest { list ->
                intent { reduce { state.copy(accounts = list) } }
            }
        }
    }

    override fun selectHarness(harnessId: HarnessId) = intent {
        reduce { state.copy(selectedHarnessId = harnessId) }
        observeFor(harnessId)
    }

    override fun saveApiKeyAccount(
        harnessId: HarnessId,
        label: String,
        apiKey: String,
        isDefault: Boolean,
    ) = intent {
        val accountId = AccountId(UUID.randomUUID().toString())
        credentialVault.storeApiKey(accountId, apiKey)
        sessionRepository.saveAccount(
            Account(
                id = accountId,
                harnessId = harnessId,
                authKind = AuthKind.API_KEY,
                label = label,
                isDefault = isDefault,
            ),
        )
    }

    override fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) = intent {
        sessionRepository.setDefaultAccount(harnessId, accountId)
    }

    override fun deleteAccount(account: Account) = intent {
        when (account.authKind) {
            AuthKind.API_KEY -> credentialVault.deleteApiKey(account.id)
            AuthKind.OAUTH -> runtimePort.deleteOAuthProfileDir(account.harnessId, account.id)
        }
        sessionRepository.deleteAccount(account.id)
    }

    override fun startOAuthLogin(harnessId: HarnessId, label: String, isDefault: Boolean) = intent {
        pollJob?.cancel()
        val accountId = AccountId(UUID.randomUUID().toString())
        val result = runCatching {
            val profileDir = runtimePort.prepareOAuthProfileDir(harnessId, accountId).getOrThrow()
            val endpoint = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(endpoint).getOrThrow()
            val start = bridgePort.authStart(harnessId, accountId, profileDir).getOrThrow()
            start to profileDir
        }
        result.onFailure { err ->
            postSideEffect(AccountSideEffect.Error(err.message ?: "Failed to start OAuth login"))
        }.onSuccess { (start, profileDir) ->
            reduce {
                state.copy(
                    oauthLogin = OAuthLoginState(
                        loginId = start.loginId,
                        harnessId = harnessId,
                        accountId = accountId,
                        mode = start.mode,
                        url = start.url,
                        status = AgentLoginStatus.PENDING,
                    ),
                )
            }
            postSideEffect(AccountSideEffect.OpenUrl(start.url))
            startPolling(start.loginId, harnessId, accountId, label, profileDir, isDefault)
        }
    }

    private fun startPolling(
        loginId: String,
        harnessId: HarnessId,
        accountId: AccountId,
        label: String,
        profileDir: String,
        isDefault: Boolean,
    ) {
        pollJob = scope.launch {
            while (true) {
                delay(pollIntervalMs)
                val poll = bridgePort.authPoll(loginId).getOrElse { break }
                intent {
                    reduce {
                        state.copy(
                            oauthLogin = state.oauthLogin?.copy(
                                status = poll.status,
                                message = poll.message,
                                code = poll.code,
                            ),
                        )
                    }
                }
                if (poll.status == AgentLoginStatus.DONE) {
                    sessionRepository.saveAccount(
                        Account(
                            id = accountId,
                            harnessId = harnessId,
                            authKind = AuthKind.OAUTH,
                            label = label,
                            guestProfilePath = profileDir,
                            isDefault = isDefault,
                        ),
                    )
                    break
                } else if (poll.status == AgentLoginStatus.ERROR) {
                    break
                }
            }
        }
    }

    override fun submitOAuthCode(code: String) = intent {
        val current = state.oauthLogin ?: return@intent
        bridgePort.authSubmitCode(current.loginId, code)
            .onSuccess { poll ->
                reduce {
                    state.copy(
                        oauthLogin = current.copy(status = poll.status, message = poll.message),
                    )
                }
            }
            .onFailure { err ->
                postSideEffect(AccountSideEffect.Error(err.message ?: "Failed to submit code"))
            }
    }

    override fun cancelOAuthLogin() = intent {
        pollJob?.cancel()
        val current = state.oauthLogin ?: return@intent
        bridgePort.authCancel(current.loginId)
        reduce { state.copy(oauthLogin = null) }
    }
}
