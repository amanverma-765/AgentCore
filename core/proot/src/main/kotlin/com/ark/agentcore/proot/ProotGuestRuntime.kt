package com.ark.agentcore.proot

import android.content.Context
import android.os.PowerManager
import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.proot.BindMount
import com.ark.proot.ProotConfig
import com.ark.proot.ProotEngine
import com.ark.proot.ProotOrphanSweeper
import com.ark.proot.ProotTerminalSession
import com.ark.proot.ProotWakeGuard
import com.ark.proot.ProvisionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

internal class ProotGuestRuntime(
    private val context: Context,
    private val runtimeConfig: ProotRuntimeConfig,
    private val dispatchers: DispatcherProvider,
) : GuestRuntimePort {

    private val appContext = context.applicationContext
    private val wakeGuard = ProotWakeGuard(appContext)
    private val mutex = Mutex()

    private val _runtimeState = MutableStateFlow<RuntimeState>(RuntimeState.Uninitialized)
    override val runtimeState: StateFlow<RuntimeState> = _runtimeState.asStateFlow()

    private val _batteryOptimizationRecommended = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val batteryOptimizationRecommended: Flow<Unit> = _batteryOptimizationRecommended

    private var engine: ProotEngine? = null
    private var bridgeSession: ProotTerminalSession? = null
    private var activeEndpoint: BridgeEndpoint? = null

    override suspend fun ensureReady(): Result<BridgeEndpoint> = mutex.withLock {
        activeEndpoint?.let { ep ->
            if (isPortOpen(ep.host, ep.port)) {
                return@withLock Result.success(ep)
            }
        }

        return@withLock withContext(dispatchers.io) {
            runCatching {
                checkBatteryOptimization()
                val prootEngine = getOrCreateEngine()
                prootEngine.sessions.autoManageForegroundService = true
                prootEngine.ensureReady { prov ->
                    _runtimeState.value = prov.toRuntimeState()
                }

                _runtimeState.value = RuntimeState.StartingBridge
                val token = UUID.randomUUID().toString()
                val endpoint = startBridgeWithBackoff(prootEngine, runtimeConfig.bridgePort, token)
                wakeGuard.acquire()
                activeEndpoint = endpoint
                _runtimeState.value = RuntimeState.Ready(endpoint)
                endpoint
            }.onFailure { err ->
                _runtimeState.value = RuntimeState.Degraded(err.message ?: "PRoot startup failed")
            }
        }
    }

    override suspend fun stop() = mutex.withLock {
        withContext(dispatchers.io) {
            runCatching { bridgeSession?.close() }
            bridgeSession = null
            activeEndpoint = null
            runCatching { engine?.shutdownAll() }
            wakeGuard.release()
            _runtimeState.value = RuntimeState.Stopped
        }
    }

    override suspend fun runOrphanSweep() {
        withContext(dispatchers.io) {
            ProotOrphanSweeper.sweep()
        }
    }

    override suspend fun prepareOAuthProfileDir(
        harnessId: HarnessId,
        accountId: AccountId,
    ): Result<String> = withContext(dispatchers.io) {
        runCatching {
            val prootEngine = getOrCreateEngine()
            val guestRelative = "var/lib/agentcore/accounts/${harnessId.value}/${accountId.value}"
            val hostDir = File(prootEngine.rootfsDir, guestRelative)
            if (!hostDir.exists() && !hostDir.mkdirs()) {
                throw IllegalStateException("Failed to create OAuth profile dir: ${hostDir.absolutePath}")
            }
            "/$guestRelative"
        }
    }

    private fun getOrCreateEngine(): ProotEngine {
        engine?.let { return it }
        val nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir)
        val bridgeBin = File(nativeLibDir, "libagentcore_bridge.so")
        val extraBinds = if (bridgeBin.exists()) {
            listOf(BindMount(bridgeBin, "/usr/local/bin/agentcore-bridge"))
        } else {
            emptyList()
        }
        val prootConfig = ProotConfig(
            rootfsSource = runtimeConfig.rootfsSource,
            distroId = "ubuntu",
            extraBinds = extraBinds,
        )
        return ProotEngine(appContext, prootConfig).also { engine = it }
    }

    private suspend fun startBridgeWithBackoff(
        prootEngine: ProotEngine,
        port: Int,
        token: String,
    ): BridgeEndpoint {
        var lastError: Throwable? = null
        for (attempt in 0 until runtimeConfig.maxBridgeRestarts) {
            if (attempt > 0) {
                delay(500L * (1 shl (attempt - 1)))
            }
            try {
                bridgeSession?.close()
                val cmd = listOf(
                    "/usr/bin/env",
                    "AGENTCORE_BRIDGE_PORT=$port",
                    "AGENTCORE_BRIDGE_TOKEN=$token",
                    "/usr/local/bin/agentcore-bridge",
                )
                bridgeSession = prootEngine.openTerminal(command = cmd)
                if (waitForPort("127.0.0.1", port, timeoutMs = 5_000L)) {
                    return BridgeEndpoint(host = "127.0.0.1", port = port, bearerToken = token)
                }
                lastError = IllegalStateException("agentcore-bridge did not listen on 127.0.0.1:$port")
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Failed to start agentcore-bridge")
    }

    private suspend fun waitForPort(host: String, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isPortOpen(host, port)) return true
            delay(100L)
        }
        return false
    }

    private fun isPortOpen(host: String, port: Int): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 200)
                true
            }
        }.getOrDefault(false)

    private fun checkBatteryOptimization() {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (!pm.isIgnoringBatteryOptimizations(appContext.packageName)) {
            _batteryOptimizationRecommended.tryEmit(Unit)
        }
    }

    private fun ProvisionState.toRuntimeState(): RuntimeState = when (this) {
        ProvisionState.Checking -> RuntimeState.Provisioning(0.05f, "Checking rootfs")
        is ProvisionState.Downloading -> {
            val pct = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
            RuntimeState.Provisioning(pct * 0.7f, "Downloading rootfs")
        }
        ProvisionState.Verifying -> RuntimeState.Provisioning(0.75f, "Verifying SHA-256")
        ProvisionState.Extracting -> RuntimeState.Provisioning(0.85f, "Extracting Ubuntu rootfs")
        ProvisionState.Bootstrapping -> RuntimeState.Provisioning(0.95f, "Bootstrapping packages")
        is ProvisionState.Ready -> RuntimeState.StartingBridge
    }
}
