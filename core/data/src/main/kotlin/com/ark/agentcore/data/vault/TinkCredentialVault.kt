package com.ark.agentcore.data.vault

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.port.CredentialVaultPort
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.flow.first
import java.nio.charset.StandardCharsets

private val Context.credentialDataStore: DataStore<Preferences> by preferencesDataStore(name = "agentcore_credentials")

internal class TinkCredentialVault(
    context: Context,
) : CredentialVaultPort {

    private val appContext = context.applicationContext
    private val aead: Aead by lazy {
        AeadConfig.register()
        AndroidKeysetManager.Builder()
            .withSharedPref(appContext, "agentcore_tink_keyset", "agentcore_tink_prefs")
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri("android-keystore://agentcore_master_key")
            .build()
            .keysetHandle
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    override suspend fun storeApiKey(accountId: AccountId, apiKey: String) {
        val encrypted = aead.encrypt(
            apiKey.toByteArray(StandardCharsets.UTF_8),
            accountId.value.toByteArray(StandardCharsets.UTF_8),
        )
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        appContext.credentialDataStore.edit { prefs ->
            prefs[keyFor(accountId)] = encoded
        }
    }

    override suspend fun getApiKey(accountId: AccountId): String? {
        val encoded = appContext.credentialDataStore.data.first()[keyFor(accountId)] ?: return null
        val cipherBytes = Base64.decode(encoded, Base64.NO_WRAP)
        val plain = aead.decrypt(cipherBytes, accountId.value.toByteArray(StandardCharsets.UTF_8))
        return String(plain, StandardCharsets.UTF_8)
    }

    override suspend fun deleteApiKey(accountId: AccountId) {
        appContext.credentialDataStore.edit { prefs ->
            prefs.remove(keyFor(accountId))
        }
    }

    override suspend fun resolveTurnEnv(
        account: Account,
        prepareOAuthDir: suspend (HarnessId, AccountId) -> Result<String>,
    ): Result<Map<String, String>> =
        resolveTurnEnvFor(account, prepareOAuthDir) { getApiKey(account.id) }

    private fun keyFor(accountId: AccountId) = stringPreferencesKey("api_key_${accountId.value}")

    companion object {
        internal suspend fun resolveTurnEnvFor(
            account: Account,
            prepareOAuthDir: suspend (HarnessId, AccountId) -> Result<String>,
            apiKeyProvider: suspend () -> String?,
        ): Result<Map<String, String>> = when (account.authKind) {
            AuthKind.OAUTH -> {
                val dir = account.guestProfilePath
                    ?: prepareOAuthDir(account.harnessId, account.id).getOrElse { return Result.failure(it) }
                val envVar = when (account.harnessId) {
                    HarnessId.CLAUDE_CODE -> "CLAUDE_CONFIG_DIR"
                    HarnessId.CODEX -> "CODEX_HOME"
                    else -> "XDG_DATA_HOME"
                }
                Result.success(mapOf(envVar to dir))
            }
            AuthKind.API_KEY -> {
                val key = apiKeyProvider() ?: return Result.success(emptyMap())
                val envVar = when (account.harnessId) {
                    HarnessId.CLAUDE_CODE -> "ANTHROPIC_API_KEY"
                    HarnessId.CODEX -> "OPENAI_API_KEY"
                    else -> "AGENTCORE_API_KEY"
                }
                Result.success(mapOf(envVar to key))
            }
        }
    }
}
