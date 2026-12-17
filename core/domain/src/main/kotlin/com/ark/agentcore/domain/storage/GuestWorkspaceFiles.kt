package com.ark.agentcore.domain.storage

import com.ark.agentcore.domain.concurrency.DispatcherProvider
import com.ark.agentcore.domain.model.AccountId
import com.ark.agentcore.domain.model.HarnessId
import com.ark.agentcore.domain.model.ThreadId
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Manages guest-visible files staged inside the PRoot rootfs (attachments and OAuth profile dirs).
 */
class GuestWorkspaceFiles(
    private val rootfsDir: () -> File,
    private val dispatchers: DispatcherProvider,
) {
    suspend fun prepareOAuthProfileDir(
        harnessId: HarnessId,
        accountId: AccountId,
    ): Result<String> = withContext(dispatchers.io) {
        runCatching {
            val harnessSeg = requireSafePathSegment("harnessId", harnessId.value)
            val accountSeg = requireSafePathSegment("accountId", accountId.value)
            val guestRelative = "var/lib/agentcore/accounts/$harnessSeg/$accountSeg"
            val hostDir = File(rootfsDir(), guestRelative)
            if (!hostDir.exists() && !hostDir.mkdirs()) {
                throw IllegalStateException("Failed to create OAuth profile dir: ${hostDir.absolutePath}")
            }
            "/$guestRelative"
        }
    }

    suspend fun deleteOAuthProfileDir(
        harnessId: HarnessId,
        accountId: AccountId,
    ): Result<Unit> = withContext(dispatchers.io) {
        runCatching {
            val harnessSeg = requireSafePathSegment("harnessId", harnessId.value)
            val accountSeg = requireSafePathSegment("accountId", accountId.value)
            File(rootfsDir(), "var/lib/agentcore/accounts/$harnessSeg/$accountSeg").deleteRecursively()
            Unit
        }
    }

    suspend fun stageAttachment(
        threadId: ThreadId,
        fileName: String,
        openStream: () -> InputStream,
    ): Result<String> = withContext(dispatchers.io) {
        runCatching {
            val threadSeg = requireSafePathSegment("threadId", threadId.value)
            val safeName = requireSafePathSegment("fileName", fileName)
            val guestRelativeDir = "var/lib/agentcore/attachments/$threadSeg"
            val hostDir = File(rootfsDir(), guestRelativeDir)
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
            "/$guestRelativeDir/$stagedName"
        }
    }

    suspend fun deleteThreadAttachments(threadId: ThreadId): Result<Unit> = withContext(dispatchers.io) {
        runCatching {
            val threadSeg = requireSafePathSegment("threadId", threadId.value)
            File(rootfsDir(), "var/lib/agentcore/attachments/$threadSeg").deleteRecursively()
            Unit
        }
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
