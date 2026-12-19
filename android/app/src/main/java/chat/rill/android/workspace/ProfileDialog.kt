package chat.rill.android.workspace

import android.content.ClipData
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ProfileDialog(store: WorkspaceStore, workspace: Workspace, availability: AvailabilityState) {
    val profiles = store.profiles
    val state by profiles.state.collectAsStateWithLifecycle()
    val panel = state ?: return
    val profile = panel.profile
    val groups by store.groups.state.collectAsStateWithLifecycle()
    val membership = groups.profile
    if (membership != null && membership.person.id == profile?.person?.id) {
        if (membership.person.id !in workspace.mutedUsers) {
            ProfileGroupsDialog(membership, groups, store.groups, store.client.me.id)
            return
        }
        LaunchedEffect(membership, groups.saving) { store.groups.backFromProfile() }
    }
    val pictureSettings by profiles.avatarSettings.collectAsStateWithLifecycle()
    if (profile != null && panel.picture) {
        ProfilePicture(profile, panel, profiles, pictureSettings)
        return
    }
    val channels = panel.channels
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    panel.editor?.let {
        EditProfileDialog(it, panel.busy, panel.problem, profiles::change, profiles::save, profiles::back)
        return
    }
    AlertDialog(onDismissRequest = profiles::back, containerColor = palette.surface,
        title = { Text(if (channels != null) stringResource(R.string.profile_channels)
            else profile?.person?.name ?: stringResource(R.string.view_profile), style = type.titleLarge) },
        text = { key(channels != null, profile?.person?.id) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.problem?.let { ProblemText(it) }
                if (channels != null && !panel.busy && panel.problem == null) {
                    Text(stringResource(R.string.visible_channels), style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (channels.isEmpty()) Text(stringResource(R.string.empty))
                    for (channel in channels) TextButton({
                        profiles.close()
                        store.users.close()
                        if (channel.id in workspace.subscriptions) store.dispatch(Action.OpenChannel(channel))
                        else store.channels.details(channel, joined = false)
                    }) { Text("# ${channel.name}") }
                } else if (profile != null && channels == null) {
                    val person = profile.person
                    val muted = person.id in workspace.mutedUsers
                    profile.role.label?.let { Text(stringResource(it), style = type.titleSmall) }
                    if (!muted && (profile.avatar != null || profiles.canChangePicture(profile, pictureSettings))) {
                        TextButton(profiles::picture) { Text(stringResource(R.string.profile_picture)) }
                    }
                    if (!profile.active) Text(stringResource(R.string.profile_inactive), color = palette.error)
                    else if (!muted) {
                        if (profile.role != UserRole.Bot) StatusText(availability.description(person), style = type.bodyMedium)
                        if (person.id == store.client.me.id && profile.fields.any { it.canEdit }) {
                            ActionButton(stringResource(R.string.edit_profile), onClick = profiles::edit)
                        }
                        ActionButton(stringResource(R.string.profile_dm), enabled = workspace.mutesLoaded, secondary = person.id == store.client.me.id) {
                            val chat = Conversation.Direct.of(listOf(person), store.client.me)
                            if ((workspace.screen as? Screen.Thread)?.chat?.key == chat.key) profiles.close()
                            else store.dispatch(Action.Open(chat))
                        }
                        if ((workspace.screen as? Screen.Thread)?.chat is Conversation.Thread) {
                            TextButton({ store.dispatch(Action.ReplyMention(person)) }) { Text(stringResource(R.string.reply_mention)) }
                        }
                        TextButton({ scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, person.mention().markdown())))
                        } }) { Text(stringResource(R.string.copy_mention)) }
                        TextButton({ store.groups.memberships(person) }, enabled = workspace.mutesLoaded) {
                            Text(stringResource(R.string.user_groups))
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        TextButton({ store.dispatch(Action.Find("sender:${person.id}")) }, Modifier.weight(1f)) {
                            Text(stringResource(R.string.profile_sent))
                        }
                        TextButton(profiles::channels, Modifier.weight(1f)) { Text(stringResource(R.string.profile_channels)) }
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        profile.email?.let { DetailRow(stringResource(R.string.email), it) }
                        LocalTimeRow(profile.timezone)
                        val date = remember(profile.joined) { runCatching { OffsetDateTime.parse(profile.joined)
                            .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) }.getOrNull() }
                        date?.let { DetailRow(stringResource(R.string.profile_joined), it) }
                        profile.fields.filter { it.display.isNotBlank() }.forEach { DetailRow(it.name, it.display) }
                    } }
                }
            }
        } }, dismissButton = {
            if (channels == null && profile != null && profile.person.id != store.client.me.id && workspace.mutesLoaded) {
                val muted = profile.person.id in workspace.mutedUsers
                TextButton({ store.mutes.ask(profile.person) }) {
                    Text(stringResource(if (muted) R.string.unmute_user else R.string.mute_user))
                }
            }
        }, confirmButton = { TextButton(profiles::back) {
            Text(stringResource(if (channels == null) R.string.close else R.string.back))
        } })
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column {
        Text(label, color = palette.onSurfaceVariant, style = type.labelMedium)
        Text(value, style = type.bodyLarge)
    }
}

@Composable
private fun LocalTimeRow(timezone: String) {
    val zone = remember(timezone) { runCatching { ZoneId.of(timezone) }.getOrNull() } ?: return
    val time by produceState(ZonedDateTime.now(zone), zone) {
        while (true) {
            value = ZonedDateTime.now(zone)
            delay(60_000L - System.currentTimeMillis() % 60_000)
        }
    }
    DetailRow(stringResource(R.string.profile_time), "${LocalClock.current.time.format(time)} · $timezone")
}
