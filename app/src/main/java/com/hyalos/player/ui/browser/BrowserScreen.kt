package com.hyalos.player.ui.browser

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hyalos.player.R
import com.hyalos.player.data.BrowserLayout
import com.hyalos.player.data.SortKey
import com.hyalos.player.files.openWith
import com.hyalos.player.kernel.RemotePath
import com.hyalos.player.ui.common.CenteredMessage
import com.hyalos.player.ui.common.EntryGrid
import com.hyalos.player.ui.common.EntryList
import com.hyalos.player.ui.common.EntryRow
import com.hyalos.player.ui.common.ErrorState
import com.hyalos.player.ui.common.InfoDialog
import com.hyalos.player.ui.common.sizeText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Above this, downloading a file just to open it is worth asking about first.
 *
 * A share's file has to come down before any viewer can read it; the local tab
 * does not, and the screen only asks when [BrowserViewModel.downloadsToOpen].
 */
private const val LARGE_OPEN_BYTES = 1L shl 30

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    viewModel: BrowserViewModel,
    onOpenDirectory: (path: String) -> Unit,
    onPlay: (path: String) -> Unit,
    onEditText: (path: String, readOnly: Boolean) -> Unit,
    onJumpTo: (path: String) -> Unit,
    // Null where there is nothing to go back to and no server to edit: the
    // local tab's root, which is the browser itself and belongs to no server.
    // Hiding an action that would do nothing beats leaving a button that
    // silently does nothing.
    onEditServer: (() -> Unit)?,
    onBack: (() -> Unit)?,
) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val noApp = stringResource(R.string.open_no_app)
    // A file too large to download without asking. Null while nothing is
    // waiting on the answer.
    var askingLarge by remember { mutableStateOf<BrowserItem?>(null) }
    val title = RemotePath.name(viewModel.path).ifEmpty { viewModel.serverName }
    val layout by viewModel.layout.collectAsStateWithLifecycle()
    val sortKey by viewModel.sortKey.collectAsStateWithLifecycle()
    val sortAscending by viewModel.sortAscending.collectAsStateWithLifecycle()
    val clipboard by viewModel.clipboard.collectAsStateWithLifecycle()
    val grid = layout == BrowserLayout.GRID
    val searching by viewModel.searching.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val regexSearch by viewModel.regexSearch.collectAsStateWithLifecycle()
    val search by viewModel.search.collectAsStateWithLifecycle()

    // While something is selected, back means "leave selection mode". Without
    // this it climbs out of the directory instead, taking the selection with it
    // — which reads as having lost it, or worse, as having done something.
    BackHandler(enabled = viewModel.selecting) { viewModel.clearSelection() }

    // Dialogs and the progress indicator live here rather than in the listing,
    // so they survive a refresh that replaces every item.
    RenameDialog(viewModel)
    DeleteDialog(viewModel)
    BrowserInfoDialog(viewModel)
    BusyDialog(viewModel.busy)
    OpenProgressDialog(viewModel)
    LargeFileDialog(
        item = askingLarge,
        size = askingLarge?.size?.let { sizeText(context, it) }.orEmpty(),
        onDismiss = { askingLarge = null },
        onOpen = {
            askingLarge = null
            viewModel.openExternally(it)
        },
    )
    ReportSnackbar(viewModel, snackbar)
    TransferDialogs(viewModel.transfers, snackbar)
    PlaylistSnackbar(viewModel, snackbar)
    NoticeSnackbar(viewModel, snackbar)

    // A file the ViewModel prepared — downloaded from a share, or a local file
    // that needed no copy — is handed to the chooser here, where a Context is.
    // A chooser always resolves, so `openWith` checks for a handler itself and
    // the refusal is shown as ordinary news.
    LaunchedEffect(viewModel.readyToOpen) {
        val file = viewModel.readyToOpen ?: return@LaunchedEffect
        // Clearing the state changes this effect's key, which cancels it at the
        // next suspension — so the message is shown on the screen's own scope.
        // `openWith` itself is not suspending, which is why the chooser still
        // appears; a snackbar shown here would be cancelled before it rendered.
        viewModel.consumeReadyToOpen()
        if (!openWith(context, file)) scope.launch { snackbar.showSnackbar(noApp) }
    }

    Scaffold(
        topBar = {
            Column {
                if (viewModel.selecting) {
                    SelectionBar(viewModel)
                } else {
                    if (searching) {
                        SearchField(
                            query = query,
                            regex = regexSearch,
                            broken = search is EntrySearch.Broken,
                            onQuery = viewModel::setQuery,
                            onToggleRegex = viewModel::toggleRegexSearch,
                            onClose = viewModel::closeSearch,
                        )
                    } else {
                    TopAppBar(
                        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        navigationIcon = {
                            onBack?.let {
                                IconButton(onClick = it) {
                                    Icon(
                                        painterResource(R.drawable.ic_arrow_back),
                                        stringResource(R.string.back),
                                    )
                                }
                            }
                        },
                        actions = {
                            if (clipboard != null) {
                                IconButton(onClick = viewModel::paste) {
                                    Icon(painterResource(R.drawable.ic_paste), stringResource(R.string.action_paste))
                                }
                            }
                            IconButton(onClick = viewModel::openSearch) {
                                Icon(
                                    painterResource(R.drawable.ic_search),
                                    stringResource(R.string.browser_search),
                                )
                            }
                            SortMenu(
                                key = sortKey,
                                ascending = sortAscending,
                                onPickKey = viewModel::setSortKey,
                                onPickDirection = viewModel::setSortAscending,
                            )
                            // The icon shows the view being switched *to*, which is
                            // what tapping it will do; the description says so in words.
                            IconButton(onClick = viewModel::toggleLayout) {
                                Icon(
                                    painterResource(if (grid) R.drawable.ic_view_list else R.drawable.ic_grid_view),
                                    stringResource(
                                        if (grid) R.string.browser_switch_to_list else R.string.browser_switch_to_grid,
                                    ),
                                )
                            }
                            IconButton(onClick = viewModel::refresh) {
                                Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh))
                            }
                        },
                    )
                    }
                    // Kept under both: a search narrows this directory, it does
                    // not move you out of it, and the row is how you can see
                    // which directory you are narrowing.
                    Breadcrumbs(viewModel.path, viewModel.serverName, onJumpTo)
                    CopyProgressRow(viewModel)
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { insets ->
        val modifier = Modifier.fillMaxSize().padding(insets)
        when (val state = viewModel.state) {
            BrowserViewModel.State.Loading -> Box(modifier, Alignment.Center) { CircularProgressIndicator() }
            is BrowserViewModel.State.Failed ->
                ErrorState(state.error, onRetry = viewModel::retry, onEditServer = onEditServer, modifier = modifier)
            is BrowserViewModel.State.Loaded -> PullToRefreshBox(
                isRefreshing = viewModel.refreshing,
                onRefresh = viewModel::refresh,
                modifier = modifier,
            ) {
                if (state.rows.isEmpty()) {
                    // Three different nothings, and they must not read the same.
                    // "This directory is empty" is wrong and misleading when the
                    // directory is full and the box is hiding all of it.
                    // Read once into a local: `search` is a delegated property,
                    // and a delegated property cannot be smart-cast.
                    val broken = search as? EntrySearch.Broken
                    when {
                        broken != null ->
                            CenteredMessage(stringResource(R.string.browser_search_invalid, broken.reason))
                        search.filtering -> CenteredMessage(stringResource(R.string.browser_search_no_matches))
                        else -> CenteredMessage(stringResource(R.string.browser_empty))
                    }
                } else {
                    // The rows carry only what the list draws; what an entry *is*
                    // — a folder, a film, something with no player — stays here,
                    // which is why the tap looks the item back up.
                    val byName = remember(state.items) { state.items.associateBy { it.name } }
                    val onClick: (EntryRow) -> Unit = { row ->
                        viewModel.onTap(row.id) {
                            val item = byName[row.id] ?: return@onTap
                            val path = RemotePath.join(viewModel.path, item.name)
                            when {
                                item.kind == BrowserItem.Kind.DIRECTORY -> onOpenDirectory(path)
                                item.playable -> onPlay(path)
                                // A text file opens here rather than in another
                                // app: the phone rarely has an editor worth
                                // leaving for, and this one saves back to the
                                // server. The check comes before the large-file
                                // question because the editor never downloads —
                                // it refuses anything over its own limit, and
                                // the refusal screen offers the download.
                                item.text -> onEditText(path, item.readOnly)
                                // Everything else is somebody else's file. A
                                // share's copy has to come down first, so a
                                // large one is a decision rather than a wait.
                                viewModel.downloadsToOpen &&
                                    (item.size ?: 0L) >= LARGE_OPEN_BYTES -> askingLarge = item
                                else -> viewModel.openExternally(item)
                            }
                        }
                    }
                    if (grid) {
                        EntryGrid(
                            items = state.rows,
                            loadThumbnail = viewModel::loadThumbnail,
                            selected = viewModel.selected,
                            onClick = onClick,
                            onLongClick = { viewModel.onLongPress(it.id) },
                        )
                    } else {
                        EntryList(
                            items = state.rows,
                            loadThumbnail = viewModel::loadThumbnail,
                            selected = viewModel.selected,
                            onClick = onClick,
                            onLongClick = { viewModel.onLongPress(it.id) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * The toolbar while items are selected.
 *
 * It **replaces** the normal one rather than appearing beside it: with items
 * checked, refresh, sort and the view toggle act on nothing the user is
 * looking at, and leaving them there would invite taps that quietly do nothing
 * to the selection.
 *
 * Rename is the one action that only means something for a single item, so it
 * is the one that can be unavailable — which is where "a menu for one item" and
 * "act on many" genuinely differ, and the reason one mode can serve both.
 */
/**
 * The bar that replaces the title while searching.
 *
 * The chip at the end is what makes the same characters mean two things: off,
 * "(1)" is a file name; on, it is a capture group. Spelled `.*` rather than drawn
 * as an icon because there is no icon for "read this as a pattern" that anyone
 * recognises, and a `FilterChip` rather than a tinted button because its
 * selected state is announced as well as coloured.
 *
 * The field takes focus as it appears — tapping the magnifier and then having to
 * tap again to type would be a bar that does not do what it looks like it does.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchField(
    query: String,
    regex: Boolean,
    broken: Boolean,
    onQuery: (String) -> Unit,
    onToggleRegex: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val regexLabel = stringResource(R.string.browser_search_regex)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp),
    ) {
        IconButton(onClick = onClose) {
            Icon(
                painterResource(R.drawable.ic_arrow_back),
                stringResource(R.string.browser_search_close),
            )
        }
        TextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            // Nothing else says a pattern will not compile: an empty list reads
            // as "no such file", so the tint is the only signal that the box,
            // and not the directory, is the problem. The reason itself goes
            // where the list would have been.
            isError = broken,
            placeholder = { Text(stringResource(R.string.browser_search_hint)) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            stringResource(R.string.browser_search_clear),
                        )
                    }
                }
            },
            // Flattened into the bar: a boxed field inside a title bar reads as
            // two bars stacked.
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                errorIndicatorColor = Color.Transparent,
            ),
            modifier = Modifier.weight(1f).focusRequester(focus),
        )
        FilterChip(
            selected = regex,
            onClick = onToggleRegex,
            label = { Text(".*") },
            modifier = Modifier.semantics { contentDescription = regexLabel },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(viewModel: BrowserViewModel) {
    val single = (viewModel.state as? BrowserViewModel.State.Loaded)
        ?.items
        ?.firstOrNull { it.name in viewModel.selected }
        ?.takeIf { viewModel.selected.size == 1 }

    TopAppBar(
        title = { Text(stringResource(R.string.selection_count, viewModel.selected.size)) },
        navigationIcon = {
            IconButton(onClick = viewModel::clearSelection) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.selection_close))
            }
        },
        actions = {
            // Copy and cut are one idea — the clipboard — and one icon's worth of
            // room.
            Box {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }) {
                    Icon(painterResource(R.drawable.ic_copy), stringResource(R.string.action_clipboard))
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    // With their icons: a menu of bare words reads as a list of
                    // settings, not as the two things the button above is.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_copy)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_copy), contentDescription = null) },
                        onClick = {
                            open = false
                            viewModel.copySelected()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_cut)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_cut), contentDescription = null) },
                        onClick = {
                            open = false
                            viewModel.cutSelected()
                        },
                    )
                }
            }
            IconButton(onClick = viewModel::addToPlaylist) {
                Icon(painterResource(R.drawable.ic_playlist), stringResource(R.string.action_add_to_playlist))
            }
            // Rename, info and delete sit behind one button.
            //
            // They were three icons, and with the two beside them they took 720
            // of the bar's 1080px and left the title 192 — less than "已选 1 项"
            // needs, so the one case that shows five icons was the one case whose
            // title wrapped. Exactly one file selected is both when the count is
            // least informative (the icons themselves already say "one") and when
            // it was breaking.
            //
            // Which of the three apply depends on the selection, so the menu is
            // built for it rather than fixed: two items for a single file, three
            // for a single playable one, and delete alone for a batch.
            Box {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }) {
                    Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more))
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    if (single != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_rename)) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
                            onClick = {
                                open = false
                                viewModel.startRename(single)
                            },
                        )
                        // Only for one that can be played: "what codec is this"
                        // is a question about media.
                        if (single.playable) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_info)) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_info), contentDescription = null) },
                                onClick = {
                                    open = false
                                    viewModel.showInfo(single)
                                },
                            )
                        }
                    }
                    // Last: the one destructive action stays at the bottom.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                        onClick = {
                            open = false
                            viewModel.askDelete()
                        },
                    )
                }
            }
        },
    )
}

/**
 * What the file says about itself, over what the listing already knew.
 *
 * Three shapes in one dialog, because they are the same dialog: reading (a
 * spinner — a header comes off the network), done, and done-but-the-header-
 * could-not-be-read. The last is not an empty dialog: the file's own lines cost
 * nothing and are still true, so they are shown with the failure above them and
 * a way to try again.
 */
/** Named apart from the shared dialog it calls, which it is not a variant of. */
@Composable
private fun BrowserInfoDialog(viewModel: BrowserViewModel) {
    val state = viewModel.info ?: return

    InfoDialog(
        title = stringResource(R.string.info_title),
        onDismiss = viewModel::dismissInfo,
        sections = (state as? BrowserViewModel.InfoState.Ready)?.sections.orEmpty(),
        reading = state is BrowserViewModel.InfoState.Reading,
        failed = (state as? BrowserViewModel.InfoState.Ready)?.failed == true,
        onRetry = viewModel::retryInfo,
    )
}

@Composable
private fun RenameDialog(viewModel: BrowserViewModel) {
    val item = viewModel.renaming ?: return
    var name by remember(item.name) { mutableStateOf(item.name) }

    AlertDialog(
        onDismissRequest = viewModel::cancelRename,
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.rename_field)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { viewModel.commitRename(name.trim()) },
                // An empty name is not a name; the server would reject it and
                // the error would be about the wrong thing.
                enabled = name.isNotBlank() && name.trim() != item.name,
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = viewModel::cancelRename) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun DeleteDialog(viewModel: BrowserViewModel) {
    val prompt = viewModel.deletePrompt ?: return
    AlertDialog(
        onDismissRequest = viewModel::cancelDelete,
        title = { Text(stringResource(R.string.delete_title)) },
        text = {
            // The count is the whole point: "delete Series 3" and "delete 47
            // items" are different decisions, and only one of them is informed.
            Text(
                stringResource(
                    if (prompt.truncated) R.string.delete_body_at_least else R.string.delete_body,
                    prompt.total,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = viewModel::confirmDelete) { Text(stringResource(R.string.action_delete)) }
        },
        dismissButton = {
            TextButton(onClick = viewModel::cancelDelete) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * Progress for the operation in flight.
 *
 * Indeterminate: per-item progress would need a callback interface across the
 * FFI, and a server-side copy of a large film finishes in seconds. A modal
 * dialog rather than a bar in the toolbar because the operations block the
 * directory from being used anyway.
 */
@Composable
private fun BusyDialog(operation: BrowserViewModel.Operation?) {
    val label = when (operation) {
        null -> return
        BrowserViewModel.Operation.RENAME -> R.string.busy_rename
        BrowserViewModel.Operation.DELETE -> R.string.busy_delete
        BrowserViewModel.Operation.COPY -> R.string.busy_copy
        BrowserViewModel.Operation.MOVE -> R.string.busy_move
    }
    AlertDialog(
        onDismissRequest = {},
        confirmButton = {},
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(stringResource(label))
            }
        },
    )
}

/**
 * How far a file has got on its way to another app.
 *
 * Not dismissible by tapping outside or by back: the download is running, and a
 * dialog that can be waved away would leave it running invisibly. The way out is
 * the cancel button, and it stops the work.
 */
@Composable
private fun OpenProgressDialog(viewModel: BrowserViewModel) {
    val preparing = viewModel.preparing ?: return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.open_preparing, preparing.name)) },
        text = {
            Column {
                if (preparing.total > 0) {
                    val fraction = (preparing.done.toFloat() / preparing.total).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.open_progress, (fraction * 100).toInt()))
                } else {
                    // The server did not say how large it is.
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::cancelOpen) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * The one question a share's file can raise before it is downloaded: is this
 * worth the wait? A local file never asks — it is opened in place.
 */
@Composable
private fun LargeFileDialog(
    item: BrowserItem?,
    size: String,
    onDismiss: () -> Unit,
    onOpen: (BrowserItem) -> Unit,
) {
    val pending = item ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.open_large_title)) },
        text = { Text(stringResource(R.string.open_large_message, pending.name, size)) },
        confirmButton = {
            TextButton(onClick = { onOpen(pending) }) {
                Text(stringResource(R.string.open_anyway))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Reports what an operation managed, including the parts that did not. */
@Composable
private fun ReportSnackbar(viewModel: BrowserViewModel, host: SnackbarHostState) {
    val report = viewModel.report ?: return
    val text = report.text()
    LaunchedEffect(report) {
        host.showSnackbar(text)
        viewModel.dismissReport()
    }
}

/** Confirms an add to the playlist, including what did not go in. */
/**
 * A copy is running: say so, and how far along.
 *
 * Sits under the breadcrumbs rather than over the list, because the list stays
 * usable while a copy runs — the user may well be navigating to the folder they
 * meant to paste into. The notification carries the same information for when
 * the app is not on screen at all.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CopyProgressRow(viewModel: BrowserViewModel) {
    val progress by viewModel.copyProgress.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Keep the system prompt out of conflict resolution and short transfers.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val transferring = (progress?.copied ?: 0uL) > 0uL
    LaunchedEffect(transferring) {
        if (!transferring) return@LaunchedEffect
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect
        delay(2_000)
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val current = progress ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(current.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = viewModel.transfers::cancel) { Text(stringResource(R.string.cancel)) }
        }
        Spacer(Modifier.height(4.dp))
        val fraction = current.fraction
        if (fraction == null) {
            // Still counting what it is about to move. A bar at zero would read
            // as stalled; a spinner reads as working.
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun NoticeSnackbar(viewModel: BrowserViewModel, host: SnackbarHostState) {
    val notice = viewModel.notice ?: return
    LaunchedEffect(notice) {
        host.showSnackbar(notice)
        viewModel.dismissNotice()
    }
}

@Composable
private fun PlaylistSnackbar(viewModel: BrowserViewModel, host: SnackbarHostState) {
    val notice = viewModel.playlistNotice ?: return
    val text = when {
        notice.added == 0 -> stringResource(R.string.playlist_added_none)
        notice.skipped == 0 -> stringResource(R.string.playlist_added)
        else -> stringResource(R.string.playlist_added_some, notice.added, notice.skipped)
    }
    LaunchedEffect(notice) {
        host.showSnackbar(text)
        viewModel.dismissPlaylistNotice()
    }
}

@Composable
private fun BrowserViewModel.Report.text(): String {
    val base = stringResource(R.string.report_done, result.succeeded)
    val failed = if (result.failures.isEmpty()) "" else stringResource(R.string.report_failed, result.failures.size)
    val conflicts = if (result.conflicts.isEmpty()) "" else stringResource(R.string.report_conflicts, result.conflicts.size)
    return base + failed + conflicts
}

/**
 * Picks what a directory is ordered by, and which way.
 *
 * The two are one menu rather than two because they are one decision: "date,
 * newest first" is a single intent, and splitting it would mean dismissing one
 * menu to open another. A check mark on each row shows what is currently set,
 * so neither the key nor the direction has to be remembered.
 */
@Composable
private fun SortMenu(
    key: SortKey,
    ascending: Boolean,
    onPickKey: (SortKey) -> Unit,
    onPickDirection: (Boolean) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val keys = listOf(
        SortKey.NAME to R.string.sort_name,
        SortKey.DATE to R.string.sort_date,
        SortKey.SIZE to R.string.sort_size,
        SortKey.TYPE to R.string.sort_type,
    )

    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_sort), stringResource(R.string.browser_sort))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            keys.forEach { (option, label) ->
                MenuRow(
                    label = stringResource(label),
                    selected = option == key,
                    onClick = {
                        open = false
                        onPickKey(option)
                    },
                )
            }
            HorizontalDivider()
            MenuRow(
                label = stringResource(R.string.sort_ascending),
                selected = ascending,
                onClick = {
                    open = false
                    onPickDirection(true)
                },
            )
            MenuRow(
                label = stringResource(R.string.sort_descending),
                selected = !ascending,
                onClick = {
                    open = false
                    onPickDirection(false)
                },
            )
        }
    }
}

@Composable
private fun MenuRow(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        trailingIcon = {
            if (selected) {
                Icon(painterResource(R.drawable.ic_check), null, Modifier.size(20.dp))
            }
        },
        onClick = onClick,
    )
}

/** Every ancestor of [path], tappable. The root is labelled with the server's name. */
@Composable
private fun Breadcrumbs(path: String, serverName: String, onJumpTo: (String) -> Unit) {
    val ancestors = RemotePath.ancestors(path)
    val state = rememberLazyListState()
    // Keep the current directory in view when the trail is wider than the screen.
    LaunchedEffect(path) { state.scrollToItem(ancestors.lastIndex) }

    LazyRow(
        state = state,
        contentPadding = PaddingValues(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(ancestors) { index, ancestor ->
            if (index > 0) {
                Icon(
                    painterResource(R.drawable.ic_chevron_right),
                    null,
                    Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val current = index == ancestors.lastIndex
            val label = RemotePath.name(ancestor).ifEmpty {
                serverName.ifEmpty { stringResource(R.string.browser_root) }
            }
            TextButton(onClick = { onJumpTo(ancestor) }, enabled = !current) {
                Text(label, maxLines = 1)
            }
        }
    }
}

