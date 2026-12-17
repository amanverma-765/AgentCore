package com.ark.agentcore.enginerpc.di

import com.ark.agentcore.domain.port.AgentBridgePort
import com.ark.agentcore.enginerpc.WebSocketAgentBridge
import org.koin.dsl.module

val engineRpcModule = module {
    single<AgentBridgePort> { WebSocketAgentBridge() }
}
