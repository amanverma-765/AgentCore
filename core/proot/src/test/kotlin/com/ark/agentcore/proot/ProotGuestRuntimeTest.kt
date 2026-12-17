package com.ark.agentcore.proot

import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.RuntimeState
import com.ark.proot.RootfsSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

class ProotGuestRuntimeTest {

    private val testDispatchers = object : DispatcherProvider {
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private val testConfig = ProotRuntimeConfig(
        rootfsSource = RootfsSource.Remote("https://example.com/manifest.json"),
        bridgePort = 43210,
        maxBridgeRestarts = 3,
    )

    @Test
    fun `ensureReady provisions, starts bridge, acquires wake lock, and emits battery warning`() = runBlocking {
        val adapter = FakeGuestRuntimeAdapter(
            ignoringBattery = false,
            portOpenOnAttempt = 1,
        )
        val runtime = ProotGuestRuntime(
            adapter = adapter,
            runtimeConfig = testConfig,
            dispatchers = testDispatchers,
            portWaitTimeoutMs = 10L,
            retryBaseDelayMs = 0L,
        )

        val batteryWarning = async(start = CoroutineStart.UNDISPATCHED) {
            runtime.batteryOptimizationRecommended.first()
        }
        val endpoint = runtime.ensureReady().getOrThrow()
        assertEquals(43210, endpoint.port)
        assertTrue(adapter.wakeLockAcquired)
        assertTrue(runtime.runtimeState.value is RuntimeState.Ready)
        assertEquals(Unit, withTimeout(1_000) { batteryWarning.await() })

        // Reuses active endpoint when port remains open
        val second = runtime.ensureReady().getOrThrow()
        assertEquals(endpoint, second)
        assertEquals(1, adapter.openCalls)

        runtime.stop()
        assertTrue(adapter.wakeLockReleased)
        assertTrue(adapter.shutdownCalled)
        assertEquals(RuntimeState.Stopped, runtime.runtimeState.value)
    }

    @Test
    fun `ensureReady retries bridge startup and marks Degraded when restarts exhausted`() = runBlocking {
        val adapter = FakeGuestRuntimeAdapter(portOpenOnAttempt = 99)
        val runtime = ProotGuestRuntime(
            adapter = adapter,
            runtimeConfig = testConfig,
            dispatchers = testDispatchers,
            portWaitTimeoutMs = 5L,
            retryBaseDelayMs = 0L,
        )

        val res = runtime.ensureReady()
        assertTrue(res.isFailure)
        assertEquals(3, adapter.openCalls)
        assertTrue(runtime.runtimeState.value is RuntimeState.Degraded)
    }

    @Test
    fun `requireSafePathSegment rejects traversal and accepts valid ids`() {
        assertEquals("acc-1_ok", requireSafePathSegment("accountId", "acc-1_ok"))
        for (bad in listOf("", ".", "..", "../etc", "a/b", "a\\b")) {
            val res = runCatching { requireSafePathSegment("accountId", bad) }
            assertTrue("Expected failure for '$bad'", res.isFailure)
        }
    }
}

private class FakeGuestRuntimeAdapter(
    private val ignoringBattery: Boolean = true,
    private val portOpenOnAttempt: Int = 1,
) : GuestRuntimeAdapter {
    var openCalls = 0
    var wakeLockAcquired = false
    var wakeLockReleased = false
    var shutdownCalled = false

    override fun sweepOrphans() {}

    override suspend fun ensureProvisioned(onProgress: (RuntimeState) -> Unit) {
        onProgress(RuntimeState.Provisioning(0.5f, "Provisioning"))
    }

    override fun openBridgeTerminal(port: Int, token: String): Closeable {
        openCalls += 1
        return Closeable {}
    }

    override fun isPortOpen(host: String, port: Int): Boolean = openCalls >= portOpenOnAttempt

    override fun isIgnoringBatteryOptimizations(): Boolean = ignoringBattery

    override fun ensureOAuthProfileDir(harnessId: HarnessId, accountId: AccountId): String =
        "/var/lib/agentcore/accounts/${harnessId.value}/${accountId.value}"

    override fun acquireWakeLock() {
        wakeLockAcquired = true
    }

    override fun releaseWakeLock() {
        wakeLockReleased = true
    }

    override fun shutdownAll() {
        shutdownCalled = true
    }
}
