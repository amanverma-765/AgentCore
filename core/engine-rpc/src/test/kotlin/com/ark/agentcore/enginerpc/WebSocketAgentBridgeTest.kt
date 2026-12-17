package com.ark.agentcore.enginerpc

import com.ark.agentcore.domain.model.AgentEvent
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RequestId
import com.ark.agentcore.domain.model.StartTurnRequest
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.model.TurnId
import com.ark.agentcore.domain.model.UserInputAnswer
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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
            val endpoint = BridgeEndpoint(
                host = server.hostName,
                port = server.port,
                bearerToken = "secret-tok",
            )
            val bridge = WebSocketAgentBridge(ensureEndpoint = { Result.success(endpoint) })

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
            assertEquals("Bearer secret-tok", capturedAuth)

            val env = withTimeout(2_000) { firstEventDeferred.await() }
            assertEquals(ThreadId("th-1"), env.threadId)
            val delta = env.event as AgentEvent.TextDelta
            assertEquals("hello", delta.text)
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
            val bridge = WebSocketAgentBridge(
                ensureEndpoint = { Result.success(BridgeEndpoint(server.hostName, server.port, "tok")) },
            )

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
    fun `maps typed toolCall kind, toolResult diff, planUsage, contextUsage, and typed UserInputQuestion`() = runBlocking {
        val server = MockWebServer()
        var capturedRespondInput: String? = null
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when {
                            text.contains("\"session.run\"") -> {
                                webSocket.send("""{"jsonrpc":"2.0","id":1,"result":{"turnId":"turn-55"}}""")
                                webSocket.send(
                                    """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":1,"event":{"type":"toolCall","id":"c1","call":{"kind":"bash","command":"ls -la"}}}}""",
                                )
                                webSocket.send(
                                    """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":2,"event":{"type":"toolResult","id":"c1","isError":false,"output":"line1\n\"quoted\"","diff":{"path":"a.kt","oldText":"old","newText":"new"},"previewPaths":["a.kt"],"exitCode":0}}}""",
                                )
                                webSocket.send(
                                    """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":3,"event":{"type":"planUsage","windows":[{"label":"5h","usedFraction":0.25}],"planLabel":"pro"}}}""",
                                )
                                webSocket.send(
                                    """{"jsonrpc":"2.0","method":"session.event","params":{"threadId":"th-2","seq":4,"event":{"type":"contextUsage","tokens":1200,"window":200000}}}""",
                                )
                                webSocket.send(
                                    """{"jsonrpc":"2.0","method":"session.input_requested","params":{"threadId":"th-2","requestId":"req-9","questions":[{"id":"q1","header":"Approve edit","question":"Allow?","options":["Yes","No"]}]}}""",
                                )
                            }
                            text.contains("\"session.respondInput\"") -> {
                                capturedRespondInput = text
                                webSocket.send("""{"jsonrpc":"2.0","id":2,"result":{"ok":true}}""")
                            }
                        }
                    }
                },
            ),
        )
        server.start()

        try {
            val bridge = WebSocketAgentBridge(
                ensureEndpoint = { Result.success(BridgeEndpoint(server.hostName, server.port, "tok")) },
            )

            val eventsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                bridge.events.take(5).toList()
            }
            bridge.startTurn(
                StartTurnRequest(
                    threadId = ThreadId("th-2"),
                    harnessId = HarnessId.CLAUDE_CODE,
                    model = "claude-sonnet-4-5",
                    prompt = "Hi",
                    workingDir = "/root/ws",
                ),
            ).getOrThrow()

            val events = withTimeout(2_000) { eventsDeferred.await() }.map { it.event }
            val started = events[0] as AgentEvent.ToolCallStarted
            assertEquals("bash", started.toolKind)
            assertEquals("ls -la", started.title)

            val toolResult = events[1] as AgentEvent.ToolCallFinished
            assertEquals("line1\n\"quoted\"", toolResult.output)
            assertEquals("a.kt", toolResult.diff?.path)
            assertEquals(listOf("a.kt"), toolResult.previewPaths)
            assertEquals(0, toolResult.exitCode)

            val planUsage = events[2] as AgentEvent.PlanUsage
            assertEquals("pro", planUsage.planLabel)
            assertEquals(1, planUsage.windows.size)

            val ctxUsage = events[3] as AgentEvent.ContextUsage
            assertEquals(1200L, ctxUsage.tokens)

            val inputReq = events[4] as AgentEvent.InputRequested
            assertEquals(RequestId("req-9"), inputReq.requestId)
            assertEquals(1, inputReq.questions.size)
            assertTrue(inputReq.questions[0].isApproval)

            val respond = bridge.respondInput(
                ThreadId("th-2"),
                RequestId("req-9"),
                listOf(UserInputAnswer(questionId = "q1", labels = listOf("Yes"))),
            )
            assertTrue(respond.isSuccess)
            assertTrue(capturedRespondInput!!.contains("\"questionId\":\"q1\""))
        } finally {
            server.shutdown()
        }
    }
}
