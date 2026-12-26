package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import chat.zurill.core.Preference.*

internal class DefaultSection(val title: Int, val rows: Map<Preference, Int>)

internal val defaultSections = listOf(
    DefaultSection(R.string.navigation_settings, mapOf(
        HomeView to R.string.home_view, EscapeHome to R.string.escape_home, GoToSent to R.string.go_to_sent,
        ChannelView to R.string.channel_opens, TopicOrder to R.string.topic_order, WebRead to R.string.default_read_web,
        ChannelFolders to R.string.group_channels, InboxFolders to R.string.group_inbox, ChannelCounts to R.string.channel_counts,
        HomeCount to R.string.show_home_count, StarCount to R.string.starred_count,
    )),
    DefaultSection(R.string.default_messages, mapOf(
        EnterSends to R.string.enter_sends, EmojiSet to R.string.emoji_theme, Emoticons to R.string.translate_emoticons,
        ReactionNames to R.string.reaction_names, Clock24 to R.string.use_clock24, SuggestZone to R.string.suggest_zone,
        EmailVisibility to R.string.default_email_audience, HideAI to R.string.hide_ai, DraftSync to R.string.draft_sync,
    )),
    DefaultSection(R.string.web_appearance, webAppearance),
) + NotificationSection.entries.map {
    val rows = if (it == NotificationSection.Direct) it.rows + (PushWhileOnline to R.string.push_while_online) else it.rows
    DefaultSection(it.title, rows)
}

private class DefaultReview(val key: Preference, val label: Int, val value: Setting)

@Composable
internal fun NewUserDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val defaults = panel.newUsers
    val ready = !panel.saving && !panel.loading
    var section by remember { mutableStateOf<DefaultSection?>(null) }
    val selected = section?.takeIf { it.rows.keys.any(defaults::available) }
    val menuScroll = rememberScrollState()
    var pictures by remember(panel.defaultAvatar != null) { mutableStateOf(false) }
    if (pictures && panel.defaultAvatar != null) {
        DefaultAvatarDialog(panel, settings, organization) { pictures = false }
        return
    }
    val scroll = key(selected) { rememberScrollState() }
    var review by remember(panel) { mutableStateOf<DefaultReview?>(null) }
    fun back() {
        if (panel.saving) return
        if (selected == null) close() else section = null
    }
    review?.let { edit ->
        AlertDialog(onDismissRequest = { review = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.new_user_defaults), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(requireNotNull(selected).title), style = type.bodyMedium)
                Text(stringResource(edit.label), style = type.titleSmall)
                Text(stringResource(R.string.default_transition, defaults.values.getValue(edit.key).description(), edit.value.description()))
                Text(stringResource(R.string.new_user_scope), style = type.bodySmall)
            } }, confirmButton = { TextButton({ review = null; settings.changeDefault(panel, edit.key, edit.value) }, enabled = ready) {
                Text(stringResource(R.string.save))
            } }, dismissButton = { TextButton({ review = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(selected?.title ?: R.string.new_user_defaults), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Text(organization, style = type.titleSmall)
            Text(stringResource(R.string.new_user_scope), style = type.bodySmall, color = palette.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp))
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (selected == null) Column(Modifier.verticalScroll(menuScroll)) {
                @Composable fun entry(title: Int, open: () -> Unit) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable(ready, onClick = open).heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(title), Modifier.weight(1f), style = type.titleSmall, color = palette.onSurface)
                        Symbol(R.drawable.ms_chevron_right)
                    }
                }
                for (item in defaultSections) {
                    if (item.rows.keys.any(defaults::available)) entry(item.title) { section = item }
                    if (item.title == R.string.default_messages && panel.defaultAvatar != null)
                        entry(R.string.default_pictures) { pictures = true }
                }
            } else Column(Modifier.verticalScroll(scroll)) {
                for ((preference, label) in selected.rows) {
                    val value = defaults.values[preference] ?: continue
                    key(preference) {
                        HorizontalDivider(color = palette.outlineVariant)
                        PreferenceControl(defaults, preference, value, label, ready) {
                            if (defaults.accepts(preference, it)) review = DefaultReview(preference, label, it)
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(::back, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}
