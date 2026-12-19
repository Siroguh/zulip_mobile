package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val CollectionKind.label get() = when (this) {
    CollectionKind.Drafts -> R.string.server_drafts
    CollectionKind.Snippets -> R.string.saved_snippets
}

@Composable
internal fun destinationLabel(to: Conversation?) = when (to) {
    is Conversation.Thread -> "#${to.channel.name} › ${to.displayTitle()}"
    is Conversation.Direct -> to.displayTitle()
    null -> stringResource(R.string.unaddressed)
}

@Composable
private fun SavedText.label() = when (this) {
    is SavedText.Snippet -> title
    is SavedText.Draft -> destinationLabel(to)
}

@Composable
internal fun LibraryDialog(library: Library, chat: Conversation?, draft: String) {
    val current by library.state.collectAsStateWithLifecycle()
    val state = current ?: return
    val features = LocalSavedFeatures.current
    var deleting by remember(state.kind, state.entries, state.busy) { mutableStateOf<SavedText?>(null) }
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.remove_saved), style = type.titleLarge) },
            text = { Text(selected.text, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton({ deleting = null; library.remove(selected) }) { Text(stringResource(R.string.delete), color = palette.error) } },
            dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val editing = state.editing
    AlertDialog(onDismissRequest = library::back, containerColor = palette.surface,
        title = { Text(stringResource(state.kind.label), style = type.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.problem?.let { ProblemText(it) }
                if (editing != null) {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) editor@{
                        if (!features.editable(editing)) {
                            Text(stringResource(R.string.saved_edit_unavailable), style = type.bodySmall, color = palette.error)
                            SelectionContainer {
                                Text("${editing.label()}\n${editing.text}", style = type.bodyMedium)
                            }
                            return@editor
                        }
                        if (editing is SavedText.Snippet) Field(editing.title, { library.edit(editing.copy(title = it)) },
                            stringResource(R.string.snippet_title), enabled = !state.busy)
                        else Text(editing.label(), style = type.titleSmall)
                        Field(editing.text, { value -> library.edit(when (editing) {
                            is SavedText.Draft -> editing.copy(text = value)
                            is SavedText.Snippet -> editing.copy(text = value)
                        }) }, stringResource(R.string.saved_content), maxLines = 10, enabled = !state.busy)
                    }
                } else if (!state.busy && state.entries.isEmpty() && state.problem == null) {
                    Text(stringResource(R.string.empty))
                } else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                    items(state.entries, key = { requireNotNull(it.id) }) { entry ->
                        Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                            Text(entry.label(), style = type.titleSmall, color = palette.onSurface)
                            if (entry is SavedText.Draft) Text(timeLabel(entry.timestamp, true), style = type.labelSmall)
                            Text(entry.text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val destination = (entry as? SavedText.Draft)?.to
                                if (chat != null || destination != null) {
                                    val open = destination != null && destination.key != chat?.key
                                    TextButton({ library.use(entry) }, enabled = !state.busy) {
                                        Text(stringResource(if (open) R.string.open_draft else R.string.insert))
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                if (features.editable(entry)) Tool(R.drawable.ms_edit_square, stringResource(R.string.edit)) { library.edit(entry) }
                                Tool(R.drawable.ms_close, stringResource(R.string.delete)) { if (!state.busy) deleting = entry }
                            }
                        }
                        HorizontalDivider(color = palette.outlineVariant)
                    }
                }
            }
        }, confirmButton = {
            when {
                editing != null -> TextButton(library::save, enabled = features.editable(editing) && !state.busy && editing.text.isNotBlank() &&
                    (editing !is SavedText.Snippet || editing.title.isNotBlank())) { Text(stringResource(R.string.save)) }
                state.problem != null -> TextButton(library::refresh) { Text(stringResource(R.string.refresh)) }
                else -> TextButton({ library.edit(when (state.kind) {
                    CollectionKind.Drafts -> SavedText.Draft(null, draft, chat, 0)
                    CollectionKind.Snippets -> SavedText.Snippet(null, draft, "")
                }) }, enabled = !state.busy) {
                    Text(stringResource(if (state.kind == CollectionKind.Drafts) R.string.new_draft else R.string.new_snippet))
                }
            }
        }, dismissButton = { TextButton(library::back) { Text(stringResource(if (editing == null) R.string.close else R.string.cancel)) } })
}
