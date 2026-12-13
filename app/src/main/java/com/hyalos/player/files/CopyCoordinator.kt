package com.hyalos.player.files

import android.content.Context
import com.hyalos.player.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** How far along a running copy is, and what to call it. */
data class CopyProgress(val label: String, val copied: ULong, val total: ULong) {

    /**
     * How much of the whole, or null while that is not yet known.
     *
     * Null rather than zero: a copy spends its first moments tallying what it is
     * about to move, and a bar sitting at nothing reads as "stuck" where a
     * spinner reads as "working". The notification shows one or the other.
     */
    val fraction: Float?
        get() = if (total > 0uL) (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
}

class ConflictPrompt(val conflict: PasteConflict) {
    internal val answer = CompletableDeferred<ConflictAction>()
    fun choose(action: ConflictAction) { answer.complete(action) }
}

class CopyOutcome(
    val mode: ClipboardMode,
    val target: RemoteItem,
    val result: OperationResult,
    val cancelled: Boolean = false,
)

/**
 * The copy that is running, if one is.
 *
 * Process-wide rather than per-screen, because the work outlives whatever
 * started it: a film copied between two NASes takes minutes, and in that time
 * the user may leave the folder, open the player, or turn the screen off —
 * none of which should end it, and the last of which puts this process in line
 * to be reclaimed. So the operation lives here, beside the clipboard, and
 * [CopyService] exists to keep the process alive while it runs.
 *
 * **One at a time.** Two copies interleaving on the same sessions would report
 * progress that belongs to neither, and the notification can only describe one
 * thing. A second request is refused rather than queued: the caller can say so,
 * and the user can try again in a moment.
 */
class CopyCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val files: FileOperations,
    private val clipboard: FileClipboard,
) {

    private val _progress = MutableStateFlow<CopyProgress?>(null)
    val progress: StateFlow<CopyProgress?> = _progress.asStateFlow()

    private val _prompt = MutableStateFlow<ConflictPrompt?>(null)
    val prompt = _prompt.asStateFlow()
    private val _outcome = MutableStateFlow<CopyOutcome?>(null)
    val outcome = _outcome.asStateFlow()

    private var job: Job? = null
    val busy: Boolean get() = _progress.value != null

    private suspend fun ask(conflict: PasteConflict): ConflictAction {
        val request = ConflictPrompt(conflict)
        _prompt.value = request
        try {
            return request.answer.await()
        } finally {
            _prompt.value = null
        }
    }

    fun start(content: ClipboardContent, target: RemoteItem, retry: Boolean = false): Boolean {
        if (busy) return false
        val moving = content.mode == ClipboardMode.CUT
        val label = context.getString(if (moving) R.string.move_label else R.string.copy_label, content.items.size)
        _outcome.value = null
        _progress.value = CopyProgress(label, 0uL, 0uL)
        try {
            CopyService.begin(context)
        } catch (e: Exception) {
            _outcome.value = failure(content, target, e)
            _progress.value = null
            return true
        }
        if (!retry) clipboard.consume()
        val task = scope.launch {
            val report = { copied: ULong, total: ULong -> _progress.value = CopyProgress(label, copied, total) }
            val outcome = try {
                val result = if (moving) {
                    files.moveInto(content.items, target, ::ask, report)
                } else {
                    files.copyInto(content.items, target, ::ask, report)
                }
                CopyOutcome(content.mode, target, result)
            } catch (e: CancellationException) {
                CopyOutcome(content.mode, target, OperationResult(), cancelled = true)
            } catch (e: Exception) {
                failure(content, target, e)
            }
            _outcome.value = outcome
        }
        job = task
        // Also runs if cancelled before the first dispatch. The service stops itself on null.
        task.invokeOnCompletion { cause ->
            if (cause is CancellationException && _outcome.value == null) {
                _outcome.value = CopyOutcome(content.mode, target, OperationResult(), cancelled = true)
            }
            _progress.value = null
        }
        return true
    }

    private fun failure(content: ClipboardContent, target: RemoteItem, cause: Exception): CopyOutcome {
        val result = OperationResult()
        for (item in content.items) result.recordFailure(item.path, cause)
        result.retryItems += content.items
        return CopyOutcome(content.mode, target, result)
    }

    fun dismiss(outcome: CopyOutcome) {
        _outcome.compareAndSet(outcome, null)
    }

    fun retry(outcome: CopyOutcome) {
        if (outcome === _outcome.value && outcome.result.retryItems.isNotEmpty()) {
            start(ClipboardContent(outcome.mode, outcome.result.retryItems), outcome.target, retry = true)
        }
    }

    fun cancel() { job?.cancel() }
}
