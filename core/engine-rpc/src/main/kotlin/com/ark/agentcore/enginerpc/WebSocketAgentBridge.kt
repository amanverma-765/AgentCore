package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.AgentLoginPoll
import com.ark.agentcore.domain.model.AgentLoginStart
import com.ark.agentcore.domain.model.ApprovalMode
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.BridgeEventEnvelope
import com.ark.agentcore.domain.model.GitHistoryPage
import com.ark.agentcore.domain.model.GitStatusResult
import com.ark.agentcore.domain.model.HarnessCommandsResult
import com.ark.agentcore.domain.model.HarnessDescriptor
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.McpServerConfig
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.UserInputAnswer
import com.ark.agentcore.domain.model.UserInputQuestion
import com.ark.agentcore.domain.model.Worktree
import com.ark.agentcore.domain.model.WorktreeSpec
import com.ark.agentcore.domain.port.AuthBridgePort
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.agentcore.domain.port.HarnessCatalogPort
import com.ark.agentcore.domain.port.TurnBridgePort
import com.ark.agentcore.domain.port.WorkspaceGitPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.koin.dsl.binds
import org.koin.dsl.module
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

val engineRpcModule = module {
    single {
        val runtime = get<GuestRuntimePort>()
        WebSocketAgentBridge(ensureEndpoint = { runtime.ensureReady() })
    } binds arrayOf(
        TurnBridgePort::class,
        HarnessCatalogPort::class,
        WorkspaceGitPort::class,
        AuthBridgePort::class,
    )
}

