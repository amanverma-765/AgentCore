package com.ark.agentcore.mvi.account

import com.ark.agentcore.domain.account.AccountManager
import com.ark.agentcore.domain.account.OAuthLoginState
import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.HarnessId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container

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
    private val accountManager: AccountManager,
) : AccountStore {

    override val container: Container<AccountMviState, AccountSideEffect> =
        scope.container(AccountMviState())

    private var observerJob: Job? = null

    init {
        observeFor(HarnessId.CLAUDE_CODE)
        scope.launch {
            accountManager.oauthLogin.collect { oauth ->
                intent { reduce { state.copy(oauthLogin = oauth) } }
            }
        }
    }

    private fun observeFor(harnessId: HarnessId) {
        observerJob?.cancel()
        observerJob = scope.launch {
            accountManager.observeAccounts(harnessId).collectLatest { list ->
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
        accountManager.saveApiKeyAccount(harnessId, label, apiKey, isDefault)
    }

    override fun setDefaultAccount(harnessId: HarnessId, accountId: AccountId) = intent {
        accountManager.setDefaultAccount(harnessId, accountId)
    }

    override fun deleteAccount(account: Account) = intent {
        accountManager.deleteAccount(account)
    }

    override fun startOAuthLogin(harnessId: HarnessId, label: String, isDefault: Boolean) = intent {
        accountManager.startOAuthLogin(harnessId, label, isDefault)
            .onSuccess { start ->
                postSideEffect(AccountSideEffect.OpenUrl(start.url))
            }
            .onFailure { err ->
                postSideEffect(AccountSideEffect.Error(err.message ?: "Failed to start OAuth login"))
            }
    }

    override fun submitOAuthCode(code: String) = intent {
        accountManager.submitOAuthCode(code)
            .onFailure { err ->
                postSideEffect(AccountSideEffect.Error(err.message ?: "Failed to submit code"))
            }
    }

    override fun cancelOAuthLogin() = intent {
        accountManager.cancelOAuthLogin()
    }
}
