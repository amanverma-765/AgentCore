package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnId
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSocketAgentBridgeTest {

    @Test
    fun `connects with bearer auth, calls session run, and receives streamed events`() = runBlocking {
        val server = MockWebServer()
        var capturedAuth: String? = null
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        capturedAuth = response.request.header("Authorization")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("\"session.run\"")) {
                            webSocket.send("""{"jsonrpc":"2.0","id":1,"result":{"turnId":"turn-42"}}""")
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-1","seq":1,"event":{"type":"textDelta","text":"hello"}}}""",
                            )
                        }
                    }
                },
            ),
        )
        server.start()

        try {
            val bridge = WebSocketAgentBridge()
            val endpoint = BridgeEndpoint(
                host = server.hostName,
                port = server.port,
                bearerToken = "secret-tok",
            )
            assertTrue(bridge.connect(endpoint).isSuccess)
            assertEquals("Bearer secret-tok", capturedAuth)

            val firstEventDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                bridge.events.first()
            }

            val turnResult = bridge.startTurn(
                StartTurnRequest(
                    threadId = ThreadId("th-1"),
                    harnessId = HarnessId("claude-code"),
                    model = "claude-sonnet-4-5",
                    prompt = "Hi",
                    workingDir = "/root/ws",
                ),
            )
            assertEquals(TurnId("turn-42"), turnResult.getOrThrow())

            val env = withTimeout(2_000) { firstEventDeferred.await() }
            assertEquals(ThreadId("th-1"), env.threadId)
            val delta = env.event as AgentEvent.TextDelta
            assertEquals("hello", delta.text)

            bridge.disconnect()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `emits TurnInterrupted for active turn on unexpected disconnect`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("\"session.run\"")) {
                            webSocket.send("""{"jsonrpc":"2.0","id":1,"result":{"turnId":"turn-99"}}""")
                            webSocket.close(1011, "bridge crashed")
                        }
                    }
                },
            ),
        )
        server.start()

        try {
            val bridge = WebSocketAgentBridge()
            bridge.connect(BridgeEndpoint(server.hostName, server.port, "tok")).getOrThrow()

            val interrupted = async(start = CoroutineStart.UNDISPATCHED) {
                bridge.events.first()
            }
            bridge.startTurn(
                StartTurnRequest(
                    threadId = ThreadId("th-crash"),
                    harnessId = HarnessId("claude-code"),
                    model = "claude-sonnet-4-5",
                    prompt = "Hi",
                    workingDir = "/root/ws",
                ),
            ).getOrThrow()

            val env = withTimeout(2_000) { interrupted.await() }
            assertEquals(ThreadId("th-crash"), env.threadId)
            assertTrue(env.event is AgentEvent.TurnInterrupted)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `maps plain text toolResult output as valid JSON, maps planUsage, and rejects invalid respondInput JSON`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("\"session.run\"")) {
                            webSocket.send("""{"jsonrpc":"2.0","id":1,"result":{"turnId":"turn-55"}}""")
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":1,"event":{"type":"toolResult","id":"c1","isError":false,"output":"line1\n\"quoted\""}}}""",
                            )
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":2,"event":{"type":"planUsage","windows":[],"planLabel":"pro"}}}""",
                            )
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"session.input_requested","params":{"threadId":"th-2","requestId":"req-9","questions":[]}}""",
                            )
                        }
                    }
                },
            ),
        )
        server.start()

        try {
            val bridge = WebSocketAgentBridge()
            bridge.connect(BridgeEndpoint(server.hostName, server.port, "tok")).getOrThrow()

            val eventsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                bridge.events.take(3).toList()
            }
            bridge.startTurn(
                StartTurnRequest(
                    threadId = ThreadId("th-2"),
                    harnessId = HarnessId("claude-code"),
                    model = "claude-sonnet-4-5",
                    prompt = "Hi",
                    workingDir = "/root/ws",
                ),
            ).getOrThrow()

            val events = withTimeout(2_000) { eventsDeferred.await() }.map { it.event }
            val toolResult = events[0] as AgentEvent.ToolCallFinished
            val parsed = Json.parseToJsonElement(toolResult.outputJson) as JsonPrimitive
            assertEquals("line1\n\"quoted\"", parsed.content)

            assertTrue(events[1] is AgentEvent.PlanUpdated)
            val inputReq = events[2] as AgentEvent.InputRequested
            assertEquals(RequestId("req-9"), inputReq.requestId)

            val badRespond = bridge.respondInput(ThreadId("th-2"), RequestId("req-9"), "{not-json")
            assertTrue(badRespond.isFailure)
        } finally {
            server.shutdown()
        }
    }
}