internal class WebSocketAgentBridge(
    private val ensureEndpoint: suspend () -> Result<BridgeEndpoint>,
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val requestTimeoutMs: Long = 15_000L,
) : TurnBridgePort, HarnessCatalogPort, WorkspaceGitPort, AuthBridgePort {

    private val _events = MutableSharedFlow<BridgeEventEnvelope>(extraBufferCapacity = 256)
    override val events: Flow<BridgeEventEnvelope> = _events

    private val connectMutex = Mutex()
    private val nextId = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcInboundDto>>()
    private val activeThreads = ConcurrentHashMap.newKeySet<ThreadId>()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var connectedEndpoint: BridgeEndpoint? = null

    private suspend fun ensureConnected(): Result<WebSocket> = connectMutex.withLock {
        val endpoint = ensureEndpoint().getOrElse { return Result.failure(it) }
        val existing = webSocket
        if (existing != null && connectedEndpoint == endpoint) {
            return Result.success(existing)
        }
        existing?.close(1000, "Reconnecting")
        webSocket = null
        connectedEndpoint = null
        failAllPending(IllegalStateException("Reconnecting"))

        val opened = CompletableDeferred<Result<WebSocket>>()
        val request = Request.Builder()
            .url("ws://${endpoint.host}:${endpoint.port}")
            .header("Authorization", "Bearer ${endpoint.bearerToken}")
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    connectedEndpoint = endpoint
                    opened.complete(Result.success(webSocket))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleInbound(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    handleSocketClosed(webSocket, t, opened)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    handleSocketClosed(webSocket, IllegalStateException("WebSocket closing ($code): $reason"), opened)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleSocketClosed(webSocket, IllegalStateException("WebSocket closed ($code): $reason"), opened)
                }
            },
        )
        webSocket = ws
        return withTimeout(requestTimeoutMs) { opened.await() }
    }

    private fun handleSocketClosed(
        socket: WebSocket,
        cause: Throwable,
        opened: CompletableDeferred<Result<WebSocket>>,
    ) {
        if (!opened.isCompleted) {
            opened.complete(Result.failure(cause))
        }
        if (webSocket === socket) {
            webSocket = null
            connectedEndpoint = null
        }
        failAllPending(cause)
        interruptActiveThreads()
    }

    override suspend fun health(): Result<Boolean> =
        rpcCall("bridge.health", buildJsonObject {}).map { result ->
            result.jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }

    override suspend fun listHarnesses(): Result<List<HarnessDescriptor>> =
        rpcCall("harness.list", buildJsonObject {}).map { result ->
            json.decodeFromJsonElement(HarnessListResponseDto.serializer(), result)
                .harnesses
                .map { it.toDomain() }
        }

    override suspend fun listModels(harnessId: HarnessId): Result<List<String>> =
        rpcCall(
            "harness.models",
            buildJsonObject { put("harnessId", harnessId.value) },
        ).map { result ->
            val arr = result.jsonObject["models"]?.jsonArray ?: return@map emptyList()
            arr.mapNotNull { el ->
                el.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    ?: el.jsonObject["name"]?.jsonPrimitive?.contentOrNull
            }
        }

    override suspend fun listCommands(
        harnessId: HarnessId,
        workingDir: String,
    ): Result<HarnessCommandsResult> =
        rpcCall(
            "harness.commands",
            buildJsonObject {
                put("harnessId", harnessId.value)
                put("cwd", workingDir)
            },
        ).map { result ->
            json.decodeFromJsonElement(HarnessCommandsResponseDto.serializer(), result).toDomain()
        }

    override suspend fun installHarness(harnessId: HarnessId): Result<Unit> =
        rpcCall(
            "harness.install",
            buildJsonObject { put("harnessId", harnessId.value) },
        ).map { }

    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> {
        val cfg = request.executionConfig
        val params = buildJsonObject {
            put("threadId", request.threadId.value)
            put("harness", request.harnessId.value)
            put("model", request.model)
            put("prompt", request.prompt)
            put("cwd", request.workingDir)
            put("sandbox", "danger-full-access")
            put("plan", cfg.planMode)
            put("access", cfg.approvalMode.wireValue)
            put("autoApprove", cfg.approvalMode != ApprovalMode.SUPERVISED)
            put("codeMode", cfg.codeMode)
            put("zeronMcpOnly", cfg.zeronMcpOnly)
            put("disableNativeSubagents", cfg.disableNativeSubagents)
            cfg.reasoningLevel?.let { put("reasoning", it.wireValue) }
            cfg.modelOptionsJson?.let { raw ->
                runCatching { json.parseToJsonElement(raw) }.getOrNull()?.let { put("modelOptions", it) }
            }
            if (request.providerSessionId != null) {
                put("resume", request.providerSessionId)
            }
            if (request.attachments.isNotEmpty()) {
                put("attachments", buildJsonArray { request.attachments.forEach { add(it) } })
            }
            if (request.worktree != null) {
                put("worktree", json.encodeToJsonElement(WorktreeSpec.serializer(), request.worktree!!))
            }
            if (request.systemInstructions != null) {
                put("systemInstructions", request.systemInstructions)
            }
            if (request.mcpServers.isNotEmpty()) {
                put("extraMcp", json.encodeToJsonElement(ListSerializer(McpServerConfig.serializer()), request.mcpServers))
            }
            put(
                "env",
                buildJsonObject {
                    request.env.forEach { (k, v) -> put(k, v) }
                },
            )
        }
        activeThreads.add(request.threadId)
        val result = rpcCall("session.run", params).map { res ->
            val turnId = res.jsonObject["turnId"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("Missing turnId in session.run response")
            TurnId(turnId)
        }
        if (result.isFailure) {
            activeThreads.remove(request.threadId)
        }
        return result
    }

    override suspend fun steerTurn(threadId: ThreadId, message: String): Result<Unit> =
        rpcCall(
            "session.steer",
            buildJsonObject {
                put("threadId", threadId.value)
                put("message", message)
            },
        ).map { }

    override suspend fun interruptTurn(threadId: ThreadId): Result<Unit> =
        rpcCall(
            "session.interrupt",
            buildJsonObject {
                put("threadId", threadId.value)
            },
        ).map { }

    override suspend fun respondInput(
        threadId: ThreadId,
        requestId: RequestId,
        answers: List<UserInputAnswer>,
    ): Result<Unit> {
        val answersEl = json.encodeToJsonElement(ListSerializer(UserInputAnswer.serializer()), answers)
        return rpcCall(
            "session.respondInput",
            buildJsonObject {
                put("threadId", threadId.value)
                put("requestId", requestId.value)
                put("answers", answersEl)
            },
        ).map { }
    }

    override suspend fun gitStatus(repoPath: String): Result<GitStatusResult> =
        rpcCall("git.status", buildJsonObject { put("repoPath", repoPath) }).map { result ->
            json.decodeFromJsonElement(GitStatusResult.serializer(), result)
        }

    override suspend fun gitDiff(repoPath: String, path: String?): Result<String> =
        rpcCall(
            "git.diff",
            buildJsonObject {
                put("repoPath", repoPath)
                if (path != null) put("path", path)
            },
        ).map { result ->
            result.jsonObject["diff"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }

    override suspend fun gitHistory(
        repoPath: String,
        limit: Int,
        cursor: Int?,
    ): Result<GitHistoryPage> =
        rpcCall(
            "git.history",
            buildJsonObject {
                put("repoPath", repoPath)
                put("limit", limit)
                if (cursor != null) put("cursor", cursor)
            },
        ).map { result ->
            json.decodeFromJsonElement(GitHistoryPage.serializer(), result)
        }

    override suspend fun worktreeCreate(spec: WorktreeSpec): Result<Worktree> =
        rpcCall(
            "git.worktreeCreate",
            json.encodeToJsonElement(WorktreeSpec.serializer(), spec),
        ).map { result ->
            json.decodeFromJsonElement(Worktree.serializer(), result)
        }

    override suspend fun worktreeDelete(repoPath: String, worktreePath: String): Result<Unit> =
        rpcCall(
            "git.worktreeDelete",
            buildJsonObject {
                put("repoPath", repoPath)
                put("worktreePath", worktreePath)
            },
        ).map { }

    override suspend fun worktreeList(repoPath: String): Result<List<Worktree>> =
        rpcCall("git.worktreeList", buildJsonObject { put("repoPath", repoPath) }).map { result ->
            val arr = result.jsonObject["worktrees"] ?: return@map emptyList()
            json.decodeFromJsonElement(ListSerializer(Worktree.serializer()), arr)
        }

    override suspend fun authStart(
        harnessId: HarnessId,
        accountId: AccountId,
        profileDir: String,
    ): Result<AgentLoginStart> =
        rpcCall(
            "auth.start",
            buildJsonObject {
                put("harnessId", harnessId.value)
                put("accountId", accountId.value)
                put("profileDir", profileDir)
            },
        ).map { result ->
            json.decodeFromJsonElement(AgentLoginStart.serializer(), result)
        }

    override suspend fun authPoll(loginId: String): Result<AgentLoginPoll> =
        rpcCall(
            "auth.poll",
            buildJsonObject { put("loginId", loginId) },
        ).map { result ->
            json.decodeFromJsonElement(AgentLoginPoll.serializer(), result)
        }

    override suspend fun authSubmitCode(loginId: String, code: String): Result<AgentLoginPoll> =
        rpcCall(
            "auth.submitCode",
            buildJsonObject {
                put("loginId", loginId)
                put("code", code)
            },
        ).map { result ->
            json.decodeFromJsonElement(AgentLoginPoll.serializer(), result)
        }

    override suspend fun authCancel(loginId: String): Result<Unit> =
        rpcCall(
            "auth.cancel",
            buildJsonObject { put("loginId", loginId) },
        ).map { }

    private suspend fun rpcCall(method: String, params: JsonElement): Result<JsonElement> {
        var ws = ensureConnected().getOrElse { return Result.failure(it) }
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonRpcInboundDto>()
        pending[id] = deferred

        val payload = json.encodeToString(
            JsonRpcRequestDto.serializer(),
            JsonRpcRequestDto(id = id, method = method, params = params),
        )
        if (!ws.send(payload)) {
            webSocket = null
            connectedEndpoint = null
            ws = ensureConnected().getOrElse {
                pending.remove(id)
                return Result.failure(it)
            }
            if (!ws.send(payload)) {
                pending.remove(id)
                return Result.failure(IllegalStateException("Failed to send WebSocket frame"))
            }
        }

        return try {
            val response = withTimeout(requestTimeoutMs) { deferred.await() }
            if (response.error != null) {
                Result.failure(IllegalStateException("RPC error ${response.error.code}: ${response.error.message}"))
            } else {
                Result.success(response.result ?: JsonPrimitive(true))
            }
        } catch (t: Throwable) {
            pending.remove(id)
            Result.failure(t)
        }
    }

    private fun handleInbound(text: String) {
        val dto = runCatching { json.decodeFromString(JsonRpcInboundDto.serializer(), text) }.getOrNull()
            ?: return
        if (dto.id != null) {
            pending.remove(dto.id)?.complete(dto)
            return
        }
        val params = dto.params?.jsonObject ?: return
        val threadIdStr = params["threadId"]?.jsonPrimitive?.contentOrNull ?: return
        val threadId = ThreadId(threadIdStr)
        when (dto.method) {
            "session.event" -> {
                val seq = params["seq"]?.jsonPrimitive?.longOrNull ?: 0L
                val eventObj = params["event"]?.jsonObject ?: return
                val metaObj = params["providerMeta"] as? JsonObject
                val mapped = AgentEventMapper.mapSessionEvent(seq, eventObj, metaObj) ?: return
                if (mapped is AgentEvent.TurnCompleted ||
                    mapped is AgentEvent.TurnFailed ||
                    mapped is AgentEvent.TurnInterrupted
                ) {
                    activeThreads.remove(threadId)
                }
                _events.tryEmit(BridgeEventEnvelope(threadId, mapped))
            }

            "session.input_requested" -> {
                val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
                val questionsEl = params["questions"] ?: return
                val questions = runCatching {
                    json.decodeFromJsonElement(ListSerializer(UserInputQuestion.serializer()), questionsEl)
                }.getOrDefault(emptyList())
                _events.tryEmit(
                    BridgeEventEnvelope(
                        threadId = threadId,
                        event = AgentEvent.InputRequested(
                            seq = 0L,
                            requestId = RequestId(requestId),
                            questions = questions,
                        ),
                    ),
                )
            }
        }
    }

    private fun interruptActiveThreads() {
        val threads = activeThreads.toList()
        activeThreads.clear()
        for (threadId in threads) {
            _events.tryEmit(BridgeEventEnvelope(threadId, AgentEvent.TurnInterrupted(seq = 0L)))
        }
    }

    private fun failAllPending(cause: Throwable) {
        val entries = pending.entries.toList()
        for ((id, deferred) in entries) {
            if (pending.remove(id, deferred)) {
                deferred.completeExceptionally(cause)
            }
        }
    }
}
