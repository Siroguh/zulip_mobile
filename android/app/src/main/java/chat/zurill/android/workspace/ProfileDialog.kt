package chat.zurill.android.workspace

import android.content.ClipData
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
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
    val directory by store.users.state.collectAsStateWithLifecycle()
    if (directory?.managed != null) return
    val profile = panel.profile
    val fieldLinks by profiles.fieldLinks.collectAsStateWithLifecycle()
    val showIdentity = profile != null && (profile.person.id == store.client.me.id ||
        workspace.mutesLoaded && profile.person.id !in workspace.mutedUsers)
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
    val subscriptions by profiles.subscriptions.state.collectAsStateWithLifecycle()
    subscriptions?.let { membership ->
        ProfileChannelsDialog(membership, profiles.subscriptions) { channel ->
            profiles.close()
            store.users.close()
            if (channel.id in workspace.subscriptions) store.dispatch(Action.OpenChannel(channel))
            else store.channels.details(channel, joined = false)
        }
        return
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    panel.editor?.let {
        EditProfileDialog(it, panel.busy, panel.problem, profiles::change, profiles::save, profiles::back, conflict = panel.conflict)
        return
    }
    AlertDialog(onDismissRequest = profiles::back, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(profile?.person?.name ?: stringResource(R.string.view_profile), Modifier.weight(1f), style = type.titleLarge)
            if (profile != null && showIdentity) {
                val url = remember(store.links.origin, profile.person.id) { profile.link(store.links.origin) }
                if (url != null) key(url) {
                    val copy = rememberCopyLink()
                    Tool(R.drawable.ms_link, stringResource(R.string.copy_profile_link)) { copy(url, null, null, false) }
                    ShareFiles(emptyList(), R.string.share_profile_link, url, R.string.share_profile_link)
                }
            }
        } },
        text = { key(profile?.person?.id) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.problem?.let { ProblemText(it) }
                if (profile != null) {
                    val person = profile.person
                    val muted = person.id in workspace.mutedUsers
                    val kind = if (muted) profile.accountKind else person.accountKind(profile.accountKind)
                    val role = if (kind == AccountKind.Bot) UserRole.Bot else profile.role
                    role.label?.let { Text(stringResource(it), style = type.titleSmall) }
                    if (showIdentity) {
                        if (profile.imported) Text(stringResource(R.string.profile_imported), style = type.bodyMedium)
                        SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            DetailRow(stringResource(R.string.profile_user_id), person.id.toString())
                            profile.bot?.let { BotDetails(it, workspace) }
                        } }
                    }
                    val summary = profile.summary.takeUnless { muted }.orEmpty()
                    summary.forEach { ProfileFieldRow(person.id, it, fieldLinks, profiles) }
                    if (!muted && (profile.avatar != null || profiles.canChangePicture(profile, pictureSettings))) {
                        TextButton(profiles::picture) { Text(stringResource(R.string.profile_picture)) }
                    }
                    if (!profile.active) Text(stringResource(R.string.profile_inactive), color = palette.error)
                    else if (!muted) {
                        if (role != UserRole.Bot && !profile.imported) {
                            StatusText(availability.description(person, kind), style = type.bodyMedium)
                            if (showIdentity) LastActiveRow(store, profile, kind)
                        }
                        if (person.id == store.client.me.id) {
                            val (editable, managed) = profile.missing.partition { it.canEdit }
                            if (editable.isNotEmpty()) Text(stringResource(R.string.profile_missing, editable.joinToString { it.name }),
                                color = palette.error, style = type.bodyMedium)
                            if (managed.isNotEmpty()) Text(stringResource(R.string.profile_missing_managed, managed.joinToString { it.name }),
                                color = palette.onSurfaceVariant, style = type.bodyMedium)
                        }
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
                    if (showIdentity && panel.canManage) {
                        TextButton({ profiles.manage(panel) }, Modifier.heightIn(min = 48.dp), enabled = directory?.loading != true) {
                            Text(stringResource(if (role == UserRole.Bot) R.string.profile_manage_bot else R.string.profile_manage_user))
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        TextButton({ store.dispatch(Action.Find("sender:${person.id}")) }, Modifier.weight(1f)) {
                            Text(stringResource(R.string.profile_sent))
                        }
                        if (!muted) TextButton(profiles::channels, Modifier.weight(1f), enabled = workspace.mutesLoaded) {
                            Text(stringResource(R.string.profile_channels))
                        }
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        profile.email?.let { DetailRow(stringResource(R.string.email), it) }
                        LocalTimeRow(profile.timezone)
                        val date = remember(profile.joined) { runCatching { OffsetDateTime.parse(profile.joined)
                            .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) }.getOrNull() }
                        if (showIdentity && date != null) {
                            DetailRow(stringResource(if (profile.imported) R.string.profile_import_date else R.string.profile_joined), date)
                        }
                    } }
                    if (!muted) profile.fields.filter { it !in summary && !it.empty }.forEach {
                        ProfileFieldRow(person.id, it, fieldLinks, profiles)
                    }
                }
            }
        } }, dismissButton = {
            if (profile != null && profile.person.id != store.client.me.id && workspace.mutesLoaded) {
                val muted = profile.person.id in workspace.mutedUsers
                TextButton({ store.mutes.ask(profile.person) }) {
                    Text(stringResource(if (muted) R.string.unmute_user else R.string.mute_user))
                }
            }
        }, confirmButton = { TextButton(profiles::back) {
            Text(stringResource(if (panel.previous.isEmpty()) R.string.close else R.string.back))
        } })
}

