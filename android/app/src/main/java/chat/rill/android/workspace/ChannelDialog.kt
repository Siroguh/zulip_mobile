package chat.rill.android.workspace

import androidx.compose.foundation.clickable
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

@Composable
internal fun ChannelDialog(channels: Channels, me: Person, folders: List<ChannelFolder>, preferences: PreferenceState,
                           openFeed: (Channel) -> Unit) {
    val current by channels.state.collectAsStateWithLifecycle()
    val state = current ?: return
    val panel = state.panel
    val enabled = !state.busy
    if (panel is ChannelPanel.Edit) {
        EditChannel(panel, state, channels, folders)
        return
    }
    var archive by remember(panel) { mutableStateOf<Channel?>(null) }
    archive?.let { channel ->
        ArchiveConfirmation(channel, panel is ChannelPanel.Archived, { archive = null }) {
            archive = null
            channels.archive(channel)
        }
        return
    }
    var leaving by remember(panel) { mutableStateOf(false) }
    var selected by remember(panel) { mutableStateOf<Person?>(null) }
    val person = selected
    val title = when (panel) {
        is ChannelPanel.Loading -> "#${panel.channel.name}"
        is ChannelPanel.Options -> stringResource(R.string.channel_preferences)
        is ChannelPanel.Edit -> stringResource(R.string.edit_channel)
        is ChannelPanel.Email -> stringResource(R.string.channel_email)
        is ChannelPanel.Archived -> stringResource(R.string.archived_channels)
        is ChannelPanel.Browse -> stringResource(R.string.browse_channels)
        is ChannelPanel.Create -> stringResource(R.string.create_channel)
        is ChannelPanel.Details -> "#${panel.info.channel.name}"
        is ChannelPanel.Members -> stringResource(if (panel.adding) R.string.add_subscribers else R.string.subscribers)
    }
    if (leaving || person != null && panel is ChannelPanel.Members) {
        val adding = panel is ChannelPanel.Members && panel.adding
        val action = when {
            leaving -> R.string.leave_channel
            adding -> R.string.add_subscriber
            else -> R.string.remove_subscriber
        }
        fun dismiss() { leaving = false; selected = null }
        AlertDialog(onDismissRequest = ::dismiss, containerColor = palette.surface,
            title = { Text(stringResource(action), style = type.titleLarge) },
            text = {
                if (panel is ChannelPanel.Members && person != null) {
                    Text(stringResource(if (adding) R.string.add_to_channel else R.string.remove_from_channel,
                        person.name, panel.details.info.channel.name))
                } else Text(stringResource(R.string.confirm_leave, title))
            }, confirmButton = { TextButton({ dismiss(); channels.changeMembership(person) }, enabled = enabled) {
                Text(stringResource(action), color = if (adding) palette.primary else palette.error)
            } }, dismissButton = { TextButton(::dismiss) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            when (panel) {
                is ChannelPanel.Loading, is ChannelPanel.Edit -> Unit
                is ChannelPanel.Email -> {
                    Text("#${panel.details.info.channel.name}", style = type.titleSmall)
                    SelectionContainer { Text(panel.address, style = type.bodyMedium) }
                    Text(stringResource(R.string.channel_email_note), style = type.bodySmall)
                }
                is ChannelPanel.Options -> ChannelPreferences(panel, preferences, enabled, channels::editOptions)
                is ChannelPanel.Create -> ChannelEditor(panel.input, folders, enabled, channels::edit)
                is ChannelPanel.Details -> Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val info = panel.info
                    Text(stringResource(when {
                        info.webPublic -> R.string.web_public_channel
                        info.channel.private -> R.string.private_channel
                        else -> R.string.public_channel
                    }), style = type.titleSmall)
                    if (info.description.isNotBlank()) Text(info.description, style = type.bodyMedium)
                    folders.find { it.id == info.folder }?.let { Text(stringResource(R.string.folder_label, it.name), style = type.bodySmall) }
                    Text(stringResource(if (info.sharedHistory) R.string.shared_history else R.string.no_history), style = type.bodySmall)
                    if (panel.joined || !info.channel.private) ActionButton(stringResource(R.string.channel_feed), enabled, secondary = true) {
                        openFeed(info.channel)
                    }
                    ActionButton(stringResource(R.string.subscribers), enabled, secondary = true) { channels.members() }
                    if (panel.joined) {
                        ActionButton(stringResource(R.string.channel_email), enabled, secondary = true, onClick = channels::email)
                        ActionButton(stringResource(R.string.edit_channel), enabled, secondary = true) { channels.editChannel(info) }
                        TextButton({ archive = info.channel }, enabled = enabled) {
                            Text(stringResource(R.string.archive_channel), color = palette.error)
                        }
                    }
                }
                is ChannelPanel.Browse, is ChannelPanel.Archived -> {
                    var query by remember { mutableStateOf("") }
                    val available = if (panel is ChannelPanel.Browse) panel.available else (panel as ChannelPanel.Archived).items
                    if (panel is ChannelPanel.Browse) TextButton(channels::archived, enabled = enabled) {
                        Text(stringResource(R.string.archived_channels))
                    }
                    Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search)
                    val results = available.filter { it.channel.name.contains(query.trim(), true) || it.description.contains(query.trim(), true) }
                    if (enabled && results.isEmpty() && state.problem == null) Text(stringResource(R.string.no_matches))
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(results, key = { it.channel.id }) { info ->
                            Column(Modifier.fillMaxWidth().clickable(enabled) {
                                if (panel is ChannelPanel.Archived) archive = info.channel else channels.details(info.channel, joined = false)
                            }
                                .heightIn(min = 48.dp).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("#${info.channel.name}", style = type.titleSmall, color = palette.onSurface)
                                if (info.description.isNotBlank()) Text(info.description, style = type.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
                is ChannelPanel.Members -> {
                    var query by remember(panel.adding) { mutableStateOf("") }
                    Text("#${panel.details.info.channel.name}", style = type.titleSmall)
                    Field(query, { query = it }, stringResource(R.string.filter_people), icon = R.drawable.ms_search)
                    val results = panel.people.filter { it.name.contains(query.trim(), true) }
                    if (enabled && results.isEmpty()) Text(stringResource(R.string.no_matches))
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(results, key = { it.id }) { user ->
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(user.name, Modifier.weight(1f), style = type.bodyLarge)
                                if (panel.details.joined && user.id != me.id) Tool(
                                    if (panel.adding) R.drawable.ms_add else R.drawable.ms_close,
                                    stringResource(if (panel.adding) R.string.add_person else R.string.remove_person, user.name)
                                ) { if (enabled) selected = user }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        } }, confirmButton = {
            when (panel) {
                is ChannelPanel.Edit, is ChannelPanel.Email, is ChannelPanel.Archived -> Unit
                is ChannelPanel.Loading -> if (enabled) TextButton({
                    if (panel.options) channels.options(panel.channel) else channels.details(panel.channel, panel.joined)
                }) { Text(stringResource(R.string.retry)) }
                is ChannelPanel.Options -> TextButton(channels::saveOptions, enabled = enabled && panel.valid) {
                    Text(stringResource(R.string.save))
                }
                is ChannelPanel.Browse -> TextButton({ channels.edit(NewChannel()) }, enabled = enabled) {
                    Text(stringResource(R.string.create_channel))
                }
                is ChannelPanel.Create -> TextButton(channels::create, enabled = enabled && panel.input.name.isNotBlank()) {
                    Text(stringResource(R.string.create_channel))
                }
                is ChannelPanel.Details -> if (panel.joined) TextButton({ leaving = true }, enabled = enabled) {
                    Text(stringResource(R.string.leave_channel), color = palette.error)
                } else TextButton({ channels.changeMembership() }, enabled = enabled) { Text(stringResource(R.string.join_channel)) }
                is ChannelPanel.Members -> if (panel.details.joined) TextButton({ channels.members(!panel.adding) }, enabled = enabled) {
                    Text(stringResource(if (panel.adding) R.string.subscribers else R.string.add_subscribers))
                }
            }
        }, dismissButton = { TextButton(channels::back) {
            Text(stringResource(when {
                panel is ChannelPanel.Create || panel is ChannelPanel.Options -> R.string.cancel
                panel is ChannelPanel.Archived || panel is ChannelPanel.Email -> R.string.back
                panel is ChannelPanel.Members || panel is ChannelPanel.Details && !panel.joined -> R.string.back
                else -> R.string.close
            }))
        } })
}

@Composable
private fun ChannelEditor(input: NewChannel, folders: List<ChannelFolder>, enabled: Boolean, edit: (NewChannel) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(input.name, { edit(input.copy(name = it)) }, stringResource(R.string.channel_name), enabled = enabled)
        Field(input.description, { edit(input.copy(description = it)) }, stringResource(R.string.channel_description),
            maxLines = 5, enabled = enabled)
        FolderPicker(folders, input.folder, enabled) { edit(input.copy(folder = it)) }
        Option(input.private, R.string.private_channel, enabled) { edit(input.copy(private = it)) }
        if (input.private) Option(input.sharedHistory, R.string.shared_history, enabled) { edit(input.copy(sharedHistory = it)) }
        else Option(input.announce, R.string.announce_channel, enabled) { edit(input.copy(announce = it)) }
    }
}
