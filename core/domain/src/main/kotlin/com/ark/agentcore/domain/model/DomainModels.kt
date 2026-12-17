package com.ark.agentcore.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@JvmInline
value class WorkspaceId(val value: String)

@JvmInline
value class ThreadId(val value: String)

@JvmInline
value class HarnessId(val value: String) {
    companion object {
        val CLAUDE_CODE = HarnessId("claude-code")
        val CODEX = HarnessId("codex")
        val CURSOR = HarnessId("cursor")
        val OPENCODE = HarnessId("opencode")
        val PI = HarnessId("pi")
        val MUSE = HarnessId("muse")
        val OMP = HarnessId("omp")
        val DEVIN = HarnessId("devin")
        val GROK = HarnessId("grok")
        val FX = HarnessId("fx")
        val HERMES = HarnessId("hermes")
        val ANTIGRAVITY = HarnessId("antigravity")
    }
}

@JvmInline
value class AccountId(val value: String)

@JvmInline
value class RequestId(val value: String)

@JvmInline
value class TurnId(val value: String)

enum class TurnStatus {
    IDLE,
    RUNNING,
    INTERRUPTED,
    FAILED,
}

enum class PendingInputStatus {
    PENDING,
    ANSWERED,
    EXPIRED,
}

enum class AuthKind {
    OAUTH,
    API_KEY,
}

enum class HarnessCapability {
    STREAMING,
    TOOLS,
    PLANNING,
    REASONING,
    STEER,
    INTERRUPT,
    RESUME,
    INPUT_REQUEST,
}

@Serializable
enum class ApprovalMode(val wireValue: String) {
    @SerialName("supervised")
    SUPERVISED("supervised"),

    @SerialName("auto-accept-edits")
    AUTO_ACCEPT_EDITS("auto-accept-edits"),

    @SerialName("auto")
    AUTO("auto"),

    @SerialName("full-access")
    FULL_ACCESS("full-access"),
}

@Serializable
enum class ReasoningLevel(val wireValue: String) {
    @SerialName("minimal")
    MINIMAL("minimal"),

    @SerialName("low")
    LOW("low"),

    @SerialName("medium")
    MEDIUM("medium"),

    @SerialName("high")
    HIGH("high"),

    @SerialName("xhigh")
    XHIGH("xhigh"),

    @SerialName("max")
    MAX("max"),

    @SerialName("ultra")
    ULTRA("ultra"),

    @SerialName("persistent")
    PERSISTENT("persistent"),

    @SerialName("ultracode")
    ULTRACODE("ultracode"),

    @SerialName("ultrathink")
    ULTRATHINK("ultrathink"),
}

@Serializable
enum class ToolCallStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

@Serializable
data class ToolDiff(
    val path: String,
    val oldText: String? = null,
    val newText: String,
    val startLine: Int? = null,
    val truncated: Boolean = false,
)

@Serializable
data class ToolReview(
    val status: String,
    val risk: String? = null,
    val reason: String? = null,
)

@Serializable
data class UsageWindow(
    val label: String,
    val usedFraction: Float,
    val resetsAt: String? = null,
)

@Serializable
data class SlashCommand(
    val name: String,
    val description: String = "",
    val inputHint: String? = null,
)

@Serializable
data class SkillDescriptor(
    val name: String,
    val path: String,
    val description: String = "",
    val enabled: Boolean = true,
)

@Serializable
sealed interface McpServerConfig {
    val name: String

    @Serializable
    @SerialName("stdio")
    data class Stdio(
        override val name: String,
        val command: String,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
    ) : McpServerConfig

    @Serializable
    @SerialName("http")
    data class Http(
        override val name: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    ) : McpServerConfig
}

