package com.ark.agentcore.data.vault

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialEnvTest {

    @Test
    fun `maps oauth and api key env vars per canonical harness`() = runTest {
        val claudeOauth = Account(
            id = AccountId("a1"),
            harnessId = HarnessId.CLAUDE_CODE,
            authKind = AuthKind.OAUTH,
            label = "work",
        )
        val oauthEnv = TinkCredentialVault.resolveTurnEnvFor(
            account = claudeOauth,
            prepareOAuthDir = { h, a -> Result.success("/var/lib/agentcore/accounts/${h.value}/${a.value}") },
            apiKeyProvider = { null },
        ).getOrThrow()
        assertEquals(
            mapOf("CLAUDE_CONFIG_DIR" to "/var/lib/agentcore/accounts/claude-code/a1"),
            oauthEnv,
        )

        val codexKey = Account(
            id = AccountId("a2"),
            harnessId = HarnessId.CODEX,
            authKind = AuthKind.API_KEY,
            label = "personal",
        )
        assertEquals(
            mapOf("OPENAI_API_KEY" to "sk-123"),
            TinkCredentialVault.resolveTurnEnvFor(
                account = codexKey,
                prepareOAuthDir = { _, _ -> Result.failure(AssertionError("unused")) },
                apiKeyProvider = { "sk-123" },
            ).getOrThrow(),
        )

        val opencodeKey = Account(
            id = AccountId("a3"),
            harnessId = HarnessId.OPENCODE,
            authKind = AuthKind.API_KEY,
            label = "fallback",
        )
        assertEquals(
            mapOf("AGENTCORE_API_KEY" to "sk-op"),
            TinkCredentialVault.resolveTurnEnvFor(
                account = opencodeKey,
                prepareOAuthDir = { _, _ -> Result.failure(AssertionError("unused")) },
                apiKeyProvider = { "sk-op" },
            ).getOrThrow(),
        )
    }

    @Test
    fun `propagates oauth directory creation failure as Result failure`() = runTest {
        val acc = Account(
            id = AccountId("a4"),
            harnessId = HarnessId.CLAUDE_CODE,
            authKind = AuthKind.OAUTH,
            label = "broken",
        )
        val res = TinkCredentialVault.resolveTurnEnvFor(
            account = acc,
            prepareOAuthDir = { _, _ -> Result.failure(IllegalStateException("mkdir failed")) },
            apiKeyProvider = { null },
        )
        assertTrue(res.isFailure)
    }
}
