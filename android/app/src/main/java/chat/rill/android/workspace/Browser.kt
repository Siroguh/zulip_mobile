package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun Browser(state: Workspace, me: Person, availability: AvailabilityState, query: String, dispatch: (Action) -> Unit,
                     folders: FolderState, preferences: PreferenceState, inbox: Inbox?, openFolders: () -> Unit, openDefaults: () -> Unit) {
    val visible = remember(state.messages, state.screen, state.mutedUsers) { state.browsableMessages() }
    val emptyTopic = LocalEmptyTopic.current
    val recent = state.screen == Screen.Home(Tab.Recent)
    val rows = remember(recent, state.messages, state.policies, state.subscriptions, state.mutedUsers, state.unreads, state.recentFilter, emptyTopic, me.id) {
        if (recent) state.recentRows(me.id, emptyTopic) else emptyList()
    }
    val groups = remember(visible, query, state.screen, state.mutedUsers) {
        if (recent) return@remember emptyList()
        visible.asReversed().groupBy { it.conversation.key }.values.filter { messages ->
            val chat = messages.first().conversation
            query.isEmpty() || (chat is Conversation.Direct && chat.people.any { it.id !in state.mutedUsers && it.name.contains(query, true) }) ||
                messages.any { it.sender.id !in state.mutedUsers && (it.sender.name.contains(query, true) || !it.collapsed && it.preview.contains(query, true)) }
        }
    }
    val channels = remember(state.subscriptions, query, state.screen, folders.items) {
        val matching = folders.active.filter { it.name.contains(query, true) }.map { it.id }.toSet()
        if (state.screen == Screen.Home(Tab.Channels)) state.channels.filter {
            it.name.contains(query, true) || state.subscriptions[it.id]?.folder in matching
        } else emptyList()
    }
    var collapsed by remember { mutableStateOf(emptySet<Long>()) }
    val channel = (state.screen as? Screen.Topics)?.channel
    fun policy(channel: Channel, topic: Topic) = Conversation.Thread(channel, topic.name).visibility(state.policies, state.subscriptions)
    val order = channel?.let { state.topicOrder(it, preferences) }
    val ranked = remember(state.topics, state.policies, state.subscriptions, channel, order) {
        if (channel == null || order == null) emptyList() else state.topics.orderedBy(order)
            .sortedBy { policy(channel, it) == TopicVisibility.Muted }
    }
    val topics = remember(ranked, state.topicFilter, state.policies, channel, emptyTopic) {
        if (channel == null) emptyList() else ranked.filter {
            val explicit = state.policies[topicKey(channel.id, it.name)] ?: TopicVisibility.Default
            state.topicFilter.matches(it, explicit, emptyTopic)
        }
    }
    val people = remember(state.people, query, state.recipients != null, state.mutedUsers) {
        state.people.filter { it.id !in state.mutedUsers && (state.recipients == null || it.id != me.id) && it.name.contains(query, true) }
    }
    val list = rememberLazyListState()
    if (recent) LaunchedEffect(state.recentFilter) { list.scrollToItem(0) }
    val inInbox = (state.screen as? Screen.Results)?.inbox == true
    val entries = remember(inInbox, inbox, groups) {
        if (!inInbox) emptyList() else inbox?.rows ?: groups.map { messages ->
            UnreadRow(messages.first().conversation, messages.last().id, messages.first().id, messages.size, messages.count { it.mentioned })
        }
    }
    val previews = remember(visible, inInbox) { if (inInbox) visible.associateBy { it.id } else emptyMap() }
    if (channel != null) LaunchedEffect(state.topicFilter, order) { list.scrollToItem(0) }
    if ((state.screen as? Screen.Results)?.inbox == false) {
        LaunchedEffect(state.jump) {
            val index = visible.asReversed().indexOfFirst { it.id == state.feedAnchor }
            if (index >= 0 || state.jump > 0) list.scrollToItem(if (index < 0) 0 else index + if (state.newer) 1 else 0)
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list) {
        if (state.newer) item {
            TextButton({ dispatch(Action.Newer) }, Modifier.fillMaxWidth(), enabled = !state.loading) {
                Text(stringResource(R.string.newer))
            }
        }
        when (val screen = state.screen) {
            is Screen.Results -> if (screen.inbox) {
                if (inbox?.incomplete == true) item {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.unread_incomplete), style = type.bodySmall, color = palette.onSurfaceVariant)
                        TextButton({ dispatch(Action.Find(screen.query.text)) }) { Text(stringResource(R.string.search_unreads)) }
                    }
                }
                fun rows(rows: List<UnreadRow>) {
                    items(rows, key = { it.chat.key }) { entry ->
                        val preview = previews[entry.last]?.takeIf { it.conversation.key == entry.chat.key && it.unread }
                        ConversationRow(preview, true, me, availability = availability, count = entry) {
                            if (inbox != null) dispatch(Action.OpenUnread(entry.chat.key))
                            else dispatch(Action.Open(entry.chat, entry.first))
                        }
                    }
                }
                if (preferences.enabled(Preference.InboxFolders) == true && folders.active.isNotEmpty()) {
                    val (direct, threads) = entries.partition { it.chat is Conversation.Direct }
                    if (direct.isNotEmpty()) item { FolderHeading(stringResource(R.string.direct_messages), direct.size, false, false) {} }
                    rows(direct)
                    folderSections(threads, folders.active, collapsed, true, { collapsed = it }, {
                        state.subscriptions[(it.chat as Conversation.Thread).channel.id]?.folder
                    }, ::rows)
                } else rows(entries)
            } else items(visible.asReversed(), key = { it.id }) { message ->
                Box(if (state.feedAnchor == message.id) Modifier.background(palette.secondary.copy(alpha = .09f)) else Modifier) {
                    ConversationRow(message, message.unread && message.sender.id !in state.mutedUsers, me, expanded = true) {
                        dispatch(Action.Open(message.conversation, message.id))
                    }
                }
            }
            is Screen.Topics -> items(topics, key = { it.lastMessageId }) { topic ->
                val policy = policy(screen.channel, topic)
                val count = inbox?.conversations?.get(topicKey(screen.channel.id, topic.name))
                SimpleRow(R.drawable.ms_chat_bubble, topic.name.ifEmpty { emptyTopic }, policy, count = count?.count, mentions = count?.mentions ?: 0) {
                    dispatch(Action.Open(Conversation.Thread(screen.channel, topic.name)))
                }
            }
            Screen.Directory -> items(people, key = { it.id }) { person ->
                if (state.recipients != null) RecipientRow(person, state.recipients.orEmpty().any { it.id == person.id },
                    availability.description(person), dispatch)
                else SimpleRow(R.drawable.ms_account_circle, person.name, detail = availability.description(person),
                    profile = { dispatch(Action.ViewProfile(person)) }) {
                    dispatch(Action.Open(Conversation.Direct.of(listOf(person), me)))
                }
            }
            else -> if (state.feed == null) {
                item {
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        if (folders.limits != null) TextButton(openFolders) { Text(stringResource(R.string.channel_folders)) }
                        TextButton(openDefaults) { Text(stringResource(R.string.default_channels)) }
                    }
                }
                fun rows(entries: List<Channel>) {
                    items(entries, key = { it.id }) { channel ->
                        SimpleRow(if (channel.private) R.drawable.ms_lock_fill else R.drawable.ms_tag, channel.name,
                            options = state.subscriptions[channel.id]?.options, count = inbox?.channels?.get(channel.id)) { dispatch(Action.SelectChannel(channel)) }
                    }
                }
                val (pins, rest) = channels.partition { state.subscriptions[it.id]?.options?.pinned == true }
                rows(pins)
                if (preferences.enabled(Preference.ChannelFolders) == false) rows(rest)
                else folderSections(rest, folders.active, collapsed, query.isEmpty(), { collapsed = it },
                    { state.subscriptions[it.id]?.folder }, ::rows)
            } else if (recent) {
                items(rows, key = { it.latest.conversation.key }) { row ->
                    ConversationRow(row.latest, row.unread, me, availability = availability, count = row.count, visibility = row.visibility) {
                        dispatch(Action.Open(row.latest.conversation))
                    }
                }
            } else {
                items(groups, key = { it.first().conversation.key }) { messages ->
                    val count = inbox?.conversations?.get(messages.first().conversation.key)
                    val unread = if (inbox != null) count != null else messages.any { it.unread && it.sender.id !in state.mutedUsers }
                    ConversationRow(messages.first(), unread, me, availability = availability, count = count) {
                        dispatch(Action.Open(messages.first().conversation))
                    }
                }
            }
        }
        val lookingUpEmail = state.screen == Screen.Directory && state.recipients == null && '@' in query
        val noMessages = if (inInbox) entries.isEmpty() && inbox?.incomplete != true else if (recent) rows.isEmpty() else groups.isEmpty()
        if (!lookingUpEmail && noMessages && channels.isEmpty() && topics.isEmpty() && people.isEmpty() && !state.loading && state.problem == null) {
            item { Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) {
                val filtered = state.screen is Screen.Results && !inInbox || query.isNotBlank() || channel != null && state.topicFilter != TopicFilter() || recent && state.recentFilter.active
                Text(stringResource(if (filtered) R.string.no_matches else R.string.empty), color = palette.onSurfaceVariant)
            } }
        }
        if (state.more && (!inInbox || inbox == null)) item { Older(state.loading, dispatch) }
        if (state.historyLimited && (!inInbox || inbox == null)) item { HistoryLimit() }
    }
}

