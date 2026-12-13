package com.hyalos.player.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hyalos.player.kernel.shutdown
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.krystallos_ffi.ConnectRequest
import uniffi.krystallos_ffi.Kernel
import java.io.File
import java.util.UUID

/** Needs the emulator's writable media fixture. Only our fresh UUID directory is touched. */
@RunWith(AndroidJUnit4::class)
class SmbTransferTest {
    @Test fun moveFromDeviceToShare() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val local = File(context.cacheDir, "transfer-${UUID.randomUUID()}")
        check(local.mkdir())
        val kernel = Kernel()
        val nas = "smb://10.0.2.2/media"
        val operations = FileOperations { id ->
            val uri = if (id == "local") "file://${local.absolutePath}" else nas
            val session = kernel.connect(ConnectRequest(uri, null, null, null, false))
            FileOperations.OpenSession(KernelFileSession(session)) { session.shutdown() }
        }
        val root = "/${local.name}"
        val dest = RemoteItem("nas", root, local.name, true)
        val session = kernel.connect(ConnectRequest(nas, null, null, null, false))
        val share = KernelFileSession(session)
        val name = "样本.bin"
        val file = File(local, name)
        val item = RemoteItem("local", "/$name", name, false)
        val bytes = ByteArray(1_048_601) { (it % 251).toByte() }
        suspend fun verify(path: String, expected: ByteArray) {
            val read = readFileBytes(share, "$root/$path", bytes.size) as ReadResult.Bytes
            assertArrayEquals(expected, read.value)
        }
        suspend fun move(action: ConflictAction): OperationResult {
            val result = operations.moveInto(listOf(item), dest, resolve = { action })
            assertTrue(result.toString(), result.failures.isEmpty())
            return result
        }
        try {
            share.mkdir(root)
            try {
                file.writeText("old")
                assertEquals(1, move(ConflictAction.SKIP).succeeded)
                assertFalse(file.exists())
                file.writeBytes(bytes)
                assertEquals(listOf(name), move(ConflictAction.SKIP).conflicts)
                verify(name, "old".toByteArray())
                assertArrayEquals(bytes, file.readBytes())
                assertTrue(runCatching { move(ConflictAction.CANCEL) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                assertArrayEquals(bytes, file.readBytes())
                assertEquals(1, move(ConflictAction.KEEP_BOTH).succeeded)
                assertFalse(file.exists())
                verify("样本 (1).bin", bytes)
                verify(name, "old".toByteArray())
                file.writeBytes(bytes)
                assertEquals(1, move(ConflictAction.OVERWRITE).succeeded)
                verify(name, bytes)
                assertFalse(file.exists())
                val folder = File(local, "album")
                check(folder.mkdir())
                File(folder, "a").writeText("a")
                File(folder, "b").writeText("b")
                share.mkdir("$root/album")
                val existing = share.open("$root/album/a", WRITE_NEW)
                try {
                    assertEquals(8, existing.write(0uL, "existing".toByteArray()))
                    existing.flush()
                } finally {
                    existing.release()
                }
                val merged = operations.moveInto(
                    listOf(RemoteItem("local", "/album", "album", true)), dest,
                    resolve = { if (it.canMerge) ConflictAction.MERGE else ConflictAction.SKIP },
                )
                assertTrue(merged.toString(), merged.failures.isEmpty())
                assertEquals(1, merged.conflicts.size)
                assertTrue(File(folder, "a").exists())
                assertFalse(File(folder, "b").exists())
                verify("album/a", "existing".toByteArray())
                verify("album/b", "b".toByteArray())
                assertEquals(setOf("album", name, "样本 (1).bin"), share.list(root).map { it.name }.toSet())
            } finally {
                val cleanup = operations.delete(listOf(dest))
                assertTrue(cleanup.toString(), !cleanup.hasProblems)
            }
        } finally {
            session.shutdown()
            local.deleteRecursively()
        }
        Unit
    }
}
