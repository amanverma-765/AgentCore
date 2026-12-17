package com.ark.agentcore.proot

import com.ark.proot.RootfsSource

data class ProotRuntimeConfig(
    val rootfsSource: RootfsSource,
    val bridgePort: Int = 43210,
    val maxBridgeRestarts: Int = 3,
)
