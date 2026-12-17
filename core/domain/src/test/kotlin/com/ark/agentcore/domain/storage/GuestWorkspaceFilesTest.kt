package com.ark.agentcore.domain.storage

import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.ThreadId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class GuestWorkspaceFilesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatchers = object : DispatcherProvider {
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
    }

    @Test
    fun `stageAttachment writes bytes under guest rootfs and deleteThreadAttachments removes them`() = runBlocking {
        val rootfs = tempFolder.newFolder("rootfs")
        val files = GuestWorkspaceFiles(rootfsDir = { rootfs }, dispatchers = testDispatchers)
        val payload = byteArrayOf(1, 2, 3, 4)

        val guestPath = files.stageAttachment(ThreadId("th-1"), "image.png") {
            ByteArrayInputStream(payload)
        }.getOrThrow()

        assertTrue(guestPath.startsWith("/var/lib/agentcore/attachments/th-1/"))
        assertTrue(guestPath.endsWith("-image.png"))

        val stagedFile = File(rootfs, guestPath.removePrefix("/"))
        assertTrue(stagedFile.exists())
        assertArrayEquals(payload, stagedFile.readBytes())

        files.deleteThreadAttachments(ThreadId("th-1")).getOrThrow()
        assertFalse(File(rootfs, "var/lib/agentcore/attachments/th-1").exists())
    }

    @Test
    fun `prepareOAuthProfileDir creates directory and deleteOAuthProfileDir removes it`() = runBlocking {
        val rootfs = tempFolder.newFolder("rootfs-oauth")
        val files = GuestWorkspaceFiles(rootfsDir = { rootfs }, dispatchers = testDispatchers)

        val guestPath = files.prepareOAuthProfileDir(HarnessId.CLAUDE_CODE, AccountId("acc-1")).getOrThrow()
        assertEquals("/var/lib/agentcore/accounts/claude-code/acc-1", guestPath)
        assertTrue(File(rootfs, guestPath.removePrefix("/")).isDirectory)

        files.deleteOAuthProfileDir(HarnessId.CLAUDE_CODE, AccountId("acc-1")).getOrThrow()
        assertFalse(File(rootfs, guestPath.removePrefix("/")).exists())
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