private fun <T> LazyListScope.folderSections(entries: List<T>, folders: List<ChannelFolder>, collapsed: Set<Long>,
    collapsible: Boolean, update: (Set<Long>) -> Unit, folderOf: (T) -> Long?, rows: (List<T>) -> Unit) {
    val ids = folders.mapTo(mutableSetOf()) { it.id }
    val sections = entries.groupBy { folderOf(it)?.takeIf(ids::contains) }
    for (folder in folders) {
        val section = sections[folder.id] ?: continue
        val folded = collapsible && folder.id in collapsed
        item(key = "folder:${folder.id}") {
            FolderHeading(folder.name, section.size, folded, collapsible) {
                update(if (folded) collapsed - folder.id else collapsed + folder.id)
            }
        }
        if (!folded) rows(section)
    }
    val other = sections[null] ?: return
    if (sections.size > 1) item { FolderHeading(stringResource(R.string.no_folder), other.size, false, false) {} }
    rows(other)
}

@Composable
internal fun HistoryLimit() {
    Text(stringResource(R.string.history_limited), Modifier.fillMaxWidth().padding(16.dp),
        style = type.bodyMedium, color = palette.onSurfaceVariant)
}

@Composable
internal fun Older(loading: Boolean, dispatch: (Action) -> Unit) {
    TextButton({ dispatch(Action.Older) }, Modifier.fillMaxWidth(), enabled = !loading, shape = control) {
        Text(stringResource(R.string.older), style = type.titleSmall)
    }
}

