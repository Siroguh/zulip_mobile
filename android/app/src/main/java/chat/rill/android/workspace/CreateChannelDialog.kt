package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun CreateChannelDialog(panel: ChannelPanel.Create, state: ChannelState, channels: Channels, folders: List<ChannelFolder>) {
    val input = panel.input
    val choices = panel.choices
    val enabled = !state.busy
    val ready = enabled && choices?.valid(input) == true && (input.folder == null || folders.any { it.id == input.folder })
    var review by remember(panel) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    fun back() { if (review) review = false else channels.back() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (review) R.string.review_channel else R.string.create_channel), style = type.titleLarge) },
        text = {
            if (review) Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("#${input.name.trim()}", style = type.titleMedium)
                if (input.access == ChannelAccess.Web) Text(stringResource(R.string.confirm_web_access, input.name.trim()))
                if (input.defaultChannel) Text(stringResource(R.string.default_channels_note))
                if (input.defaultPush) Text(stringResource(R.string.enable_default_push_note))
                if (input.announce) Text(stringResource(R.string.announce_channel))
            } else Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.problem?.let { ProblemText(it) }
                if (choices == null) {
                    if (enabled && state.problem == null) Text(stringResource(R.string.channel_creation_unavailable))
                } else if (choices.access.isEmpty()) Text(stringResource(R.string.cannot_create_channel))
                else {
                    Field(input.name, { channels.edit(input.copy(name = it)) }, stringResource(R.string.channel_name), enabled = enabled)
                    if (input.nameLength > choices.nameLimit) LengthError(choices.nameLimit)
                    Field(input.description, { channels.edit(input.copy(description = it)) }, stringResource(R.string.channel_description),
                        maxLines = 5, enabled = enabled)
                    if (input.descriptionLength > choices.descriptionLimit) LengthError(choices.descriptionLimit)
                    FolderPicker(folders, input.folder, enabled) { channels.edit(input.copy(folder = it)) }
                    if (input.folder != null && folders.none { it.id == input.folder })
                        Text(stringResource(R.string.choose_another_folder), color = palette.error, style = type.bodySmall)
                    SelectSetting(R.string.channel_access, input.access, choices.access, enabled,
                        { stringResource(it.label) }) { channels.edit(input.withAccess(it)) }
                    if (input.access !in choices.access) Text(stringResource(R.string.choose_channel_access), color = palette.error)
                    if (choices.topics || input.topics != TopicPolicy.Inherit) {
                        val modes = if (choices.topics) TopicPolicy.entries else listOf(TopicPolicy.Inherit)
                        SelectSetting(R.string.channel_topics, input.topics, modes, enabled, { stringResource(it.label) }) {
                            channels.edit(input.copy(topics = it))
                        }
                        if (!choices.topics) Text(stringResource(R.string.reset_channel_topics), color = palette.error)
                    }
                    if (input.private) Option(input.sharedHistory, R.string.shared_history, enabled) { channels.edit(input.copy(sharedHistory = it)) }
                    else {
                        Option(input.announce, R.string.announce_channel, enabled) { channels.edit(input.copy(announce = it)) }
                        if (choices.defaults || input.defaultChannel) {
                            Option(input.defaultChannel, R.string.default_for_new_members, enabled) { channels.edit(input.copy(defaultChannel = it)) }
                            if (!choices.defaults) Text(stringResource(R.string.clear_default_channel), color = palette.error)
                        }
                    }
                    if (choices.defaultPush || input.defaultPush) {
                        Option(input.defaultPush, R.string.default_push, enabled) { channels.edit(input.copy(defaultPush = it)) }
                        if (!choices.defaultPush) Text(stringResource(R.string.clear_default_push), color = palette.error)
                    }
                }
            }
        }, confirmButton = {
            val focus = LocalFocusManager.current
            if (choices == null && state.problem != null) TextButton(channels::loadChoices) { Text(stringResource(R.string.retry)) }
            else if (!choices?.access.isNullOrEmpty()) TextButton({
                focus.clearFocus()
                if (input.review && !review) review = true else { review = false; channels.create() }
            }, enabled = ready) { Text(stringResource(if (input.review && !review) R.string.review_channel else R.string.create_channel)) }
        }, dismissButton = {
            TextButton(::back) { Text(stringResource(if (review) R.string.back else R.string.cancel)) }
        })
}

@Composable
private fun LengthError(limit: Int) {
    Text(stringResource(R.string.topic_too_long, limit), style = type.bodySmall, color = palette.error)
}