@Serializable
data class ExecutionConfig(
    val planMode: Boolean = false,
    val reasoningLevel: ReasoningLevel? = null,
    val approvalMode: ApprovalMode = ApprovalMode.FULL_ACCESS,
    val modelOptionsJson: String? = null,
    val codeMode: Boolean = false,
    val zeronMcpOnly: Boolean = false,
    val disableNativeSubagents: Boolean = false,
)

data class TurnOverrides(
    val planMode: Boolean? = null,
    val reasoningLevel: ReasoningLevel? = null,
    val approvalMode: ApprovalMode? = null,
    val modelOptionsJson: String? = null,
    val codeMode: Boolean? = null,
    val zeronMcpOnly: Boolean? = null,
    val disableNativeSubagents: Boolean? = null,
)

@Serializable
data class UserInputQuestion(
    val id: String,
    val header: String,
    val question: String,
    val options: List<String> = emptyList(),
    val multiSelect: Boolean = false,
    val prefill: String? = null,
    val multiline: Boolean = false,
    val note: String? = null,
) {
    val isApproval: Boolean
        get() = options == listOf("Yes", "No") && header.startsWith("Approve")
}

@Serializable
data class UserInputAnswer(
    val questionId: String,
    val labels: List<String>,
)

@Serializable
sealed interface TranscriptContent {
    @Serializable
    @SerialName("user")
    data class User(val text: String) : TranscriptContent

    @Serializable
    @SerialName("assistant")
    data class Assistant(val text: String) : TranscriptContent

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val text: String) : TranscriptContent

    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val callId: String,
        val toolKind: String,
        val title: String? = null,
        val inputJson: String = "{}",
        val status: ToolCallStatus = ToolCallStatus.RUNNING,
        val output: String? = null,
        val diff: ToolDiff? = null,
        val previewPaths: List<String> = emptyList(),
        val exitCode: Int? = null,
        val review: ToolReview? = null,
    ) : TranscriptContent

    @Serializable
    @SerialName("plan_usage")
    data class PlanUsage(
        val windows: List<UsageWindow> = emptyList(),
        val planLabel: String? = null,
    ) : TranscriptContent

    @Serializable
    @SerialName("generated_image")
    data class GeneratedImage(
        val imageId: String,
        val path: String,
        val name: String,
        val mimeType: String,
    ) : TranscriptContent

    @Serializable
    @SerialName("visual_artifact")
    data class VisualArtifact(
        val artifactId: String,
        val path: String,
        val title: String,
    ) : TranscriptContent
}

@Serializable
enum class GitFileState {
    @SerialName("unchanged")
    UNCHANGED,

    @SerialName("added")
    ADDED,

    @SerialName("modified")
    MODIFIED,

    @SerialName("deleted")
    DELETED,

    @SerialName("renamed")
    RENAMED,

    @SerialName("copied")
    COPIED,

    @SerialName("unmerged")
    UNMERGED,

    @SerialName("untracked")
    UNTRACKED,

    @SerialName("typeChanged")
    TYPE_CHANGED,
}

@Serializable
data class GitFileStatus(
    val path: String,
    val oldPath: String? = null,
    val index: GitFileState = GitFileState.UNCHANGED,
    val worktree: GitFileState = GitFileState.UNCHANGED,
)

@Serializable
data class GitStatusResult(
    val branch: String? = null,
    val files: List<GitFileStatus> = emptyList(),
)

@Serializable
enum class GitHistoryRefKind {
    @SerialName("branch")
    BRANCH,

    @SerialName("remote")
    REMOTE,

    @SerialName("tag")
    TAG,
}

@Serializable
data class GitHistoryRef(
    val kind: GitHistoryRefKind,
    val label: String,
)

@Serializable
data class GitHistoryCommit(
    val sha: String,
    val parentShas: List<String> = emptyList(),
    val subject: String,
    val authorName: String,
    val authorEmail: String,
    val authoredAt: String,
    val refs: List<GitHistoryRef> = emptyList(),
)

@Serializable
data class GitHistoryComparison(
    val base: String,
    val ahead: Int,
    val behind: Int,
)

