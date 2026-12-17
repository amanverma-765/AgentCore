package com.ark.agentcore.data.vault

import com.ark.agentcore.domain.model.Account
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AuthKind
import com.ark.agentcore.domain.model.HarnessId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialEnvTest {

    @Test
    fun `maps oauth and api key env vars per harness`() = runTest {
        val claudeOauth = Account(
            id = AccountId("a1"),
            harnessId = HarnessId("claude-code"),
            authKind = AuthKind.OAUTH,
            label = "work",
            guestProfilePath = "/var/lib/agentcore/accounts/claude-code/a1",
        )
        assertEquals(
            mapOf("CLAUDE_CONFIG_DIR" to "/var/lib/agentcore/accounts/claude-code/a1"),
            TinkCredentialVault.buildTurnEnvFor(claudeOauth) { null },
        )

        val codexKey = Account(
            id = AccountId("a2"),
            harnessId = HarnessId("codex"),
            authKind = AuthKind.API_KEY,
            label = "personal",
        )
        assertEquals(
            mapOf("OPENAI_API_KEY" to "sk-123"),
            TinkCredentialVault.buildTurnEnvFor(codexKey) { "sk-123" },
        )
    }
}
