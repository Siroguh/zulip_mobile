package chat.zurill.android.workspace

import android.content.ClipData
import android.text.Html
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal val LocalConversationLinks = staticCompositionLocalOf<ConversationLinks> { error("No workspace") }
internal val LocalPanelAccount = staticCompositionLocalOf<(ExternalConversation) -> Boolean> { { false } }

internal val PanelLink.openLabel get() = when (this) {
    is PanelLink.Profile -> R.string.view_profile
    is PanelLink.Group -> R.string.open_group_link
    is PanelLink.ChannelSettings -> R.string.open_channel_settings_link
    is LinkedDialog -> when (this) {
        LinkedDialog.Personal -> R.string.personal_settings
        LinkedDialog.AccountPrivacy -> R.string.account_and_privacy
        LinkedDialog.Preferences -> R.string.personal_preferences
        LinkedDialog.Notifications -> R.string.notifications
        LinkedDialog.Shortcuts -> R.string.keyboard_shortcuts
        LinkedDialog.Formatting -> R.string.message_formatting
        LinkedDialog.Search -> R.string.search_operators
        LinkedDialog.About -> R.string.about_zulip
    }
    is SettingsLink -> when (this) {
        SettingsLink.Profile -> R.string.my_profile
        SettingsLink.AlertWords -> R.string.alert_words
        SettingsLink.Uploads -> R.string.uploads
        SettingsLink.Topics -> R.string.configured_topics
        SettingsLink.MutedUsers -> R.string.muted_users
        SettingsLink.Emoji -> R.string.custom_emoji
        SettingsLink.Folders -> R.string.channel_folders
        SettingsLink.DefaultChannels -> R.string.default_channels
        SettingsLink.Invitations -> R.string.invitations
        SettingsLink.Invite -> R.string.new_invitation
    }
    is DirectoryLink -> when (this) {
        DirectoryLink.Active -> R.string.active_users_link
        DirectoryLink.Imported -> R.string.imported_users_link
        DirectoryLink.Deactivated -> R.string.deactivated_users_link
        DirectoryLink.Bots -> R.string.all_bots
        DirectoryLink.MyBots -> R.string.my_bots
    }
    is OrganizationLink -> when (this) {
        OrganizationLink.Settings -> R.string.organization_settings
        OrganizationLink.Profile -> R.string.org_profile
        OrganizationLink.Permissions -> R.string.organization_permissions
        OrganizationLink.Linkifiers -> R.string.linkifiers
        OrganizationLink.Playgrounds -> R.string.code_blocks
        OrganizationLink.Fields -> R.string.profile_fields
        OrganizationLink.Defaults -> R.string.new_user_defaults
        OrganizationLink.Authentication -> R.string.sign_in_methods
        OrganizationLink.Exports -> R.string.data_exports
    }
}

@Composable
internal fun rememberViewCopy(owner: Any): (SharedLink) -> Unit {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    var pending by remember(owner) { mutableStateOf<SharedLink?>(null) }
    pending?.let { link ->
        var problem by remember(link) { mutableStateOf<Problem?>(null) }
        var visible by remember(link) { mutableStateOf(false) }
        BackHandler { pending = null }
        LaunchedEffect(link) { delay(250); visible = true }
        LaunchedEffect(link, problem) {
            if (problem != null) return@LaunchedEffect
            try {
                val url = link.url()
                ensureActive()
                if (pending === link) clipboard.copySensitive(url)
            } catch (e: ChatFailure) {
                problem = e.problem
                return@LaunchedEffect
            } catch (_: RuntimeException) {
                ensureActive()
                android.widget.Toast.makeText(context, R.string.copy_error, android.widget.Toast.LENGTH_SHORT).show()
            }
            pending = null
        }
        if (visible || problem != null) AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.copy_search_link), style = type.titleLarge) },
            text = { when (val reason = problem) {
                null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                Problem.Server, Problem.Forbidden -> Text(stringResource(R.string.link_unavailable))
                else -> ProblemText(reason)
            } }, confirmButton = {
                if (problem != null) TextButton({ problem = null }) { Text(stringResource(R.string.retry)) }
            }, dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.cancel)) } })
    }
    return { pending = it }
}

@Composable
internal fun TopicUrlButton(urls: List<TopicUrl>) {
    if (urls.isEmpty()) return
    val title = stringResource(R.string.topic_name_links)
    var open by remember(urls) { mutableStateOf(false) }
    Tool(R.drawable.ms_open_in_new, title) { open = true }
    if (!open) return
    val website = LocalWebsite.current
    val links = LocalConversationLinks.current
    val chooseAccount = LocalPanelAccount.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf<TopicUrl?>(null) }
    AlertDialog(onDismissRequest = { open = false }, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth()) {
            itemsIndexed(urls) { index, item ->
                if (index > 0) HorizontalDivider(color = palette.outlineVariant)
                Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.label, style = type.titleSmall, color = palette.onSurface)
                    Text(item.url, style = type.bodyMedium, color = palette.onSurfaceVariant)
                    if (failed == item) Text(stringResource(R.string.link_failed), style = type.bodySmall, color = palette.error)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, item.url))) } }) {
                            Text(stringResource(R.string.copy_link))
                        }
                        TextButton({
                            val panel = workspaceLink(item.url, links.origin) as? PanelLink
                            if (panel != null) {
                                open = false
                                links.open(panel)
                            } else if (ExternalConversation.parse(item.url)?.let(chooseAccount) == true) open = false
                            else failed = if (website(item.url)) null else item
                        }) { Text(stringResource(R.string.open_topic_url)) }
                    }
                }
            }
        } }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.close)) } })
}

