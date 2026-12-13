package com.hyalos.player.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hyalos.player.R
import com.hyalos.player.files.ConflictAction
import com.hyalos.player.files.CopyCoordinator

@Composable
internal fun TransferDialogs(transfers: CopyCoordinator, host: SnackbarHostState) {
    val prompt by transfers.prompt.collectAsStateWithLifecycle()
    val outcome by transfers.outcome.collectAsStateWithLifecycle()
    prompt?.let { request ->
        val conflict = request.conflict
        val cancel = { request.choose(ConflictAction.CANCEL) }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(R.string.paste_conflict)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(conflict.path)
                    TextButton(onClick = { request.choose(ConflictAction.SKIP) }) {
                        Text(stringResource(R.string.paste_skip))
                    }
                    TextButton(onClick = { request.choose(ConflictAction.KEEP_BOTH) }) {
                        Text(stringResource(R.string.paste_keep))
                    }
                    if (conflict.canMerge) {
                        TextButton(onClick = { request.choose(ConflictAction.MERGE) }) {
                            Text(stringResource(R.string.paste_merge))
                        }
                    }
                    if (conflict.canOverwrite) {
                        TextButton(onClick = { request.choose(ConflictAction.OVERWRITE) }) {
                            Text(stringResource(R.string.paste_overwrite), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.paste_cancel)) } },
        )
    }
    val finished = outcome ?: return
    val result = finished.result
    val summary = if (finished.cancelled) stringResource(R.string.paste_cancelled) else stringResource(
        R.string.paste_summary, result.succeeded, result.conflicts.size, result.failures.size,
    )
    val close = { transfers.dismiss(finished) }
    if (!result.hasProblems) {
        LaunchedEffect(finished) {
            host.showSnackbar(summary)
            close()
        }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.paste_result)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(summary)
                result.failures.forEach { failure ->
                    Text(failure.path)
                    val reason = failure.leftover?.let { stringResource(R.string.copy_leftover, it) } ?: failure.reason
                    Text(reason, color = MaterialTheme.colorScheme.error)
                }
                result.conflicts.forEach { Text(stringResource(R.string.paste_skipped, it)) }
            }
        },
        confirmButton = {
            if (result.retryItems.isNotEmpty()) {
                TextButton(onClick = { transfers.retry(finished) }) { Text(stringResource(R.string.paste_retry)) }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.paste_close)) } },
    )
}
