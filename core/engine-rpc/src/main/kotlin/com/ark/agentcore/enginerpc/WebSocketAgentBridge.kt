package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.BridgeEventEnvelope
import com.ark.agentcore.domain.model.HarnessCapability
import com.ark.agentcore.domain.model.HarnessDescriptor
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.port.AgentBridgePort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import org.koin.dsl.module
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

val engineRpcModule = module {
    single<AgentBridgePort> { WebSocketAgentBridge() }
}

internal class WebSocketAgentBridge(
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val requestTimeoutMs: Long = 15_000L,
) : AgentBridgePort {

    private val _events = MutableSharedFlow<BridgeEventEnvelope>(extraBufferCapacity = 256)
    override val events: Flow<BridgeEventEnvelope> = _events

    private val nextId = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcInboundDto>>()
    private val activeThreads = ConcurrentHashMap.newKeySet<ThreadId>()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var connectedEndpoint: BridgeEndpoint? = null

    @Volatile
    private var intentionalDisconnect = false

    override suspend fun connect(endpoint: BridgeEndpoint): Result<Unit> {
        if (webSocket != null && connectedEndpoint == endpoint) {
            return Result.success(Unit)
        }
        disconnect()
        intentionalDisconnect = false

        val opened = CompletableDeferred<Result<Unit>>()
        val request = Request.Builder()
            .url("ws://${endpoint.host}:${endpoint.port}")
            .header("Authorization", "Bearer ${endpoint.bearerToken}")
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    connectedEndpoint = endpoint
                    opened.complete(Result.success(Unit))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleInbound(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!opened.isCompleted) {
                        opened.complete(Result.failure(t))
                    }
                    failAllPending(t)
                    if (!intentionalDisconnect) {
                        interruptActiveThreads()
                    }
                    this@WebSocketAgentBridge.webSocket = null
                    connectedEndpoint = null
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    failAllPending(IllegalStateException("WebSocket closing ($code): $reason"))
                    if (!intentionalDisconnect) {
                        interruptActiveThreads()
                    }
                    this@WebSocketAgentBridge.webSocket = null
                    connectedEndpoint = null
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    failAllPending(IllegalStateException("WebSocket closed ($code): $reason"))
                    if (!intentionalDisconnect) {
                        interruptActiveThreads()
                    }
                    this@WebSocketAgentBridge.webSocket = null
                    connectedEndpoint = null
                }
            },
        )
        webSocket = ws
        return withTimeout(requestTimeoutMs) { opened.await() }
    }

    override suspend fun disconnect() {
        intentionalDisconnect = true
        webSocket?.close(1000, "Client disconnect")
        webSocket = null
        connectedEndpoint = null
        activeThreads.clear()
        failAllPending(IllegalStateException("Disconnected"))
    }

    override suspend fun health(): Result<Boolean> =
        rpcCall("bridge.health", buildJsonObject {}).map { result ->
            result.jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }

    override suspend fun listHarnesses(): Result<List<HarnessDescriptor>> =
        rpcCall("harness.list", buildJsonObject {}).map { result ->
            val arr = result.jsonObject["harnesses"]?.jsonArray ?: return@map emptyList()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id
                val caps = buildSet {
                    add(HarnessCapability.STREAMING)
                    if (obj["supportsSteering"]?.jsonPrimitive?.booleanOrNull == true) {
                        add(HarnessCapability.STEER)
                    }
                    if (obj["supportsPlan"]?.jsonPrimitive?.booleanOrNull == true) {
                        add(HarnessCapability.PLANNING)
                    }
                }
                HarnessDescriptor(
                    id = HarnessId(id),
                    name = name,
                    capabilities = caps,
                    models = emptyList(),
                )
            }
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

    override suspend fun startTurn(request: StartTurnRequest): Result<TurnId> {
        val params = buildJsonObject {
            put("threadId", request.threadId.value)
            put("harnessId", request.harnessId.value)
            put("model", request.model)
            put("prompt", request.prompt)
            put("workingDir", request.workingDir)
            if (request.providerSessionId != null) {
                put("providerSessionId", request.providerSessionId)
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
        responseJson: String,
    ): Result<Unit> {
        val answers = runCatching { json.parseToJsonElement(responseJson) }
            .getOrElse { return Result.failure(it) }
        return rpcCall(
            "session.respondInput",
            buildJsonObject {
                put("threadId", threadId.value)
                put("requestId", requestId.value)
                put("answers", answers)
            },
        ).map { }
    }

    private suspend fun rpcCall(method: String, params: JsonElement): Result<JsonElement> {
        val ws = webSocket ?: return Result.failure(IllegalStateException("Not connected to bridge"))
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonRpcInboundDto>()
        pending[id] = deferred

        val payload = json.encodeToString(
            JsonRpcRequestDto.serializer(),
            JsonRpcRequestDto(id = id, method = method, params = params),
        )
        if (!ws.send(payload)) {
            pending.remove(id)
            return Result.failure(IllegalStateException("Failed to send WebSocket frame"))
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
                val questions = params["questions"]?.toString() ?: "[]"
                _events.tryEmit(
                    BridgeEventEnvelope(
                        threadId = threadId,
                        event = AgentEvent.InputRequested(
                            seq = 0L,
                            requestId = RequestId(requestId),
                            payloadJson = questions,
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
