package com.ark.agentcore.mvi.workspace

import com.ark.agentcore.domain.model.ExecutionConfig
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.McpServerConfig
import com.ark.agentcore.domain.model.Thread
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnStatus
import com.ark.agentcore.domain.model.Workspace
import com.ark.agentcore.domain.model.WorkspaceId
import com.ark.agentcore.domain.model.WorktreeSpec
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.SessionRepository
import com.ark.agentcore.mvi.session.SessionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import java.util.UUID

data class WorkspaceMviState(
    val workspaces: List<Workspace> = emptyList(),
    val selectedWorkspaceId: WorkspaceId? = null,
    val threads: List<Thread> = emptyList(),
)

sealed interface WorkspaceSideEffect {
    data class Error(val message: String) : WorkspaceSideEffect
}

interface WorkspaceStore : ContainerHost<WorkspaceMviState, WorkspaceSideEffect> {
    fun selectWorkspace(workspaceId: WorkspaceId): Job
    fun createWorkspace(
        name: String,
        guestPath: String,
        gitRemote: String? = null,
        systemInstructions: String? = null,
        mcpServers: List<McpServerConfig> = emptyList(),
    ): Job

    fun deleteWorkspace(workspaceId: WorkspaceId): Job
    fun createThread(
        workspaceId: WorkspaceId,
        title: String,
        harnessId: HarnessId,
        model: String,
        executionConfig: ExecutionConfig = ExecutionConfig(),
        worktreeSpec: WorktreeSpec? = null,
    ): Job

    fun updateThread(thread: Thread): Job
    fun deleteThread(threadId: ThreadId): Job
}

internal class OrbitWorkspaceStore(
    scope: CoroutineScope,
    private val sessionRepository: SessionRepository,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
    private val sessionCoordinator: SessionCoordinator,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : WorkspaceStore {

    override val container: Container<WorkspaceMviState, WorkspaceSideEffect> =
        scope.container(WorkspaceMviState())

    private var threadsObserverJob: Job? = null

    init {
        scope.launch {
            sessionRepository.observeWorkspaces().collectLatest { workspaces ->
                intent {
                    val selected = state.selectedWorkspaceId
                        ?.takeIf { id -> workspaces.any { it.id == id } }
                        ?: workspaces.firstOrNull()?.id
                    reduce { state.copy(workspaces = workspaces, selectedWorkspaceId = selected) }
                    if (selected != null) {
                        observeThreadsFor(scope, selected)
                    } else {
                        threadsObserverJob?.cancel()
                        reduce { state.copy(threads = emptyList()) }
                    }
                }
            }
        }
    }

    private fun observeThreadsFor(scope: CoroutineScope, workspaceId: WorkspaceId) {
        threadsObserverJob?.cancel()
        threadsObserverJob = scope.launch {
            sessionRepository.observeThreads(workspaceId).collect { threads ->
                intent { reduce { state.copy(threads = threads) } }
            }
        }
    }

    override fun selectWorkspace(workspaceId: WorkspaceId) = intent {
        reduce { state.copy(selectedWorkspaceId = workspaceId) }
        sessionRepository.observeThreads(workspaceId).collectLatest { threads ->
            reduce { state.copy(threads = threads) }
        }
    }

    override fun createWorkspace(
        name: String,
        guestPath: String,
        gitRemote: String?,
        systemInstructions: String?,
        mcpServers: List<McpServerConfig>,
    ) = intent {
        val ws = Workspace(
            id = WorkspaceId(UUID.randomUUID().toString()),
            name = name,
            guestPath = guestPath,
            gitRemote = gitRemote,
            createdAtEpochMs = clockMs(),
            systemInstructions = systemInstructions,
            mcpServers = mcpServers,
        )
        sessionRepository.saveWorkspace(ws)
        reduce { state.copy(selectedWorkspaceId = ws.id) }
    }

    override fun deleteWorkspace(workspaceId: WorkspaceId) = intent {
        val threads = state.threads.filter { it.workspaceId == workspaceId }
        for (t in threads) {
            cleanupThreadResources(t)
        }
        sessionRepository.deleteWorkspace(workspaceId)
    }

    override fun createThread(
        workspaceId: WorkspaceId,
        title: String,
        harnessId: HarnessId,
        model: String,
        executionConfig: ExecutionConfig,
        worktreeSpec: WorktreeSpec?,
    ) = intent {
        val worktree = if (worktreeSpec != null) {
            runCatching {
                val ep = runtimePort.ensureReady().getOrThrow()
                bridgePort.connect(ep).getOrThrow()
                bridgePort.worktreeCreate(worktreeSpec).getOrThrow()
            }.getOrElse { err ->
                postSideEffect(WorkspaceSideEffect.Error(err.message ?: "Failed to create worktree"))
                return@intent
            }
        } else {
            null
        }
        val thread = Thread(
            id = ThreadId(UUID.randomUUID().toString()),
            workspaceId = workspaceId,
            title = title,
            activeHarnessId = harnessId,
            activeModel = model,
            turnStatus = TurnStatus.IDLE,
            updatedAtEpochMs = clockMs(),
            executionConfig = executionConfig,
            worktree = worktree,
        )
        sessionRepository.saveThread(thread)
    }

    override fun updateThread(thread: Thread) = intent {
        sessionRepository.saveThread(thread.copy(updatedAtEpochMs = clockMs()))
    }

    override fun deleteThread(threadId: ThreadId) = intent {
        val thread = sessionRepository.getThread(threadId)
        if (thread != null) {
            cleanupThreadResources(thread)
        } else {
            sessionCoordinator.evict(threadId)
            runtimePort.deleteThreadAttachments(threadId)
        }
        sessionRepository.deleteThread(threadId)
    }

    private suspend fun cleanupThreadResources(thread: Thread) {
        sessionCoordinator.evict(thread.id)
        runtimePort.deleteThreadAttachments(thread.id)
        val wt = thread.worktree ?: return
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.worktreeDelete(wt.repoPath, wt.path).getOrThrow()
        }
    }
}
