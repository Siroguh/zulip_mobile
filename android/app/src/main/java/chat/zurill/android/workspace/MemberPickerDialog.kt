package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun MemberPickerDialog(picker: MemberPicker, panel: MemberPickerState, title: Int, note: String,
                                action: Int, accept: (MemberPickerState, Set<Long>) -> Unit, reviewing: Boolean = false,
                                subscribers: SubscriberDirectory? = null) {
    val source = panel.source
    val muted = LocalMutedUsers.current
    var filter by remember(picker) { mutableStateOf("") }
    val sources = remember(picker, filter.trim()) { LazyListState() }
    var query by remember(source) { mutableStateOf("") }
    val list = remember(source, query.trim()) { LazyListState() }
    var selected by remember(panel, muted) { mutableStateOf(emptySet<Long>()) }
    if (reviewing) return
    val people = remember(panel, query.trim(), muted, subscribers) { panel.matching(query, subscribers).filterNot { it.id in muted } }
    val rows = remember(panel.sources, filter.trim()) { panel.sources.filter { it.name.contains(filter.trim(), true) } }
    AlertDialog(onDismissRequest = picker::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(source?.name ?: stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (panel.problem != null) {
                ProblemText(requireNotNull(panel.problem))
                TextButton(picker::reload) { Text(stringResource(R.string.retry)) }
            } else if (source == null) {
                Field(filter, { filter = it }, stringResource(if (panel.groups) R.string.filter_groups else R.string.filter_channels), icon = R.drawable.ms_search) {
                    if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter = "" }
                }
                RefreshList(Modifier.fillMaxWidth(), sources, false, picker::reload) {
                    if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                    items(rows) { row ->
                        val detail = when (row) {
                            is MemberSource.Subscribers -> if (row.channel.private) stringResource(R.string.private_channel) else ""
                            is MemberSource.Group -> ""
                        }
                        GroupRow(row.name, detail) { picker.choose(row) }
                    }
                }
            } else {
                Text(note, style = type.bodySmall, color = palette.onSurfaceVariant)
                if (panel.people.isEmpty()) Text(stringResource(R.string.no_new_members))
                else {
                    val label = if (subscribers == null) R.string.find_user else R.string.find_subscriber
                    Field(query, { query = it }, stringResource(label), icon = R.drawable.ms_search) {
                        if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.member_selection, selected.size), Modifier.weight(1f), style = type.titleSmall)
                        val all = people.isNotEmpty() && people.all { it.id in selected }
                        TextButton({
                            val ids = people.mapTo(mutableSetOf()) { it.id }
                            selected = if (all) selected - ids else selected + ids
                        }, enabled = people.isNotEmpty()) {
                            Text(stringResource(when {
                                query.isBlank() -> if (all) R.string.clear_members else R.string.choose_all_members
                                else -> if (all) R.string.clear_matching_members else R.string.choose_matching_members
                            }))
                        }
                    }
                    LazyColumn(state = list) {
                        if (people.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                        items(people, key = Person::id) { person ->
                            val checked = person.id in selected
                            MemberChoice(person.displayName(), "#${person.id}", checked, true) {
                                selected = if (checked) selected - person.id else selected + person.id
                            }
                        }
                    }
                }
            }
        } }, confirmButton = {
            if (source != null && !panel.loading && panel.problem == null && panel.people.isNotEmpty()) {
                TextButton({ accept(panel, selected) }, enabled = selected.isNotEmpty()) { Text(stringResource(action)) }
            }
        }, dismissButton = { TextButton(picker::back) { Text(stringResource(R.string.back)) } })
}