/** Only query the session index for an open menu or dialog, not for every topic in the list. */
@Composable
internal fun topicConnections(chat: Conversation.Thread?, state: Workspace, menu: Boolean): (() -> Unit)? {
    if (chat == null) return null
    var open by remember(chat, state.visit) { mutableStateOf(false) }
    if (!menu && !open) return null
    val links = LocalConversationLinks.current
    val revision by links.topics.revision.collectAsStateWithLifecycle()
    val rows = remember(chat, revision, state.mutesLoaded, state.mutedUsers, state.subscriptions) {
        links.topics.connections(chat, state)
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, containerColor = palette.surface,
        title = { Text(destinationLabel(chat), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth()) {
            fun LazyListScope.section(label: Int, entries: List<TopicReference>) {
                if (entries.isEmpty()) return
                item { Text(stringResource(label), Modifier.padding(vertical = 8.dp), style = type.titleSmall) }
                items(entries) { item ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(R.string.open_link)) {
                        if (item in links.topics.connections(chat, state).let { it.outgoing + it.incoming }) {
                            open = false
                            links.open(item.link)
                        }
                    }.heightIn(min = 52.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(destinationLabel(item.chat), style = type.bodyLarge, color = palette.onSurface)
                            item.message?.let { Text(stringResource(R.string.linked_message, it), style = type.bodySmall) }
                        }
                        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
                    }
                }
            }
            section(R.string.links_to, rows.outgoing)
            section(R.string.linked_from, rows.incoming)
            item { Text(stringResource(if (rows.empty) R.string.no_matches else R.string.session_links),
                Modifier.padding(top = 12.dp), style = type.bodySmall, color = palette.onSurfaceVariant) }
        } }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.close)) } })
    return if (rows.empty) null else { { open = true } }
}

@Composable
internal fun rememberCopyLink(): (String, Channel?, String?, Boolean) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val emptyTopic = LocalEmptyTopic.current
    return remember(clipboard, scope, emptyTopic) {
        { url, channel, topic, message ->
            // Plain-text consumers always get the permanent URL. Don't put DM names in the clipboard.
            val clip = if (channel == null) ClipData.newPlainText(null, url) else {
                val label = buildString {
                    append('#').append(channel.name)
                    if (topic != null) append(" > ").append(topic.ifEmpty { emptyTopic })
                    if (message) append(" @ 💬")
                }
                ClipData.newHtmlText(null, url, "<a href=\"${Html.escapeHtml(url)}\">${Html.escapeHtml(label)}</a>")
            }
            scope.launch { clipboard.setClipEntry(ClipEntry(clip)) }
        }
    }
}

@Composable
internal fun CopyLinkItem(screen: Screen, anchor: Long?, close: () -> Unit) {
    val url = LocalConversationLinks.current.url(screen, anchor) ?: return
    val topic = ((screen as? Screen.Thread)?.chat as? Conversation.Thread)?.topic
    val label = when {
        screen !is Screen.Thread -> R.string.copy_channel_link
        topic != null -> R.string.copy_topic_link
        else -> R.string.copy_dm_link
    }
    val copy = rememberCopyLink()
    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
        copy(url, screen.channelContext, topic, false)
        close()
    })
}

@Composable
internal fun rememberCopyMessageLink(): (Message) -> Unit {
    val links = LocalConversationLinks.current
    val copy = rememberCopyLink()
    return remember(links, copy) {
        { message ->
            val thread = message.conversation as? Conversation.Thread
            copy(links.url(message), thread?.channel, thread?.topic, true)
        }
    }
}

@Composable
internal fun ConversationLinkDialog(links: ConversationLinks) {
    val state by links.state.collectAsStateWithLifecycle()
    val request = state ?: return
    BackHandler(onBack = links::cancel)
    val problem = request.problem
    var visible by remember(request) { mutableStateOf(problem != null) }
    LaunchedEffect(request) { delay(250); visible = true }
    if (!visible) return
    AlertDialog(onDismissRequest = links::cancel, containerColor = palette.surface,
        title = { Text(stringResource(if (problem == null) R.string.opening_link else R.string.link_failed), style = type.titleLarge) },
        text = {
            when (problem) {
                null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                Problem.Server, Problem.Forbidden -> Text(stringResource(R.string.link_unavailable))
                else -> ProblemText(problem)
            }
        }, confirmButton = {
            if (problem != null) TextButton({ links.open(request.link) }) { Text(stringResource(R.string.retry)) }
        }, dismissButton = { TextButton(links::cancel) { Text(stringResource(R.string.cancel)) } })
}
