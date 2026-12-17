package com.ark.agentcore.proot

import android.content.Context
import android.os.PowerManager
import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.BridgeEndpoint
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RuntimeState
import com.ark.agentcore.domain.model.ThreadId
import com.ark.agentcore.domain.port.GuestRuntimePort
import com.ark.proot.BindMount
import com.ark.proot.ProotConfig
import com.ark.proot.ProotEngine
import com.ark.proot.ProotOrphanSweeper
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
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

internal interface GuestRuntimeAdapter {
    fun sweepOrphans()
    suspend fun ensureProvisioned(onProgress: (RuntimeState) -> Unit)
    fun openBridgeTerminal(port: Int, token: String): Closeable
    fun isPortOpen(host: String, port: Int): Boolean
    fun isIgnoringBatteryOptimizations(): Boolean
    fun ensureOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): String
    fun deleteOAuthProfileDir(harnessId: HarnessId, accountId: AccountId)
    fun stageAttachment(threadId: ThreadId, fileName: String, openStream: () -> InputStream): String
    fun deleteThreadAttachments(threadId: ThreadId)
    fun syncForegroundService(active: Boolean)
    fun acquireWakeLock()
    fun releaseWakeLock()
    fun shutdownAll()
}

internal class ProotGuestRuntime(
    private val adapter: GuestRuntimeAdapter,
    private val runtimeConfig: ProotRuntimeConfig,
    private val dispatchers: DispatcherProvider,
    private val portWaitTimeoutMs: Long = 5_000L,
    private val retryBaseDelayMs: Long = 500L,
) : GuestRuntimePort {

    private val mutex = Mutex()

    private val _runtimeState = MutableStateFlow<RuntimeState>(RuntimeState.Uninitialized)
    override val runtimeState: StateFlow<RuntimeState> = _runtimeState.asStateFlow()

    private val _batteryOptimizationRecommended = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val batteryOptimizationRecommended: Flow<Unit> = _batteryOptimizationRecommended

    private var bridgeSession: Closeable? = null
    private var activeEndpoint: BridgeEndpoint? = null

    override suspend fun ensureReady(): Result<BridgeEndpoint> = mutex.withLock {
        activeEndpoint?.let { ep ->
            if (adapter.isPortOpen(ep.host, ep.port)) {
                return@withLock Result.success(ep)
            }
        }

        return@withLock withContext(dispatchers.io) {
            runCatching {
                if (!adapter.isIgnoringBatteryOptimizations()) {
                    _batteryOptimizationRecommended.tryEmit(Unit)
                }
                adapter.ensureProvisioned { state ->
                    _runtimeState.value = state
                }

                activeEndpoint = null
                _runtimeState.value = RuntimeState.StartingBridge
                val token = UUID.randomUUID().toString()
                val endpoint = startBridgeWithBackoff(runtimeConfig.bridgePort, token)
                adapter.syncForegroundService(true)
                adapter.acquireWakeLock()
                activeEndpoint = endpoint
                _runtimeState.value = RuntimeState.Ready(endpoint)
                endpoint
            }.onFailure { err ->
                activeEndpoint = null
                adapter.syncForegroundService(false)
                _runtimeState.value = RuntimeState.Degraded(err.message ?: "PRoot startup failed")
            }
        }
    }

    override suspend fun stop() = mutex.withLock {
        withContext(dispatchers.io) {
            runCatching { bridgeSession?.close() }
            bridgeSession = null
            activeEndpoint = null
            runCatching { adapter.shutdownAll() }
            adapter.syncForegroundService(false)
            adapter.releaseWakeLock()
            _runtimeState.value = RuntimeState.Stopped
        }
    }

    override suspend fun runOrphanSweep() {
        withContext(dispatchers.io) {
            adapter.sweepOrphans()
        }
    }

    override suspend fun prepareOAuthProfileDir(
        harnessId: HarnessId,
        accountId: AccountId,
    ): Result<String> = withContext(dispatchers.io) {
        runCatching {
            adapter.ensureOAuthProfileDir(harnessId, accountId)
        }
    }

    override suspend fun deleteOAuthProfileDir(
        harnessId: HarnessId,
        accountId: AccountId,
    ): Result<Unit> = withContext(dispatchers.io) {
        runCatching {
            adapter.deleteOAuthProfileDir(harnessId, accountId)
        }
    }

    override suspend fun stageAttachment(
        threadId: ThreadId,
        fileName: String,
        openStream: () -> InputStream,
    ): Result<String> = withContext(dispatchers.io) {
        runCatching {
            adapter.stageAttachment(threadId, fileName, openStream)
        }
    }

    override suspend fun deleteThreadAttachments(threadId: ThreadId): Result<Unit> =
        withContext(dispatchers.io) {
            runCatching {
                adapter.deleteThreadAttachments(threadId)
            }
        }

    private suspend fun startBridgeWithBackoff(
        port: Int,
        token: String,
    ): BridgeEndpoint {
        var lastError: Throwable? = null
        for (attempt in 0 until runtimeConfig.maxBridgeRestarts) {
            if (attempt > 0 && retryBaseDelayMs > 0L) {
                delay(retryBaseDelayMs * (1 shl (attempt - 1)))
            }
            try {
                bridgeSession?.close()
                bridgeSession = adapter.openBridgeTerminal(port, token)
                if (waitForPort("127.0.0.1", port, timeoutMs = portWaitTimeoutMs)) {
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
            if (adapter.isPortOpen(host, port)) return true
            delay(50L)
        }
        return adapter.isPortOpen(host, port)
    }
}

private class AndroidProotAdapter(
    context: Context,
    private val runtimeConfig: ProotRuntimeConfig,
) : GuestRuntimeAdapter {

    private val appContext = context.applicationContext
    private val wakeGuard = ProotWakeGuard(appContext)
    private var engine: ProotEngine? = null

    override fun sweepOrphans() {
        ProotOrphanSweeper.sweep()
    }

    override suspend fun ensureProvisioned(onProgress: (RuntimeState) -> Unit) {
        val prootEngine = getOrCreateEngine()
        // ProotGuestRuntime owns foreground service lifetime across both the bridge and UI terminals.
        prootEngine.sessions.autoManageForegroundService = false
        prootEngine.ensureReady { prov ->
            onProgress(prov.toRuntimeState())
        }
    }

    override fun openBridgeTerminal(port: Int, token: String): Closeable {
        val prootEngine = getOrCreateEngine()
        val cmd = listOf(
            "/usr/bin/env",
            "AGENTCORE_BRIDGE_PORT=$port",
            "AGENTCORE_BRIDGE_TOKEN=$token",
            "/usr/local/bin/agentcore-bridge",
        )
        val session = prootEngine.openTerminal(command = cmd)
        return Closeable { session.close() }
    }

    override fun isPortOpen(host: String, port: Int): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 200)
                true
            }
        }.getOrDefault(false)

    override fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    override fun ensureOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): String {
        val harnessSeg = requireSafePathSegment("harnessId", harnessId.value)
        val accountSeg = requireSafePathSegment("accountId", accountId.value)
        val prootEngine = getOrCreateEngine()
        val guestRelative = "var/lib/agentcore/accounts/$harnessSeg/$accountSeg"
        val hostDir = File(prootEngine.rootfsDir, guestRelative)
        if (!hostDir.exists() && !hostDir.mkdirs()) {
            throw IllegalStateException("Failed to create OAuth profile dir: ${hostDir.absolutePath}")
        }
        return "/$guestRelative"
    }

    override fun deleteOAuthProfileDir(harnessId: HarnessId, accountId: AccountId) {
        val harnessSeg = requireSafePathSegment("harnessId", harnessId.value)
        val accountSeg = requireSafePathSegment("accountId", accountId.value)
        val prootEngine = getOrCreateEngine()
        File(prootEngine.rootfsDir, "var/lib/agentcore/accounts/$harnessSeg/$accountSeg").deleteRecursively()
    }

    override fun stageAttachment(
        threadId: ThreadId,
        fileName: String,
        openStream: () -> InputStream,
    ): String {
        val threadSeg = requireSafePathSegment("threadId", threadId.value)
        val safeName = requireSafePathSegment("fileName", fileName)
        val prootEngine = getOrCreateEngine()
        val guestRelativeDir = "var/lib/agentcore/attachments/$threadSeg"
        val hostDir = File(prootEngine.rootfsDir, guestRelativeDir)
        if (!hostDir.exists() && !hostDir.mkdirs()) {
            throw IllegalStateException("Failed to create attachments dir: ${hostDir.absolutePath}")
        }
        val stagedName = "${UUID.randomUUID()}-$safeName"
        val hostFile = File(hostDir, stagedName)
        openStream().use { input ->
            hostFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        return "/$guestRelativeDir/$stagedName"
    }

    override fun deleteThreadAttachments(threadId: ThreadId) {
        val threadSeg = requireSafePathSegment("threadId", threadId.value)
        val prootEngine = getOrCreateEngine()
        File(prootEngine.rootfsDir, "var/lib/agentcore/attachments/$threadSeg").deleteRecursively()
    }

    override fun syncForegroundService(active: Boolean) {
        val prootEngine = engine ?: return
        if (active) {
            prootEngine.sessions.syncForegroundService(
                enable = true,
                title = "AgentCore Runtime",
                text = "Agent bridge active",
            )
        } else {
            prootEngine.sessions.syncForegroundService(enable = false)
        }
    }

    override fun acquireWakeLock() {
        wakeGuard.acquire()
    }

    override fun releaseWakeLock() {
        wakeGuard.release()
    }

    override fun shutdownAll() {
        engine?.shutdownAll()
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

internal fun requireSafePathSegment(label: String, value: String): String {
    require(
        value.isNotEmpty() &&
            value != "." &&
            value != ".." &&
            !value.contains('/') &&
            !value.contains('\\') &&
            !value.contains('\u0000'),
    ) {
        "Unsafe $label path segment: $value"
    }
    return value
}

val prootModule = module {
    single<GuestRuntimePort> {
        val cfg: ProotRuntimeConfig = get()
        ProotGuestRuntime(
            adapter = AndroidProotAdapter(
                context = androidContext(),
                runtimeConfig = cfg,
            ),
            runtimeConfig = cfg,
            dispatchers = get(),
        )
    }
}
