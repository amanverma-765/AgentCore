package com.ark.agentcore.domain.account

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentLoginMode
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
import com.ark.agentcore.domain.model.AgentLoginStatus
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.port.ApiKeyStore
import com.ark.agentcore.domain.port.AuthBridgePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.storage.GuestWorkspaceFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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

/**
 * Owns Account lifecycle, encrypted API keys, headless OAuth Login Session polling,
 * and turn environment variable resolution.
 */
class AccountManager(
    private val scope: CoroutineScope,
    private val sessionRepository: SessionRepository,
    private val apiKeyStore: ApiKeyStore,
    private val guestFiles: GuestWorkspaceFiles,
    private val authBridge: AuthBridgePort,
    private val pollIntervalMs: Long = 500L,
) {
    private val _oauthLogin = MutableStateFlow<OAuthLoginState?>(null)
    val oauthLogin: StateFlow<OAuthLoginState?> = _oauthLogin.asStateFlow()

    private var pollJob: Job? = null

    fun observeAccounts(harnessId: HarnessId): Flow<List<Account>> =
        sessionRepository.observeAccounts(harnessId)

    suspend fun saveApiKeyAccount(
        harnessId: HarnessId,
        label: String,
        apiKey: String,
        isDefault: Boolean = false,
    ): Account {
        val accountId = AccountId(UUID.randomUUID().toString())
        apiKeyStore.storeApiKey(accountId, apiKey)
        val account = Account(
            id = accountId,
            harnessId = harnessId,
            authKind = AuthKind.API_KEY,
            label = label,
            isDefault = isDefault,
        )
        sessionRepository.saveAccount(account)
        return account
    }

    suspend fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) {
        sessionRepository.setDefaultAccount(harnessId, accountId)
    }

    suspend fun deleteAccount(account: Account) {
        when (account.authKind) {
            AuthKind.API_KEY -> apiKeyStore.deleteApiKey(account.id)
            AuthKind.OAUTH -> guestFiles.deleteOAuthProfileDir(account.harnessId, account.id)
        }
        sessionRepository.deleteAccount(account.id)
    }

    suspend fun startOAuthLogin(
        harnessId: HarnessId,
        label: String,
        isDefault: Boolean = false,
    ): Result<AgentLoginStart> {
        pollJob?.cancel()
        val accountId = AccountId(UUID.randomUUID().toString())
        return runCatching {
            val profileDir = guestFiles.prepareOAuthProfileDir(harnessId, accountId).getOrThrow()
            val start = authBridge.authStart(harnessId, accountId, profileDir).getOrThrow()
            _oauthLogin.value = OAuthLoginState(
                loginId = start.loginId,
                harnessId = harnessId,
                accountId = accountId,
                mode = start.mode,
                url = start.url,
                status = AgentLoginStatus.PENDING,
            )
            startPolling(start.loginId, harnessId, accountId, label, profileDir, isDefault)
            start
        }
    }

    suspend fun submitOAuthCode(code: String): Result<AgentLoginPoll> {
        val current = _oauthLogin.value
            ?: return Result.failure(IllegalStateException("No active OAuth login session"))
        return authBridge.authSubmitCode(current.loginId, code).onSuccess { poll ->
            _oauthLogin.value = current.copy(status = poll.status, message = poll.message)
        }
    }

    suspend fun cancelOAuthLogin() {
        pollJob?.cancel()
        val current = _oauthLogin.value ?: return
        authBridge.authCancel(current.loginId)
        _oauthLogin.value = null
    }

    suspend fun resolveTurnEnv(harnessId: HarnessId): Result<Map<String, String>> {
        val account = sessionRepository.getDefaultAccount(harnessId)
            ?: return Result.success(emptyMap())
        return resolveTurnEnvFor(account)
    }

    suspend fun resolveTurnEnvFor(account: Account): Result<Map<String, String>> =
        when (account.authKind) {
            AuthKind.OAUTH -> {
                val dir = account.guestProfilePath
                    ?: guestFiles.prepareOAuthProfileDir(account.harnessId, account.id)
                        .getOrElse { return Result.failure(it) }
                val envVar = when (account.harnessId) {
                    HarnessId.CLAUDE_CODE -> "CLAUDE_CONFIG_DIR"
                    HarnessId.CODEX -> "CODEX_HOME"
                    else -> "XDG_DATA_HOME"
                }
                Result.success(mapOf(envVar to dir))
            }
            AuthKind.API_KEY -> {
                val key = apiKeyStore.getApiKey(account.id) ?: return Result.success(emptyMap())
                val envVar = when (account.harnessId) {
                    HarnessId.CLAUDE_CODE -> "ANTHROPIC_API_KEY"
                    HarnessId.CODEX -> "OPENAI_API_KEY"
                    else -> "AGENTCORE_API_KEY"
                }
                Result.success(mapOf(envVar to key))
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
                val poll = authBridge.authPoll(loginId).getOrElse { break }
                _oauthLogin.value = _oauthLogin.value?.copy(
                    status = poll.status,
                    message = poll.message,
                    code = poll.code,
                )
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
}
