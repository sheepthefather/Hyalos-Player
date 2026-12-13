package com.hyalos.player.files

import com.hyalos.player.kernel.READ_ONLY
import com.hyalos.player.kernel.RemotePath
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.krystallos_ffi.EntryMetadata
import uniffi.krystallos_ffi.KernelException
import uniffi.krystallos_ffi.Kind
import java.io.IOException
import java.util.UUID

private const val CHUNK = 1 shl 20

internal suspend fun transferFile(
    source: FileSession,
    destination: FileSession,
    from: String,
    to: String,
    original: EntryMetadata,
    existing: EntryMetadata?,
    onBytes: (ULong) -> Unit,
): EntryMetadata {
    val temporary = "$to.hyalos-part"
    var created = false
    var published = false
    try {
        val input = source.open(from, READ_ONLY)
        try {
            val output = try {
                destination.open(temporary, WRITE_NEW)
            } catch (_: KernelException.AlreadyExists) {
                throw PartialFileInTheWayException(temporary)
            }
            created = true
            try {
                var offset = 0uL
                while (offset < original.len) {
                    currentCoroutineContext().ensureActive()
                    val chunk = input.read(offset, minOf(original.len - offset, CHUNK.toULong()).toInt())
                    if (chunk.isEmpty()) throw IOException("源文件提前结束 $from")
                    var sent = 0
                    while (sent < chunk.size) {
                        val bytes = if (sent == 0) chunk else chunk.copyOfRange(sent, chunk.size)
                        val n = output.write(offset, bytes)
                        if (n !in 1..bytes.size) throw IOException("写入不完整 $temporary")
                        offset += n.toULong()
                        sent += n
                        onBytes(n.toULong())
                    }
                }
                output.flush()
            } finally {
                withContext(NonCancellable) { output.release() }
            }
        } finally {
            withContext(NonCancellable) { input.release() }
        }
        source.checkFile(from, original)
        destination.verifySize(temporary, original.len)
        currentCoroutineContext().ensureActive()
        // SMB cannot rename over an existing file. Keep the old version until the new one is verified.
        return withContext(NonCancellable) {
            val backup = if (existing != null) {
                destination.checkFile(to, existing)
                val path = RemotePath.join(RemotePath.parent(to)!!, ".hyalos-old-${UUID.randomUUID()}")
                destination.rename(to, path)
                path
            } else null
            try {
                if (destination.find(to) != null) throw DestinationExistsException(to)
                destination.rename(temporary, to)
                published = true
                destination.verifySize(to, original.len)
            } catch (e: Exception) {
                if (backup != null) {
                    try {
                        if (destination.find(to) != null) throw DestinationExistsException(to)
                        destination.rename(backup, to)
                    } catch (_: Exception) {
                        throw IOException("替换失败，旧文件保留在 $backup", e)
                    }
                }
                throw e
            }.also {
                if (backup != null) {
                    try {
                        destination.removeFile(backup)
                    } catch (e: Exception) {
                        throw IOException("新文件已写入，旧文件保留在 $backup", e)
                    }
                }
            }
        }
    } finally {
        if (created && !published) withContext(NonCancellable) {
            // Only remove a temporary file created by this attempt.
            runCatching { destination.removeFile(temporary) }
        }
    }
}

private suspend fun FileSession.verifySize(path: String, size: ULong): EntryMetadata {
    val entry = stat(path)
    if (entry.kind != Kind.FILE || entry.len != size) throw IOException("目标文件大小不符 $path")
    return entry
}