@Serializable
data class GitHistoryPage(
    val commits: List<GitHistoryCommit> = emptyList(),
    val branchTips: List<GitHistoryCommit> = emptyList(),
    val headSha: String? = null,
    val nextCursor: Int? = null,
    val totalCount: Int? = null,
    val headCommitCount: Int? = null,
    val comparison: GitHistoryComparison? = null,
)

@Serializable
data class Worktree(
    val repoPath: String,
    val path: String,
    val branch: String,
    val name: String = "",
    val checkoutId: String? = null,
)

@Serializable
data class WorktreeSpec(
    val repoPath: String,
    val base: String,
    val spaceId: String? = null,
)

data class Workspace(
    val id: WorkspaceId,
    val name: String,
    val guestPath: String,
    val gitRemote: String? = null,
    val createdAtEpochMs: Long,
    val systemInstructions: String? = null,
    val mcpServers: List<McpServerConfig> = emptyList(),
)

data class Thread(
    val id: ThreadId,
    val workspaceId: WorkspaceId,
    val title: String,
    val activeHarnessId: HarnessId,
    val activeModel: String,
    val turnStatus: TurnStatus,
    val updatedAtEpochMs: Long,
    val executionConfig: ExecutionConfig = ExecutionConfig(),
    val systemInstructions: String? = null,
    val mcpServers: List<McpServerConfig>? = null,
    val worktree: Worktree? = null,
)

data class ProviderSessionRef(
    val threadId: ThreadId,
    val harnessId: HarnessId,
    val providerSessionId: String,
)

data class TranscriptItem(
    val id: String,
    val threadId: ThreadId,
    val seq: Long,
    val content: TranscriptContent,
    val providerMetaJson: String? = null,
    val createdAtEpochMs: Long,
)

data class PendingInput(
    val id: String,
    val threadId: ThreadId,
    val requestId: RequestId,
    val questions: List<UserInputQuestion>,
    val status: PendingInputStatus,
)

data class Account(
    val id: AccountId,
    val harnessId: HarnessId,
    val authKind: AuthKind,
    val label: String,
    val guestProfilePath: String? = null,
    val isDefault: Boolean = false,
)

data class HarnessDescriptor(
    val id: HarnessId,
    val name: String,
    val installed: Boolean = false,
    val canInstall: Boolean = false,
    val supportedApprovalModes: Set<ApprovalMode> = emptySet(),
    val supportedReasoningLevels: List<ReasoningLevel> = emptyList(),
    val capabilities: Set<HarnessCapability> = emptySet(),
    val models: List<String> = emptyList(),
)

data class HarnessCommandsResult(
    val commands: List<SlashCommand> = emptyList(),
    val skills: List<SkillDescriptor> = emptyList(),
)

@Serializable
enum class AgentLoginMode {
    @SerialName("paste-code")
    PASTE_CODE,

    @SerialName("browser")
    BROWSER,
}

@Serializable
enum class AgentLoginStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("done")
    DONE,

    @SerialName("error")
    ERROR,
}

@Serializable
data class AgentLoginStart(
    val loginId: String,
    val url: String,
    val mode: AgentLoginMode,
    val callbackPort: Int? = null,
)

@Serializable
data class AgentLoginPoll(
    val status: AgentLoginStatus,
    val message: String? = null,
    val url: String? = null,
    val callbackPort: Int? = null,
    val code: String? = null,
)

data class BridgeEndpoint(
    val host: String = "127.0.0.1",
    val port: Int,
    val bearerToken: String,
)

sealed interface RuntimeState {
    data object Uninitialized : RuntimeState
    data class Provisioning(val progress: Float, val stage: String) : RuntimeState
    data object StartingBridge : RuntimeState
    data class Ready(val endpoint: BridgeEndpoint) : RuntimeState
    data class Degraded(val reason: String) : RuntimeState
    data object Stopped : RuntimeState
}
