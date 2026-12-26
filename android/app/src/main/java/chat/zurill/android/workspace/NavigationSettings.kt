package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val Setting.ChannelView.label get() = when (this) {
    Setting.ChannelView.TopTopic -> R.string.top_topic
    Setting.ChannelView.TopUnread -> R.string.top_unread_topic
    Setting.ChannelView.Topics -> R.string.channel_topics
    Setting.ChannelView.Feed -> R.string.channel_feed
}

internal val Setting.TopicOrder.label get() = when (this) {
    Setting.TopicOrder.Recent -> R.string.topic_order_recent
    Setting.TopicOrder.ResolvedLast -> R.string.topic_order_resolved_last
}

internal val Setting.ChannelCounts.label get() = when (this) {
    Setting.ChannelCounts.All -> R.string.count_all_channels
    Setting.ChannelCounts.Unmuted -> R.string.count_unmuted_channels
    Setting.ChannelCounts.None -> R.string.count_no_channels
}

internal val Setting.Read.label get() = when (this) {
    Setting.Read.Always -> R.string.policy_always
    Setting.Read.Conversations -> R.string.conversations_only
    Setting.Read.Never -> R.string.policy_never
}

private val Landing.label get() = when (this) {
    Landing.Unread -> R.string.first_unread
    Landing.Conversations -> R.string.first_unread_conversations
    Landing.Newest -> R.string.newest_message
}

internal val Setting.Home.label get() = when (this) {
    Setting.Home.Recent -> R.string.recent
    Setting.Home.Inbox -> R.string.inbox
    Setting.Home.Combined -> R.string.combined_feed
}

@Composable
internal fun NavigationSettings(state: PreferenceState, set: (Preference, Setting) -> Unit, reading: DeviceReading,
                                home: () -> Unit, close: () -> Unit) {
    val device by reading.state.collectAsStateWithLifecycle()
    val enabled = state.saving == null && !device.saving
    AlertDialog(onDismissRequest = { if (enabled) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.navigation_settings), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.home?.let { view ->
                SelectSetting(R.string.home_view, view, Setting.Home.entries, enabled, { stringResource(it.label) }) {
                    set(Preference.HomeView, it)
                }
                Text(stringResource(R.string.home_view_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                state.enabled(Preference.EscapeHome)?.let { escape ->
                    Option(escape, R.string.escape_home, enabled) { set(Preference.EscapeHome, Setting.Toggle(it)) }
                }
                if (state.failed == Preference.HomeView || state.failed == Preference.EscapeHome) state.problem?.let { ProblemText(it) }
                TextButton(home, enabled = enabled) { Text(stringResource(R.string.go_home)) }
                HorizontalDivider(color = palette.outlineVariant)
            }
            state.goToSent?.let { go ->
                Option(go, R.string.go_to_sent, enabled) { set(Preference.GoToSent, Setting.Toggle(it)) }
                Text(stringResource(R.string.go_to_sent_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (state.failed == Preference.GoToSent) state.problem?.let { ProblemText(it) }
            }
            state.channelCounts?.let { policy ->
                SelectSetting(R.string.channel_counts, policy, Setting.ChannelCounts.entries, enabled, { stringResource(it.label) }) {
                    set(Preference.ChannelCounts, it)
                }
                Text(stringResource(R.string.channel_counts_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (state.failed == Preference.ChannelCounts) state.problem?.let { ProblemText(it) }
            }
            state.showHomeCount?.let { show ->
                Option(show, R.string.show_home_count, enabled) { set(Preference.HomeCount, Setting.Toggle(it)) }
                Text(stringResource(R.string.home_count_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (state.failed == Preference.HomeCount) state.problem?.let { ProblemText(it) }
            }
            state.showStarCount?.let { show ->
                Option(show, R.string.starred_count, enabled) { set(Preference.StarCount, Setting.Toggle(it)) }
                if (state.failed == Preference.StarCount) state.problem?.let { ProblemText(it) }
                HorizontalDivider(color = palette.outlineVariant)
            }
            state.channelView?.takeIf { state.channelChoices.isNotEmpty() }?.let { view ->
                SelectSetting(R.string.channel_opens, view, state.channelChoices, enabled,
                    { stringResource(it.label) }) { set(Preference.ChannelView, it) }
                if (state.failed == Preference.ChannelView) state.problem?.let { ProblemText(it) }
                Text(stringResource(R.string.channel_opens_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(color = palette.outlineVariant)
            }
            state.topicOrder?.let { order ->
                SelectSetting(R.string.topic_order, order, Setting.TopicOrder.entries, enabled,
                    { stringResource(it.label) }) { set(Preference.TopicOrder, it) }
                if (state.failed == Preference.TopicOrder) state.problem?.let { ProblemText(it) }
                Text(stringResource(R.string.topic_order_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(color = palette.outlineVariant)
            }
            device.options?.let { options ->
                SelectSetting(R.string.open_feeds, options.landing, Landing.entries, enabled, { stringResource(it.label) }, reading::landAt)
                Text(stringResource(R.string.open_feeds_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(color = palette.outlineVariant)
                Option(options.inAppBrowser, R.string.in_app_browser, enabled, reading::inAppBrowser)
                Text(stringResource(R.string.in_app_browser_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(color = palette.outlineVariant)
            }
            Text(stringResource(R.string.read_on_scroll), style = type.titleMedium)
            Text(stringResource(R.string.read_on_scroll_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            device.policy?.let { policy ->
                SelectSetting(R.string.read_device, policy, Setting.Read.entries, enabled, { stringResource(it.label) }, reading::set)
            }
            if (device.problem != null) {
                Text(stringResource(R.string.device_setting_error), style = type.bodySmall, color = palette.error)
                if (device.policy == null) TextButton(reading::restore) { Text(stringResource(R.string.retry)) }
            }
            (state.values[Preference.WebRead] as? Setting.Read)?.let { policy ->
                HorizontalDivider(color = palette.outlineVariant)
                SelectSetting(R.string.read_web, policy, Setting.Read.entries, enabled, { stringResource(it.label) }) {
                    set(Preference.WebRead, it)
                }
                if (state.failed == Preference.WebRead) state.problem?.let { ProblemText(it) }
            }
        } }, confirmButton = { TextButton(close, enabled = enabled) { Text(stringResource(R.string.close)) } })
}
