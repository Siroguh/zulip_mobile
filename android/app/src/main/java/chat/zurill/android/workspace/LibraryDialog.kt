package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val CollectionKind.label get() = when (this) {
    CollectionKind.Drafts -> R.string.server_drafts
    CollectionKind.Snippets -> R.string.saved_snippets
}

@Composable
internal fun destinationLabel(to: Conversation?, labelBots: Boolean = false) = when (to) {
    is Conversation.Thread -> "#${to.channel.name} › ${to.displayTitle()}"
    is Conversation.Direct -> to.displayTitle(labelBots)
    null -> stringResource(R.string.unaddressed)
}

@Composable
private fun SavedText.label() = when (this) {
    is SavedText.Snippet -> title
    is SavedText.Draft -> destinationLabel(to)
}

@Composable
internal fun LibraryDialog(store: WorkspaceStore, library: Library, chat: Conversation?, draft: String, target: SnippetTarget? = null,
                          insert: (SavedText.Snippet) -> Unit = {}) {
    val current by library.state.collectAsStateWithLifecycle()
    val state = current ?: return
    if ((state.target == null) != (target == null) || state.target?.editing != target?.editing) return
    // If access to the underlying message expires, let an in-progress snippet edit
    // continue in the standalone library without an insertion destination.
    if (library === store.library) DisposableEffect(state.target) {
        onDispose { state.target?.let(library::detach) }
    }
    val snippets = state.kind == CollectionKind.Snippets
    var query by remember(state.kind) { mutableStateOf("") }
    val entries = remember(state.entries, query) { state.filtered(query) }
    val features = LocalSavedFeatures.current
    state.draftSelection?.let { selection ->
        DraftSelectionDialog(library, state, selection)
        return
    }
    var deleting by remember(state.kind, state.entries, state.busy) { mutableStateOf<SavedText?>(null) }
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.remove_saved), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(selected.label(), style = type.titleSmall)
                MarkdownReview(selected.text, destination = (selected as? SavedText.Draft)?.to ?: chat)
            } },
            confirmButton = { TextButton({ deleting = null; library.remove(selected) }) { Text(stringResource(R.string.delete), color = palette.error) } },
            dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val editing = state.editing
    AlertDialog(onDismissRequest = library::back, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(state.kind.label), Modifier.weight(1f), style = type.titleLarge)
            if (editing == null && !state.busy && state.problem == null)
                Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), library::refresh)
        } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.destinationNotice?.let { DraftDestinationStatus(it) }
                state.problem?.let { ProblemText(it) }
                if (editing != null) {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) editor@{
                        if (!features.editable(editing)) {
                            Text(stringResource(R.string.saved_edit_unavailable), style = type.bodySmall, color = palette.error)
                            Text(editing.label(), style = type.titleSmall)
                            MarkdownReview(editing.text, sourceToggle = true, destination = if (editing is SavedText.Draft) editing.to else chat)
                            return@editor
                        }
                        if (editing is SavedText.Snippet) {
                            Field(editing.title, { library.edit(editing.copy(title = it)) },
                                stringResource(R.string.snippet_title), enabled = !state.busy)
                            if (editing.titleLength > SNIPPET_TITLE_LIMIT) LengthError(SNIPPET_TITLE_LIMIT)
                            else MessageCounter(editing.titleLength, SNIPPET_TITLE_LIMIT)
                            Field(editing.text, { library.edit(editing.copy(text = it)) }, stringResource(R.string.saved_content),
                                maxLines = 10, enabled = !state.busy, textStyle = messageType.bodyLarge)
                            MessageCounter(editing.contentLength, features.messageLimit)
                            DraftPreview(editing.text, destination = chat)
                        } else if (editing is SavedText.Draft) {
                            Text(editing.label(), style = type.titleSmall)
                            library.composer?.let { SavedMessageInput(store, it, state.busy) }
                            DraftPreview(editing.text, destination = editing.to)
                        }
                    }
                } else {
                    if (!snippets && features.syncComposer && entries.isNotEmpty()) {
                        Text(stringResource(R.string.draft_sync_open_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    if (snippets && state.entries.isNotEmpty()) Field(query, { query = it }, stringResource(R.string.filter_snippets), icon = R.drawable.ms_search) {
                        if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                    }
                    RefreshList(Modifier.fillMaxWidth().heightIn(max = 440.dp), rememberLazyListState(), state.busy, library::refresh) {
                        if (!snippets) item { DraftSelectionActions(library, state) }
                        if (!state.busy && entries.isEmpty() && state.problem == null) item {
                            Text(stringResource(if (state.entries.isEmpty()) R.string.empty else R.string.no_matches))
                        }
                        items(entries, key = { requireNotNull(it.id) }) { entry ->
                            SavedRow(entry, state, library, chat, target, insert) { deleting = entry }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        }, confirmButton = {
            when {
                editing != null -> TextButton({ query = ""; library.save() }, enabled = features.canSave(editing) && !state.busy) {
                    Text(stringResource(R.string.save))
                }
                state.problem != null -> TextButton(library::refresh) { Text(stringResource(R.string.refresh)) }
                else -> TextButton({ library.edit(when (state.kind) {
                    CollectionKind.Drafts -> SavedText.Draft(null, draft, chat, 0)
                    CollectionKind.Snippets -> SavedText.Snippet(null, draft, "")
                }) }, enabled = !state.busy) {
                    Text(stringResource(if (state.kind == CollectionKind.Drafts) R.string.new_draft else R.string.new_snippet))
                }
            }
        }, dismissButton = { TextButton(library::back, enabled = state.destinationNotice != DraftDestinationNotice.Saving) {
            Text(stringResource(if (editing == null) R.string.close else R.string.cancel))
        } })
}

@Composable
private fun SavedRow(entry: SavedText, state: LibraryState, library: Library, chat: Conversation?,
                     target: SnippetTarget?, insert: (SavedText.Snippet) -> Unit, remove: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text(entry.label(), style = type.titleSmall, color = palette.onSurface)
        if (entry is SavedText.Draft) Text(timeLabel(entry.timestamp, true), style = type.labelSmall)
        MarkdownSummary(entry.text, destination = (entry as? SavedText.Draft)?.to ?: chat)
        if (entry is SavedText.Draft && LocalSavedFeatures.current.serverDrafts) {
            TextButton({ library.changeDestination(entry) }, enabled = !state.busy && state.problem == null) {
                Text(stringResource(R.string.change_destination))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (entry is SavedText.Snippet && target != null) {
                TextButton({ insert(entry) }, enabled = state.target == target && !state.busy && state.problem == null) {
                    Text(stringResource(if (target.editing == null) R.string.insert else R.string.attach_edit))
                }
            } else if (entry is SavedText.Draft && (chat != null || entry.to != null)) {
                val open = entry.to != null && (LocalSavedFeatures.current.syncComposer || entry.to?.key != chat?.key)
                TextButton({ library.use(entry) }, enabled = !state.busy && state.problem == null) {
                    Text(stringResource(if (open) R.string.open_draft else R.string.insert))
                }
            }
            Spacer(Modifier.weight(1f))
            if (LocalSavedFeatures.current.editable(entry)) Tool(R.drawable.ms_edit_square, stringResource(R.string.edit)) { library.edit(entry) }
            Tool(R.drawable.ms_close, stringResource(R.string.delete)) { if (!state.busy) remove() }
        }
    }
}
