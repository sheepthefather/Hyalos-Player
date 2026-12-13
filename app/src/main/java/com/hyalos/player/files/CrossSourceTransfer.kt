package com.hyalos.player.files

import com.hyalos.player.kernel.RemotePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.krystallos_ffi.EntryMetadata
import uniffi.krystallos_ffi.KernelException
import uniffi.krystallos_ffi.Kind
import java.io.IOException

enum class ConflictAction { SKIP, KEEP_BOTH, OVERWRITE, MERGE, CANCEL }

data class PasteConflict(val path: String, val isDirectory: Boolean, val existing: Kind) {
    val canMerge get() = isDirectory && existing == Kind.DIRECTORY
    val canOverwrite get() = !isDirectory && existing == Kind.FILE
}

typealias ConflictResolver = suspend (PasteConflict) -> ConflictAction

/** A move may only remove entries in the plan, never the result of a second listing. */
internal class CrossSourceTransfer(
    private val source: FileSession,
    private val destination: FileSession,
    private val resolve: ConflictResolver,
    private val onProgress: ((ULong, ULong) -> Unit)?,
) {
    private data class Step(
        val item: RemoteItem,
        val to: String,
        val original: EntryMetadata,
        val existing: EntryMetadata?,
        var delivered: EntryMetadata? = null,
    )

    private class Plan(val root: RemoteItem) {
        val steps = mutableListOf<Step>()
        val keepDirectories = mutableSetOf<String>()
    }

    private val result = OperationResult()
    private val reserved = mutableSetOf<String>()
    private var copied = 0uL

    suspend fun run(items: List<RemoteItem>, directory: String, move: Boolean): OperationResult {
        // Resolve every conflict before the first write. Cancelling a prompt leaves both ends alone.
        val plans = items.mapNotNull { item ->
            val plan = Plan(item)
            if (attempt(item) { prepare(plan, directory) }) plan else null
        }
        val total = plans.sumOf { plan -> plan.steps.sumOf { if (it.item.isDirectory) 0uL else it.original.len } }
        for (plan in plans) {
            attempt(plan.root) {
                for (step in plan.steps) {
                    currentCoroutineContext().ensureActive()
                    if (step.item.isDirectory) {
                        if (step.existing == null) destination.mkdir(step.to)
                    } else {
                        step.delivered = transferFile(
                            source, destination, step.item.path, step.to, step.original, step.existing,
                        ) { bytes ->
                            copied += bytes
                            onProgress?.invoke(copied, total)
                        }
                    }
                    if (!move) result.succeeded++
                }
                if (move) removeDelivered(plan)
            }
        }
        return result
    }

    private suspend fun attempt(root: RemoteItem, block: suspend () -> Unit): Boolean {
        try {
            currentCoroutineContext().ensureActive()
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result.recordFailure(root.path, e)
            result.retryItems += root
            return false
        }
    }

    private suspend fun prepare(plan: Plan, directory: String) {
        data class Pending(val item: RemoteItem, val parent: String, val parentExists: Boolean)
        val pending = ArrayDeque<Pending>()
        pending += Pending(plan.root, directory, true)
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (item, parent, parentExists) = pending.removeFirst()
            var to = RemotePath.join(parent, item.name)
            var existing = if (parentExists) destination.find(to) else null
            if (existing != null) {
                val conflict = PasteConflict(to, item.isDirectory, existing.kind)
                when (resolve(conflict)) {
                    ConflictAction.CANCEL -> throw CancellationException("Paste cancelled")
                    ConflictAction.SKIP -> {
                        result.recordConflict(if (item == plan.root) item.name else item.path)
                        plan.keepDirectories += RemotePath.ancestors(item.path)
                        continue
                    }
                    ConflictAction.MERGE -> require(conflict.canMerge)
                    ConflictAction.OVERWRITE -> require(conflict.canOverwrite)
                    ConflictAction.KEEP_BOTH -> {
                        to = availableName(parent, item)
                        existing = null
                    }
                }
            }
            if (!reserved.add(to)) throw DestinationExistsException(to)
            val original = source.stat(item.path)
            if (original.kind != (if (item.isDirectory) Kind.DIRECTORY else Kind.FILE)) {
                throw IOException("源文件类型已变化 ${item.path}")
            }
            plan.steps += Step(item, to, original, existing)
            if (item.isDirectory) {
                for (entry in source.list(item.path)) {
                    val path = RemotePath.join(item.path, entry.name)
                    val child = RemoteItem(item.serverId, path, entry.name, entry.isDirectory)
                    pending += Pending(child, to, existing != null)
                }
            }
        }
    }

    private suspend fun availableName(parent: String, item: RemoteItem): String {
        val name = item.name
        val dot = name.lastIndexOf('.').takeIf { it > 0 && !item.isDirectory } ?: name.length
        var index = 1
        while (true) {
            val candidate = RemotePath.join(parent, "${name.take(dot)} (${index++})${name.drop(dot)}")
            if (candidate !in reserved && destination.find(candidate) == null) return candidate
        }
    }

    private suspend fun removeDelivered(plan: Plan) {
        // All writes in this tree succeeded. Only rmdir can remove a directory, so late arrivals survive.
        for (step in plan.steps.asReversed()) {
            currentCoroutineContext().ensureActive()
            val path = step.item.path
            if (path in plan.keepDirectories) continue
            if (step.item.isDirectory) {
                if (destination.stat(step.to).kind != Kind.DIRECTORY) throw IOException("目标目录变化 ${step.to}")
                source.removeDir(path)
            } else {
                destination.checkFile(step.to, checkNotNull(step.delivered))
                source.checkFile(path, step.original)
                currentCoroutineContext().ensureActive()
                source.removeFile(path)
            }
            result.succeeded++
        }
    }
}

internal suspend fun FileSession.find(path: String): EntryMetadata? = try {
    stat(path)
} catch (_: KernelException.NotFound) {
    null
}

internal suspend fun FileSession.checkFile(path: String, expected: EntryMetadata) {
    val now = stat(path)
    if (now.kind != Kind.FILE || now.len != expected.len || now.modifiedMs != expected.modifiedMs) {
        throw IOException("文件已变化 $path")
    }
}