@Composable
private fun ProfileFieldRow(owner: Long, field: ProfileField, links: ProfileFieldLinks?, profiles: Profiles) {
    if (field.kind == FieldKind.People) {
        val people = links?.people(owner, field).orEmpty()
        if (people.isEmpty()) return
        Column(Modifier.fillMaxWidth()) {
            Text(field.name, color = palette.onSurfaceVariant, style = type.labelMedium)
            for (person in people) {
                val name = person.displayName()
                if (person.id == owner) SelectionContainer { Text(name, style = type.bodyLarge) }
                else Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = stringResource(R.string.view_profile)) {
                    profiles.openPerson(owner, field, person)
                }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.user_identity, name, person.id), Modifier.weight(1f), color = palette.primary, style = type.bodyLarge)
                    Symbol(R.drawable.ms_chevron_right, color = palette.primary)
                }
            }
        }
        return
    }
    val site = remember(owner, field, links) { links?.website(owner, field) }
    if (site == null) {
        SelectionContainer { DetailRow(field.name, field.display) }
        return
    }
    val website = LocalWebsite.current
    var failed by remember(owner, field, site) { mutableStateOf(false) }
    Column {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = stringResource(R.string.profile_open_website)) {
            failed = profiles.website(owner, field) != site || !website(site.url)
        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(field.name, color = palette.onSurfaceVariant, style = type.labelMedium)
                SelectionContainer { Text(field.display, style = type.bodyLarge, color = palette.primary) }
                if (site.url != field.value) Text(site.origin, color = palette.onSurfaceVariant, style = type.bodySmall)
            }
            Symbol(R.drawable.ms_open_in_new, color = palette.primary)
        }
        if (failed) Text(stringResource(R.string.link_failed), color = palette.error, style = type.bodyMedium)
    }
}

@Composable
private fun BotDetails(bot: ProfileBot, workspace: Workspace) {
    DetailRow(stringResource(R.string.bot_type), stringResource(bot.kind.typeLabel ?: R.string.unavailable_choice))
    val label = when (val owner = bot.owner) {
        ProfileOwner.System -> stringResource(R.string.system_bot)
        ProfileOwner.None -> stringResource(R.string.no_bot_owner)
        ProfileOwner.Unavailable -> stringResource(R.string.unknown_bot_owner)
        is ProfileOwner.Assigned -> return
        is ProfileOwner.Visible -> if (!workspace.mutesLoaded || owner.person.id in workspace.mutedUsers) {
            stringResource(R.string.unknown_bot_owner)
        } else stringResource(if (owner.active) R.string.bot_owner else R.string.inactive_bot_owner,
            stringResource(R.string.user_identity, owner.person.name, owner.person.id))
    }
    Text(label, style = type.bodyLarge)
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(label, color = palette.onSurfaceVariant, style = type.labelMedium)
        Text(value, style = type.bodyLarge)
    }
}

@Composable
private fun LastActiveRow(store: WorkspaceStore, profile: Profile, kind: AccountKind?) {
    val privacy by store.typing.privacy.collectAsStateWithLifecycle()
    val updates = remember(store, profile, kind, privacy) {
        store.availability.lastActive(profile, kind, privacy)
    } ?: return
    val timestamp by updates.collectAsStateWithLifecycle(initialValue = null)
    val time = Instant.ofEpochSecond(timestamp ?: return).atZone(ZoneId.systemDefault())
    DetailRow(stringResource(R.string.profile_last_active), LocalClock.current.global(time))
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
