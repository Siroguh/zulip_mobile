package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun DraftSelectionActions(library: Library, state: LibraryState) {
    state.draftRemoval?.let { result ->
        val complete = result.confirmed == result.total
        Text(stringResource(if (complete) R.string.server_drafts_removed else R.string.server_drafts_partial,
            result.confirmed, result.total), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = type.bodySmall, color = if (complete) palette.onSurfaceVariant else palette.error)
    }
    if (state.entries.isNotEmpty() && state.problem == null) {
        TextButton({ library.selectDrafts(state, emptySet()) }, enabled = !state.busy) {
            Text(stringResource(R.string.select_drafts))
        }
    }
}

@Composable
internal fun DraftSelectionDialog(library: Library, state: LibraryState, selection: DraftSelection) {
    var review by remember(selection) { mutableStateOf(false) }
    val selected = selection.entries
    val confirming = review || selection.deleting
    val entries = remember(state.entries, confirming, selection) {
        if (confirming) selected.values.toList() else state.entries.filterIsInstance<SavedText.Draft>()
    }
    fun back() {
        if (review) review = false else library.back()
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(if (confirming) R.string.server_drafts_review else R.string.server_drafts), style = type.titleLarge) },
        text = {
            Column {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!confirming) Option(selected.size == entries.size, R.string.select_all_drafts, !state.busy) { all ->
                    library.selectDrafts(state, if (all) entries.mapNotNullTo(mutableSetOf()) { it.id } else emptySet())
                }
                key(confirming) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                        if (confirming) item {
                            Text(stringResource(if (selection.deleting) R.string.server_drafts_removing else R.string.server_drafts_warning),
                                style = type.bodyMedium)
                        }
                        items(entries, key = { requireNotNull(it.id) }) { entry ->
                            val id = requireNotNull(entry.id)
                            val checked = id in selected
                            val toggle = if (confirming) Modifier else Modifier.toggleable(checked, !state.busy, Role.Checkbox) { add ->
                                library.selectDrafts(state, if (add) selected.keys + id else selected.keys - id)
                            }
                            Row(Modifier.fillMaxWidth().then(toggle).heightIn(min = 48.dp).padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(destinationLabel(entry.to), style = type.titleSmall)
                                    Text(stringResource(R.string.server_draft_identity, id, timeLabel(entry.timestamp, true)), style = type.labelSmall)
                                    MarkdownReview(entry.text, lines = if (confirming) null else 4, destination = entry.to,
                                        sourceToggle = confirming)
                                }
                                if (!confirming) {
                                    Checkbox(checked, null, enabled = !state.busy)
                                    if (entry.text.isNotBlank()) PreviewAction(entry) {
                                        Text(destinationLabel(entry.to), style = type.titleSmall)
                                        MarkdownReview(entry.text, destination = entry.to, sourceToggle = true)
                                    }
                                }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        }, confirmButton = {
            if (!selection.deleting) TextButton({ if (review) library.removeDrafts(selection) else review = true },
                enabled = selected.isNotEmpty() && !state.busy,
                colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) {
                Text(stringResource(if (review) R.string.delete_selected_drafts else R.string.review_selected_drafts, selected.size))
            }
        }, dismissButton = { TextButton(::back) { Text(stringResource(R.string.cancel)) } })
}
