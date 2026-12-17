package com.ark.agentcore.data.vault

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.port.ApiKeyStore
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
) : ApiKeyStore {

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

    private fun keyFor(accountId: AccountId) = stringPreferencesKey("api_key_${accountId.value}")
}
