package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

private val Setting.ChannelView.label get() = when (this) {
    Setting.ChannelView.TopTopic -> R.string.top_topic
    Setting.ChannelView.TopUnread -> R.string.top_unread_topic
    Setting.ChannelView.Topics -> R.string.channel_topics
    Setting.ChannelView.Feed -> R.string.channel_feed
}

@Composable
internal fun NavigationSettings(state: PreferenceState, set: (Preference, Setting) -> Unit, close: () -> Unit) {
    val enabled = state.saving == null
    AlertDialog(onDismissRequest = { if (enabled) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.navigation_settings), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.channelView?.let { view ->
                SelectSetting(R.string.channel_opens, view, state.channelChoices, enabled,
                    { stringResource(it.label) }) { set(Preference.ChannelView, it) }
                if (state.failed == Preference.ChannelView) state.problem?.let { ProblemText(it) }
                Text(stringResource(R.string.channel_opens_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        } }, confirmButton = { TextButton(close, enabled = enabled) { Text(stringResource(R.string.close)) } })
}
