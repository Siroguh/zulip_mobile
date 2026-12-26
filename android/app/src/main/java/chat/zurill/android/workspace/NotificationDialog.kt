package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.account.AlertDialogSettings
import chat.zurill.android.account.Session
import chat.zurill.android.ui.*
import chat.zurill.core.*
import chat.zurill.core.Preference.*

internal enum class NotificationSection(val title: Int, val rows: Map<Preference, Int>, val hint: Int? = null) {
    Direct(R.string.dm_mentions, mapOf(
        DirectDesktop to R.string.desktop_notifications, DirectSound to R.string.desktop_audio,
        DirectPush to R.string.push_notifications, DirectEmail to R.string.email_notifications,
    )),
    Channels(R.string.channel_alerts, mapOf(
        ChannelDesktop to R.string.desktop_notifications, ChannelSound to R.string.desktop_audio,
        ChannelPush to R.string.push_notifications, ChannelEmail to R.string.email_notifications,
        ChannelWildcard to R.string.notify_broadcasts,
    ), R.string.channel_defaults_note),
    Followed(R.string.followed_topics, mapOf(
        FollowedDesktop to R.string.desktop_notifications, FollowedSound to R.string.desktop_audio,
        FollowedPush to R.string.push_notifications, FollowedEmail to R.string.email_notifications,
        FollowedWildcard to R.string.notify_broadcasts,
    ), R.string.followed_note),
    Topics(R.string.topic_automation, mapOf(
        AutoFollow to R.string.automatically_follow, FollowMentions to R.string.follow_mentions,
        AutoUnmute to R.string.automatically_unmute, ResolutionNotices to R.string.resolution_notices,
    ), R.string.topic_participation_note),
    Desktop(R.string.desktop_options, mapOf(
        DesktopPreview to R.string.desktop_preview, DesktopSound to R.string.notification_sound,
        DesktopBadge to R.string.unread_badge,
    )),
    Email(R.string.email_options, mapOf(
        EmailPreview to R.string.email_preview, EmailSubject to R.string.email_subject,
        EmailDelay to R.string.email_delay, Digest to R.string.digest_emails,
        LoginEmails to R.string.login_emails, Marketing to R.string.marketing_emails,
    )),
}

@Composable
internal fun NotificationDialog(state: PreferenceState, set: (Preference, Setting) -> Unit,
                                subscriptions: Map<Long, Subscription>, edit: (Channel) -> Unit,
                                devices: PushDevices, account: String, session: Session, words: AlertWords,
                                pause: AlertPause, close: () -> Unit) {
    val demo = session.demo
    var section by remember { mutableStateOf<NotificationSection?>(null) }
    var customizing by remember { mutableStateOf(false) }
    var local by remember { mutableStateOf(false) }
    if (local) {
        AlertDialogSettings(account, session.alerts, words, state.featureLevel >= 366, state.supportsDevices && state.featureLevel >= 470,
            pause, requireNotNull(session.alertSlot), demo) { local = false }
        return
    }
    val panel by devices.state.collectAsStateWithLifecycle()
    DisposableEffect(devices) { onDispose { devices.close() } }
    panel?.let {
        PushDevicesDialog(it, account, demo, devices::open, devices::close, devices::test)
        return
    }
    if (customizing) {
        ChannelNotifications(subscriptions, state.channelDefaults, edit) { customizing = false }
        return
    }
    val selected = section
    val enabled = state.saving == null
    fun back() {
        if (!enabled) return
        if (selected == null) close() else section = null
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(selected?.title ?: R.string.notifications), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            key(selected) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (selected == null) {
                        val mode by pause.state.collectAsStateWithLifecycle()
                        Option(mode.paused == true, R.string.do_not_disturb, mode.paused != null && !mode.busy, pause::set)
                        Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.alert_pause_demo else R.string.alert_pause_hint),
                            style = type.bodySmall, color = palette.onSurfaceVariant)
                        mode.problem?.let {
                            ProblemText(it)
                            if (mode.paused == null) TextButton(pause::retry) { Text(stringResource(R.string.retry)) }
                        }
                        NotificationRow(R.string.alert_settings, enabled) { local = true }
                        if (state.notifications == null) Text(stringResource(R.string.settings_unavailable))
                        else {
                            Text(stringResource(if (state.notifications?.push == true) R.string.notification_sync else R.string.push_unavailable),
                                style = type.bodySmall, modifier = Modifier.padding(bottom = 10.dp))
                            if (state.supportsDevices) NotificationRow(R.string.push_devices, enabled, devices::open)
                            for (item in NotificationSection.entries) if (item.rows.keys.any(state::available)) {
                                NotificationRow(item.title, enabled) { section = item }
                            }
                            if (state.available(PushWhileOnline)) {
                                HorizontalDivider(color = palette.outlineVariant)
                                Option(state.enabled(PushWhileOnline) == true, R.string.push_while_online, enabled) {
                                    set(PushWhileOnline, Setting.Toggle(it))
                                }
                                if (state.failed == PushWhileOnline) state.problem?.let { ProblemText(it) }
                            }
                        }
                    } else {
                        selected.hint?.let { Text(stringResource(it), style = type.bodySmall, modifier = Modifier.padding(bottom = 10.dp)) }
                        if (selected == NotificationSection.Email && state.notifications?.emailContent == false) {
                            Text(stringResource(R.string.email_content_restricted), style = type.bodyMedium, color = palette.onSurfaceVariant)
                        }
                        if (selected == NotificationSection.Channels) {
                            TextButton({ customizing = true }, enabled = enabled) { Text(stringResource(R.string.customize_channels)) }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                        for ((preference, label) in selected.rows) {
                            if (!state.available(preference)) continue
                            val value = state.values.getValue(preference)
                            key(preference) {
                                PreferenceControl(state, preference, value, label, enabled) { set(preference, it) }
                                if (state.failed == preference) state.problem?.let { ProblemText(it) }
                                if (preference == FollowMentions && state.enabled(preference) == true) {
                                    Text(stringResource(R.string.follow_mentions_note), style = type.bodySmall,
                                        color = palette.onSurfaceVariant, modifier = Modifier.padding(bottom = 10.dp))
                                }
                            }
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(::back, enabled = enabled) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun NotificationRow(title: Int, enabled: Boolean, open: () -> Unit) {
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().clickable(enabled, onClick = open).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f), style = type.titleSmall, color = palette.onSurface)
        Symbol(R.drawable.ms_chevron_right)
    }
}

