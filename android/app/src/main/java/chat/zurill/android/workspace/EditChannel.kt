package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ArchiveConfirmation(channel: Channel, restore: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    val action = stringResource(if (restore) R.string.restore_channel else R.string.archive_channel)
    AlertDialog(onDismissRequest = dismiss, containerColor = palette.surface,
        title = { Text(action, style = type.titleLarge) },
        text = { Text(stringResource(if (restore) R.string.confirm_restore else R.string.confirm_archive, channel.name)) },
        confirmButton = { TextButton(confirm) { Text(action, color = if (restore) palette.primary else palette.error) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun <T> Choice(value: T, choices: Map<T, Int>, enabled: Boolean, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ActionButton(stringResource(choices.getValue(value)), enabled, secondary = true) { expanded = true }
        DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
            choices.forEach { (key, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { expanded = false; change(key) })
            }
        }
    }
}

internal val ChannelAccess.label get() = when (this) {
    ChannelAccess.Organization -> R.string.public_channel
    ChannelAccess.Private -> R.string.private_channel
    ChannelAccess.Web -> R.string.web_public_channel
}

internal val TopicPolicy.label get() = when (this) {
    TopicPolicy.Inherit -> R.string.organization_default
    TopicPolicy.AllowEmpty -> R.string.allow_empty
    TopicPolicy.RequireName -> R.string.topic_required
    TopicPolicy.GeneralOnly -> R.string.general_only
}

@Composable
internal fun EditChannel(panel: ChannelPanel.Edit, state: ChannelState, channels: Channels, folders: List<ChannelFolder>) {
    val input = panel.input
    val enabled = !state.busy
    var confirm by remember(input) { mutableStateOf(false) }
    if (confirm) {
        val warning = when (input.access) {
            ChannelAccess.Web -> R.string.confirm_web_access
            ChannelAccess.Organization -> R.string.confirm_public_access
            ChannelAccess.Private -> R.string.confirm_history_access
        }
        AlertDialog(onDismissRequest = { confirm = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.expand_access), style = type.titleLarge) },
            text = { Text(stringResource(warning, panel.original.channel.name)) },
            confirmButton = { TextButton({ confirm = false; channels.saveChannel() }) {
                Text(stringResource(R.string.save), color = palette.error)
            } }, dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.edit_channel), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            Field(input.channel.name, { channels.editChannel(input.copy(channel = input.channel.copy(name = it))) },
                stringResource(R.string.channel_name), enabled = enabled)
            if (panel.nameTooLong) LengthError(requireNotNull(panel.nameLimit))
            Field(input.description, { channels.editChannel(input.copy(description = it)) },
                stringResource(R.string.channel_description), maxLines = 5, enabled = enabled)
            if (panel.descriptionTooLong) LengthError(requireNotNull(panel.descriptionLimit))
            Text(stringResource(R.string.channel_description_tip), style = type.bodySmall)
            DraftPreview(input.description, widgets = false, images = false)
            FolderPicker(folders, input.folder, enabled) { channels.editChannel(input.copy(folder = it)) }
            if (!panel.joined) return@Column
            Text(stringResource(R.string.channel_access), style = type.titleSmall)
            val access = panel.editing.access
            Choice(input.access, access.associateWith { it.label }, enabled && access.size > 1) {
                if (input.access != it) channels.editChannel(input.withAccess(it).copy(
                    sharedHistory = it != ChannelAccess.Private || !panel.editing.protectedHistory))
            }
            if (input.channel.private) {
                Option(input.sharedHistory, R.string.shared_history, enabled && (panel.editing.protectedHistory || !panel.original.sharedHistory)) {
                    channels.editChannel(input.copy(sharedHistory = it))
                }
                if (!panel.editing.protectedHistory && panel.original.sharedHistory)
                    Text(stringResource(R.string.channel_rule_history_hint), style = type.bodySmall)
            }
            Text(stringResource(R.string.channel_topics), style = type.titleSmall)
            val topics = panel.editing.topicChoices(panel.original.topics)
            Choice(input.topics, topics.associateWith { it.label }, enabled && topics.size > 1) { channels.editChannel(input.copy(topics = it)) }
            if (panel.namedTopics && input.topics == TopicPolicy.GeneralOnly)
                Text(stringResource(R.string.channel_named_topics), color = palette.error, style = type.bodySmall)
        } }, confirmButton = { TextButton({
            if (input.broadensAccess(panel.original)) confirm = true else channels.saveChannel()
        }, enabled = enabled && panel.valid) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(channels::back, enabled = enabled) { Text(stringResource(R.string.cancel)) } })
}
