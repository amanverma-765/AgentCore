package com.ark.agentcore.mvi.git

import com.ark.agentcore.domain.model.GitFileStatus
import com.ark.agentcore.domain.model.GitHistoryPage
import com.ark.agentcore.domain.model.Worktree
import com.ark.agentcore.domain.model.WorktreeSpec
import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container

data class WorkspaceGitMviState(
    val repoPath: String? = null,
    val branch: String? = null,
    val files: List<GitFileStatus> = emptyList(),
    val selectedFileDiff: String? = null,
    val worktrees: List<Worktree> = emptyList(),
    val history: GitHistoryPage? = null,
    val isLoading: Boolean = false,
)

sealed interface WorkspaceGitSideEffect {
    data class Error(val message: String) : WorkspaceGitSideEffect
}

interface WorkspaceGitStore : ContainerHost<WorkspaceGitMviState, WorkspaceGitSideEffect> {
    fun setRepoPath(repoPath: String): Job
    fun refresh(): Job
    fun loadDiff(path: String? = null): Job
    fun loadHistory(limit: Int = 50, cursor: Int? = null): Job
    fun createWorktree(spec: WorktreeSpec): Job
    fun deleteWorktree(repoPath: String, worktreePath: String): Job
}

internal class OrbitWorkspaceGitStore(
    scope: CoroutineScope,
    private val runtimePort: GuestRuntimePort,
    private val bridgePort: AgentBridgePort,
) : WorkspaceGitStore {

    override val container: Container<WorkspaceGitMviState, WorkspaceGitSideEffect> =
        scope.container(WorkspaceGitMviState())

    override fun setRepoPath(repoPath: String) = intent {
        reduce { state.copy(repoPath = repoPath, selectedFileDiff = null) }
        refreshInternal(repoPath)
    }

    override fun refresh() = intent {
        val repoPath = state.repoPath ?: return@intent
        refreshInternal(repoPath)
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<WorkspaceGitMviState, WorkspaceGitSideEffect>.refreshInternal(
        repoPath: String,
    ) {
        reduce { state.copy(isLoading = true) }
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            val status = bridgePort.gitStatus(repoPath).getOrThrow()
            val worktrees = bridgePort.worktreeList(repoPath).getOrThrow()
            status to worktrees
        }.onSuccess { (status, worktrees) ->
            reduce {
                state.copy(
                    branch = status.branch,
                    files = status.files,
                    worktrees = worktrees,
                    isLoading = false,
                )
            }
        }.onFailure { err ->
            reduce { state.copy(isLoading = false) }
            postSideEffect(WorkspaceGitSideEffect.Error(err.message ?: "Git refresh failed"))
        }
    }

    override fun loadDiff(path: String?) = intent {
        val repoPath = state.repoPath ?: return@intent
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.gitDiff(repoPath, path).getOrThrow()
        }.onSuccess { diff ->
            reduce { state.copy(selectedFileDiff = diff) }
        }.onFailure { err ->
            postSideEffect(WorkspaceGitSideEffect.Error(err.message ?: "Git diff failed"))
        }
    }

    override fun loadHistory(limit: Int, cursor: Int?) = intent {
        val repoPath = state.repoPath ?: return@intent
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.gitHistory(repoPath, limit, cursor).getOrThrow()
        }.onSuccess { page ->
            reduce { state.copy(history = page) }
        }.onFailure { err ->
            postSideEffect(WorkspaceGitSideEffect.Error(err.message ?: "Git history failed"))
        }
    }

    override fun createWorktree(spec: WorktreeSpec) = intent {
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.worktreeCreate(spec).getOrThrow()
            bridgePort.worktreeList(spec.repoPath).getOrThrow()
        }.onSuccess { worktrees ->
            reduce { state.copy(worktrees = worktrees) }
        }.onFailure { err ->
            postSideEffect(WorkspaceGitSideEffect.Error(err.message ?: "Worktree create failed"))
        }
    }

    override fun deleteWorktree(repoPath: String, worktreePath: String) = intent {
        runCatching {
            val ep = runtimePort.ensureReady().getOrThrow()
            bridgePort.connect(ep).getOrThrow()
            bridgePort.worktreeDelete(repoPath, worktreePath).getOrThrow()
            bridgePort.worktreeList(repoPath).getOrThrow()
        }.onSuccess { worktrees ->
            reduce { state.copy(worktrees = worktrees) }
        }.onFailure { err ->
            postSideEffect(WorkspaceGitSideEffect.Error(err.message ?: "Worktree delete failed"))
        }
    }
}