@Composable
private fun ChannelNotifications(subscriptions: Map<Long, Subscription>, defaults: Map<ChannelAlert, Boolean>,
                                 edit: (Channel) -> Unit, back: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(false) }
    val rows = remember(subscriptions, defaults, query, all) {
        subscriptions.values.filter { sub ->
            sub.channel.name.contains(query.trim().removePrefix("#"), true) &&
                (all || sub.options.muted || sub.options.differences(defaults).isNotEmpty())
        }.sortedBy { it.channel.name.lowercase() }
    }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.customize_channels), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search)
            Option(all, R.string.show_all_subscriptions, true) { all = it }
            if (rows.isEmpty()) Text(stringResource(if (query.isBlank() && !all) R.string.no_channel_overrides else R.string.no_matches),
                style = type.bodyMedium)
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(rows, key = { it.channel.id }) { sub ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable { edit(sub.channel) }.heightIn(min = 56.dp).padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChannelColor(sub.options)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("#${sub.channel.name}", style = type.titleSmall, color = palette.onSurface)
                            val labels = mutableListOf<String>()
                            if (sub.options.muted) labels.add(stringResource(R.string.muted))
                            for (alert in sub.options.differences(defaults)) labels.add(stringResource(R.string.channel_setting_value,
                                stringResource(alert.label), stringResource(if (sub.options.alerts[alert] == true) R.string.enabled else R.string.disabled)))
                            Text(if (labels.isEmpty()) stringResource(R.string.matches_defaults) else labels.joinToString(" · "), style = type.bodySmall)
                        }
                        Symbol(R.drawable.ms_chevron_right)
                    }
                }
            }
        } }, confirmButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
}

@Composable
internal fun <T> SelectSetting(label: Int, selected: T, choices: List<T>, enabled: Boolean,
                              describe: @Composable (T) -> String, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable(enabled) { expanded = true }.heightIn(min = 56.dp).padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(label), style = type.titleSmall, color = palette.onSurface)
                Text(describe(selected), style = type.bodyMedium)
            }
            Symbol(R.drawable.ms_chevron_right)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
            for (choice in choices) DropdownMenuItem(text = { Text(describe(choice)) }, onClick = {
                expanded = false
                choose(choice)
            })
        }
    }
}

@Composable
internal fun EmailBatching(delay: Setting.Delay, enabled: Boolean, change: (Setting.Delay) -> Unit) {
    var custom by remember(delay) { mutableStateOf(false) }
    var seconds by remember(delay) { mutableStateOf("") }
    val choices = listOf(120, 300, 600, 1800, 3600, 21600, 86400, 604800, 0)
    SelectSetting(R.string.email_delay, delay.seconds, choices, enabled, { delayLabel(it) }) {
        custom = it == 0
        if (!custom) change(Setting.Delay(it))
    }
    if (custom) {
        val number = seconds.toIntOrNull()
        val valid = number != null && number in 1..604800
        Field(seconds, { seconds = it }, stringResource(R.string.delay_hint), enabled = enabled,
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
        if (seconds.isNotEmpty() && !valid) {
            Text(stringResource(R.string.delay_hint), color = palette.error, style = type.bodySmall)
        }
        Row {
            TextButton({ custom = false }, enabled = enabled) { Text(stringResource(R.string.cancel)) }
            TextButton({ change(Setting.Delay(requireNotNull(number))) }, enabled = enabled && valid &&
                number != delay.seconds) { Text(stringResource(R.string.save)) }
        }
    }
}

@Composable
internal fun delayLabel(value: Int) = when {
    value == 0 -> stringResource(R.string.custom_delay)
    value % 86400 == 0 -> stringResource(R.string.delay_days, value / 86400)
    value % 3600 == 0 -> stringResource(R.string.delay_hours, value / 3600)
    value % 60 == 0 -> stringResource(R.string.delay_minutes, value / 60)
    else -> stringResource(R.string.delay_seconds, value)
}

internal val Setting.Policy.label get() = when (this) {
    Setting.Policy.Participate -> R.string.topic_participate
    Setting.Policy.Send -> R.string.topic_send
    Setting.Policy.Start -> R.string.topic_start
    Setting.Policy.Never -> R.string.policy_never
    Setting.Policy.Always -> R.string.policy_always
    Setting.Policy.ExceptFollowed -> R.string.except_followed
    Setting.Policy.Automatic -> R.string.policy_automatic
    Setting.Policy.AllUnread -> R.string.all_unread
    Setting.Policy.DirectMentionsAndFollowed -> R.string.dm_mentions_followed
    Setting.Policy.DirectAndMentions -> R.string.dm_mentions
    Setting.Policy.None -> R.string.no_badge
}
