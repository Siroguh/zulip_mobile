package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun RecentFilters(filter: RecentFilter, folders: List<ChannelFolder>, apply: (RecentFilter) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labels = listOfNotNull(
        when (filter.topics) {
            RecentTopics.Standard -> null
            RecentTopics.All -> stringResource(R.string.all_topics)
            RecentTopics.Followed -> stringResource(R.string.followed)
        },
        filter.folder?.let { folderLabel(it, folders) },
        if (!filter.includeDirect && filter.folder == null) stringResource(R.string.topics_only) else null,
        if (filter.unread) stringResource(R.string.unread) else null,
        if (filter.participated) stringResource(R.string.participated) else null,
    )
    FilterChip(selected = filter.active, onClick = { open = true }, label = {
        Text(if (labels.isEmpty()) stringResource(R.string.filters) else labels.joinToString(" · "),
            Modifier.widthIn(max = 190.dp), style = type.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    })
    if (!open) return
    var input by remember { mutableStateOf(filter) }
    AlertDialog(onDismissRequest = { open = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.recent_filters), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            TopicChoice(input.topics, RecentTopics.entries, { when (it) {
                RecentTopics.Standard -> R.string.standard_topics
                RecentTopics.All -> R.string.all_topics
                RecentTopics.Followed -> R.string.followed_topics
            } }) { input = input.copy(topics = it) }
            if (folders.isNotEmpty() || input.folder != null) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    ActionButton(stringResource(R.string.folder_label, folderLabel(input.folder, folders)), secondary = true) { menu = true }
                    DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
                        for (choice in listOf(null, RecentFolder(null)) + folders.map { RecentFolder(it.id) }) {
                            DropdownMenuItem(text = { Text(folderLabel(choice, folders)) },
                                modifier = Modifier.semantics { selected = choice == input.folder },
                                onClick = { menu = false; input = input.copy(folder = choice) })
                        }
                    }
                }
            }
            Option(input.includeDirect && input.folder == null, R.string.include_dms, input.folder == null) { input = input.copy(includeDirect = it) }
            Option(input.unread, R.string.unread, true) { input = input.copy(unread = it) }
            Option(input.participated, R.string.participated, true) { input = input.copy(participated = it) }
            Text(stringResource(R.string.recent_participation), style = type.bodySmall, color = palette.onSurfaceVariant)
            if (input.active) TextButton({ input = RecentFilter(query = filter.query) }) { Text(stringResource(R.string.reset_filters)) }
        } },
        confirmButton = { TextButton({ open = false; apply(input) }) { Text(stringResource(R.string.apply_filters)) } },
        dismissButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun folderLabel(folder: RecentFolder?, folders: List<ChannelFolder>) = when {
    folder == null -> stringResource(R.string.any_folder)
    folder.id == null -> stringResource(R.string.no_folder)
    else -> folders.find { it.id == folder.id }?.name ?: stringResource(R.string.unavailable_folder)
}
