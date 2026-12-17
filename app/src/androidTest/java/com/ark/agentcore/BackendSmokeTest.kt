package com.ark.agentcore

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.Thread
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.account.AccountManager
import com.ark.agentcore.domain.port.ApiKeyStore
import com.ark.agentcore.domain.port.AuthBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.HarnessCatalogPort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.domain.port.TurnBridgePort
import com.ark.agentcore.domain.port.WorkspaceGitPort
import com.ark.agentcore.mvi.account.AccountStore
import com.ark.agentcore.mvi.git.WorkspaceGitStore
import com.ark.agentcore.mvi.harness.HarnessCatalogStore
import com.ark.agentcore.mvi.session.SessionCoordinator
import com.ark.agentcore.mvi.workspace.WorkspaceStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.java.KoinJavaComponent.getKoin

@RunWith(AndroidJUnit4::class)
class BackendSmokeTest {

    @Test
    fun koinResolvesAllBackendPortsAndStores() {
        val koin = getKoin()
        assertNotNull(koin.get<GuestRuntimePort>())
        assertNotNull(koin.get<TurnBridgePort>())
        assertNotNull(koin.get<HarnessCatalogPort>())
        assertNotNull(koin.get<WorkspaceGitPort>())
        assertNotNull(koin.get<AuthBridgePort>())
        assertNotNull(koin.get<SessionRepository>())
        assertNotNull(koin.get<ApiKeyStore>())
        assertNotNull(koin.get<AccountManager>())
        assertNotNull(koin.get<SessionCoordinator>())
        assertNotNull(koin.get<WorkspaceStore>())
        assertNotNull(koin.get<AccountStore>())
        assertNotNull(koin.get<HarnessCatalogStore>())
        assertNotNull(koin.get<WorkspaceGitStore>())
    }

    @Test
    fun roomAndTinkVaultWorkEndToEndOnDevice() = runBlocking {
        val koin = getKoin()
        val repo = koin.get<SessionRepository>()
        val vault = koin.get<ApiKeyStore>()

        val accId = AccountId("smoke-acc-1")
        vault.storeApiKey(accId, "sk-smoke-secret")
        assertEquals("sk-smoke-secret", vault.getApiKey(accId))
        vault.deleteApiKey(accId)

        val wsId = WorkspaceId("smoke-ws-1")
        val threadId = ThreadId("smoke-th-1")
        repo.saveWorkspace(Workspace(wsId, "smoke", "/workspace/smoke", createdAtEpochMs = 1L))
        repo.saveThread(Thread(threadId, wsId, "Smoke", HarnessId.CLAUDE_CODE, "claude-sonnet-4-5", TurnStatus.RUNNING, 1L))

        val reconciled = koin.get<SessionCoordinator>().reconcileStartup()
        assertEquals(1, reconciled)
        assertEquals(TurnStatus.INTERRUPTED, repo.getThread(threadId)?.turnStatus)
    }
}
