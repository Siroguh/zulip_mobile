package chat.rill.android.workspace

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.launch

internal val BuiltInView.label get() = when (this) {
    BuiltInView.Inbox -> R.string.inbox
    BuiltInView.Recent -> R.string.recent
    BuiltInView.Feed -> R.string.combined_feed
    BuiltInView.Mentions -> R.string.mentions
    BuiltInView.Reactions -> R.string.received_reactions
    BuiltInView.Starred -> R.string.starred
    BuiltInView.Drafts -> R.string.local_drafts
    BuiltInView.Scheduled -> R.string.scheduled_messages
    BuiltInView.Reminders -> R.string.reminders
}

@Composable
private fun NavigationView.title(stars: Int? = null): String {
    if (builtIn == BuiltInView.Starred && stars != null) return stringResource(R.string.starred_total, stars)
    val destination = builtIn ?: return name ?: fragment
    return stringResource(destination.label)
}

@Composable
internal fun ViewShortcuts(state: ViewState, store: WorkspaceStore, counts: ViewCounters, stars: Int?, filter: @Composable () -> Unit) {
    val level = LocalSavedFeatures.current.level
    val pinned = remember(state.configured, level) { state.items.filter { it.pinned && it.available(level) && it.builtIn != BuiltInView.Recent }
        .sortedBy { it.builtIn != null } }
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { AssistChip(onClick = store.views::open, label = { Text(stringResource(R.string.views), style = type.labelMedium) },
            leadingIcon = { Symbol(R.drawable.ms_more_vert, Modifier.size(16.dp)) }) }
        item { filter() }
        items(pinned, key = { it.fragment }) { view ->
            val count = counts.count(view.builtIn)
            AssistChip(onClick = { store.openView(view) }, trailingIcon = if (count != null) {
                { UnreadCount(count) }
            } else null, label = {
                Text(view.title(stars), Modifier.widthIn(max = 200.dp), style = type.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            })
        }
    }
}

@Composable
internal fun ViewsDialog(state: ViewState, store: WorkspaceStore, counts: ViewCounters, stars: Int?) {
    val views = store.views
    val editor = state.editor
    if (editor != null) {
        ViewEditorDialog(state, editor, views)
        return
    }
    var filter by remember { mutableStateOf("") }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val level = LocalSavedFeatures.current.level
    val reminders = LocalSavedFeatures.current.available(ScheduleKind.Reminders)
    val matches = state.items.filter { (reminders || it.builtIn != BuiltInView.Reminders) &&
        (it.title().contains(filter.trim(), true) || it.query?.text?.contains(filter.trim(), true) == true) }
    AlertDialog(onDismissRequest = views::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.views), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(filter, { filter = it }, stringResource(R.string.filter_views), icon = R.drawable.ms_search)
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { problem -> Row(verticalAlignment = Alignment.CenterVertically) {
                ProblemText(problem, Modifier.weight(1f))
                TextButton(views::refresh) { Text(stringResource(R.string.retry)) }
            } }
            LazyColumn {
                if (matches.isEmpty()) item { Text(stringResource(R.string.no_matches), Modifier.padding(vertical = 14.dp)) }
                for (pinned in listOf(true, false)) {
                    val section = matches.filter { it.pinned == pinned }
                    if (section.isEmpty()) continue
                    item { Text(stringResource(if (pinned) R.string.pinned else R.string.more_views), Modifier.padding(vertical = 12.dp),
                        style = type.labelMedium, color = palette.onSurfaceVariant) }
                    items(section, key = { it.fragment }) { view ->
                        val title = view.title(stars)
                        val available = remember(view, level) { view.available(level) }
                        HorizontalDivider(color = palette.outlineVariant)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = available) { store.openView(view) }
                                .padding(vertical = 10.dp), verticalArrangement = Arrangement.Center) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(title, Modifier.weight(1f, fill = false), style = type.titleSmall)
                                    counts.count(view.builtIn)?.let { UnreadCount(it) }
                                }
                                if (view.builtIn == null) Text(view.query?.text ?: stringResource(R.string.unsupported_view),
                                    color = palette.onSurfaceVariant, style = type.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (!available && view.supported) Text(stringResource(R.string.search_unsupported_filter),
                                    color = palette.onSurfaceVariant, style = type.bodySmall)
                            }
                            val url = remember(store, view, level) { store.links.viewUrl(view) }
                            if (url != null) Tool(R.drawable.ms_link, stringResource(R.string.copy_view_link, title)) {
                                scope.launch {
                                    try { clipboard.copySensitive(url) }
                                    catch (_: RuntimeException) { Toast.makeText(context, R.string.copy_error, Toast.LENGTH_SHORT).show() }
                                }
                            }
                            if (state.configured != null && !state.loading) Tool(R.drawable.ms_edit_square,
                                stringResource(R.string.edit_named_view, title)) { views.edit(view.fragment) }
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(views::back) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun ViewEditorDialog(state: ViewState, edit: ViewEditor, views: NavigationViews) {
    val input = edit.input
    val builtIn = input.builtIn != null
    val removal = if (builtIn) R.string.reset_view else R.string.delete_view
    val title = when {
        edit.deleting -> removal
        edit.original == null && !builtIn -> R.string.save_view
        else -> R.string.edit_view
    }
    AlertDialog(onDismissRequest = views::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (edit.deleting) {
                Text(stringResource(if (builtIn) R.string.confirm_reset_view else R.string.confirm_delete_view, edit.original!!.title()))
            } else {
                if (builtIn) Text(input.title(), style = type.titleSmall) else {
                    Field(input.name.orEmpty(), { views.update(input.copy(name = it)) }, stringResource(R.string.view_name), enabled = !state.saving)
                    if (state.duplicate) Text(stringResource(R.string.duplicate_view), style = type.bodySmall, color = palette.error)
                    Text(input.query?.text ?: input.fragment, style = type.bodyMedium, color = palette.onSurfaceVariant)
                }
                Option(input.pinned, R.string.pin_view, !state.saving) { views.update(input.copy(pinned = it)) }
                if (edit.original != null) TextButton(views::confirmRemoval, enabled = !state.saving) {
                    Text(stringResource(removal), color = if (builtIn) palette.onSurface else palette.error)
                }
            }
        } }, confirmButton = { TextButton(views::save, enabled = state.valid) {
            Text(stringResource(if (edit.deleting) removal else R.string.save))
        } }, dismissButton = { TextButton(views::back, enabled = !state.saving) { Text(stringResource(R.string.cancel)) } })
}