@Composable
private fun SimpleRow(icon: Int, title: String, policy: TopicVisibility? = null, options: ChannelOptions? = null,
                      count: Int? = null, mentions: Int = 0,
                      detail: StatusLine? = null, profile: (() -> Unit)? = null, onClick: () -> Unit) {
    val muted = policy == TopicVisibility.Muted || options?.muted == true
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (profile != null) Tool(icon, stringResource(R.string.profile_of, title), profile)
        else Symbol(icon, color = palette.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
            Text(title, style = type.bodyLarge, color = if (muted) palette.onSurfaceVariant else palette.onSurface)
            StatusText(detail)
        }
        if (options != null) ChannelColor(options)
        if (options?.pinned == true) Text(stringResource(R.string.pinned), style = type.labelSmall, color = palette.secondary)
        if (policy == TopicVisibility.Followed) Text(stringResource(R.string.followed), style = type.labelSmall, color = palette.secondary)
        if (muted) Text(stringResource(R.string.muted), style = type.labelSmall, color = palette.onSurfaceVariant)
        if (count != null) UnreadCount(count, mentions)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(start = 49.dp), color = palette.outlineVariant)
}

@Composable
private fun ConversationRow(message: Message?, unread: Boolean, me: Person, expanded: Boolean = false,
                            availability: AvailabilityState? = null, count: UnreadRow? = null,
                            visibility: TopicVisibility? = null, onClick: () -> Unit) {
    val chat = count?.chat ?: requireNotNull(message).conversation
    val hidden = LocalMutedUsers.current
    val channel = (chat as? Conversation.Thread)?.channel
    val muted = palette.onSurfaceVariant
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Symbol(when {
                channel != null -> R.drawable.ms_tag
                chat is Conversation.Direct && chat.people.size > 1 -> R.drawable.ms_group
                else -> R.drawable.ms_chat_bubble
            }, Modifier.size(16.dp), muted)
            val person = (chat as? Conversation.Direct)?.people?.singleOrNull()?.takeUnless { it.id in hidden }
            val status = if (person == null) null else availability?.description(person)
            StatusText(status, Modifier.weight(1f), channel?.name ?: stringResource(R.string.direct_messages), type.labelMedium, maxLines = 1)
            if (visibility == TopicVisibility.Muted || visibility == TopicVisibility.Followed) {
                Text(stringResource(if (visibility == TopicVisibility.Muted) R.string.muted else R.string.followed), color = muted, style = type.labelSmall)
            }
            if (message != null) Text(timeLabel(message.timestamp), color = muted, style = type.labelSmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(chat.displayTitle(), Modifier.weight(1f), style = type.titleMedium,
                fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count != null) UnreadCount(count.count, count.mentions)
            else if (unread) UnreadDot(Modifier.padding(start = 8.dp))
        }
        if (message == null) return@Column
        if (message.sender.id in hidden) Text(stringResource(R.string.muted_message), color = muted, style = type.bodyMedium)
        else if (message.collapsed) Text(stringResource(R.string.collapsed_message), color = muted, style = type.bodyMedium)
        else {
            val from = if (message.sender.id == me.id) stringResource(R.string.you) else message.sender.name.substringBefore(' ')
            Text(stringResource(R.string.preview, from, message.preview),
                color = muted, style = type.bodyMedium, maxLines = if (expanded) 4 else 1, overflow = TextOverflow.Ellipsis)
        }
    }
    HorizontalDivider(Modifier.padding(start = 16.dp), color = palette.outlineVariant)
}

@Composable
internal fun UnreadCount(count: Int, mentions: Int = 0) {
    val label = if (mentions > 0) stringResource(R.string.unread_with_mentions, count, mentions)
        else stringResource(R.string.unread_count, count)
    Text(if (mentions > 0) "@ $count" else count.toString(),
        Modifier.clearAndSetSemantics { contentDescription = label }.background(palette.surfaceContainerHigh, control)
            .padding(horizontal = 6.dp, vertical = 2.dp), style = type.labelMedium, color = palette.onSurface)
}

@Composable
internal fun UnreadDot(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.unread)
    Box(modifier.size(8.dp).background(palette.secondary, CircleShape).semantics { contentDescription = label })
}
