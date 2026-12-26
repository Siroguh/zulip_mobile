package chat.zurill.android.workspace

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun Browser(state: Workspace, me: Person, availability: AvailabilityState, query: String, dispatch: (Action) -> Unit,
                     folders: FolderState, preferences: PreferenceState, inbox: Inbox?, counters: Map<Long, ChannelCounter>,
                     openFolders: () -> Unit, openDefaults: () -> Unit, savePosition: (Long, BrowserPosition?) -> Unit, modifier: Modifier,
                     refresh: () -> Unit, prefetch: suspend (Long, List<Pair<Conversation, Long>>) -> Unit,
                     directIndex: DirectIndex, deleteItem: ChatDeletionItem, channelInfo: (Channel) -> Unit) {
    val emptyTopic = LocalEmptyTopic.current
    val recent = state.screen == Screen.Home(Tab.Recent)
    val inInbox = (state.screen as? Screen.Results)?.inbox == true
    val visible = remember(inInbox, state.messages, state.mutedUsers, state.screen) {
        if (inInbox) state.browsableMessages() else emptyList()
    }
    val direct = state.screen == Screen.Home(Tab.Direct)
    val summaries = remember(recent, direct, state.messages, state.outgoing, state.policies, state.subscriptions,
        state.mutedUsers, state.unreads, emptyTopic, me.id, if (direct) inbox else null) {
        if (recent || direct) ConversationSummaries(state, me.id, emptyTopic, inbox) else null
    }
    val matches = remember(summaries, state.recentFilter, query) {
        summaries?.search(if (recent) state.recentFilter else RecentFilter(query = query))
    }
    var completed by remember(matches) { mutableStateOf<List<RecentRow>?>(null) }
    val rows = completed ?: matches?.rows.orEmpty()
    val position = state.browserPosition
    // A cold list has no Back-stack rows. Wait for its first page before resolving
    // the saved key; an empty LazyColumn would otherwise consume the initial offset.
    if (position != null && state.loading && state.messages.isEmpty() && state.topics.isEmpty() &&
        (!inInbox || inbox == null) && state.screen != Screen.Home(Tab.Channels)) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val start = remember { position?.indexIn(rows) ?: 0 }
    val list = rememberLazyListState(start, position?.offset ?: 0)
    fun location(scrolling: Boolean = false): BrowserPosition? {
        val index = list.firstVisibleItemIndex
        val offset = if (scrolling) 0 else list.firstVisibleItemScrollOffset
        val key = if (recent || direct) list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String else null
        return if (index == 0 && offset == 0) null else BrowserPosition(index, offset, key)
    }
    val searching = matches?.searching == true && completed == null
    if (state.screen != Screen.Directory) {
        val visit = state.visit
        DisposableEffect(list) { onDispose { savePosition(visit, location()) } }
        if (!searching && !state.loading) LaunchedEffect(list, visit, state.inboxFilter, state.channelFilter) {
            snapshotFlow { list.layoutInfo.totalItemsCount to location(list.isScrollInProgress) }.collect { (size, at) ->
                if (size > 0) savePosition(visit, at)
            }
        }
    }
    // On Back the saved result may be absent until its text preview is ready.
    var pendingPosition by remember { mutableStateOf(position.takeIf { searching }) }
    if (matches != null && searching) LaunchedEffect(matches) {
        val result = matches.complete()
        completed = result
        val restore = pendingPosition
        pendingPosition = null
        // A newer match can precede the first visible result. Keep the top in view
        // unless the reader has already scrolled down.
        if (!list.isScrollInProgress) {
            if (restore != null && !list.lastScrolledForward && !list.lastScrolledBackward) {
                list.requestScrollToItem(restore.indexIn(result), restore.offset)
            } else if (!list.canScrollBackward) list.requestScrollToItem(0)
        }
    }
    val inChannels = state.screen == Screen.Home(Tab.Channels)
    val active = remember(folders.items, inChannels, inInbox) { if (inChannels || inInbox) folders.active else emptyList() }
    val ordered = remember(inChannels, state.subscriptions) { if (inChannels) state.orderedSubscriptions else emptyList() }
    val grouped = preferences.enabled(Preference.ChannelFolders) != false
    val channelList = remember(ordered, active, grouped) { if (inChannels) ChannelList(ordered, active, grouped) else null }
    val inactive = remember(channelList, state.unreads, state.reactivatedChannels, preferences.featureLevel,
        preferences.values[Preference.InactiveChannels]) {
        if (inChannels) state.inactiveChannelIds(preferences) else emptySet()
    }
    val channels = remember(channelList, query, inactive) { channelList?.matching(query, inactive) }
    val channel = (state.screen as? Screen.Topics)?.channel
    val order = channel?.let { state.topicOrder(it, preferences) }
    val ranked = remember(state.topics, order) { order?.let { state.topics.orderedBy(it) } }
    val muted = channel?.let { state.subscriptions[it.id]?.options?.muted == true }
    val topicList = remember(ranked, channel, muted, state.policies) {
        if (ranked == null || channel == null) null else TopicList(ranked, channel.id, muted == true, state.policies)
    }
    val topics = remember(topicList, state.topicFilter, emptyTopic) {
        topicList?.matching(state.topicFilter, emptyTopic).orEmpty()
    }
    val people = remember(state.people, query, state.recipients != null, state.mutedUsers) {
        state.people.filter { it.id !in state.mutedUsers && (state.recipients == null || it.id != me.id) && it.name.contains(query, true) }
    }
    val groups = remember(directIndex, state.people, state.mutedUsers, state.screen, me) {
        if (state.screen == Screen.Directory) directIndex.resolve(me, state.people.associateBy { it.id }, state.mutedUsers, groupsOnly = true)
        else emptyList()
    }
    val suggestions = remember(groups, query, state.recipients) {
        if (query.isBlank() && state.recipients.isNullOrEmpty()) emptyList()
        else groups.matchingDirects(query, state.recipients.orEmpty().mapTo(mutableSetOf()) { it.id }).take(3)
    }
    val level = preferences.featureLevel
    var review by remember(state.visit) { mutableStateOf<CounterRead?>(null) }
    var unread by remember(state.visit) { mutableStateOf<ListedUnread?>(null) }
    val mark: ((Feed) -> Unit)? = if (level >= 155 && state.mutesLoaded && state.unreads != null && !state.markingRange && state.changing == null)
        { target -> review = state.counterRead(target, level) } else null
    fun markChat(chat: Conversation): (() -> Unit)? {
        if (mark == null || chat.key in state.topicMoves) return null
        if (chat is Conversation.Thread && (chat.topic.isEmpty() && level < 334 ||
                state.subscriptions[chat.channel.id]?.channel != chat.channel)) return null
        return { mark(Feed.Chat(chat)) }
    }
    fun rowKeys(chat: Conversation): Modifier {
        if (chat !is Conversation.Thread || state.subscriptions[chat.channel.id]?.channel != chat.channel) return Modifier
        return Modifier.topicKeys(chat, dispatch, inTopics = channel != null)
    }
    review?.let { request ->
        if (state.counterRead(request.target, level) == request) {
            ReadCounterDialog(request, { review = null }) {
                review = null
                dispatch(Action.ReadCounter(request))
            }
        } else LaunchedEffect(request) { review = null }
    }
    @Composable fun RangeChoice(target: Feed, close: () -> Unit) {
        if (mark == null) return
        val read = state.counterRead(target, level)
        val restore = if (read == null) state.listedUnread(target, level) else null
        if (read == null && restore == null) return
        DropdownMenuItem(text = { Text(stringResource(if (read != null) R.string.mark_all_read else R.string.mark_all_unread)) },
            onClick = { close(); review = read; unread = restore })
    }
    var participantsFor by remember(state.visit) { mutableStateOf<String?>(null) }
    val selected = participantsFor?.let { key -> rows.find { it.latest.conversation.key == key } }
    if (selected != null && selected.participants.isNotEmpty()) {
        val close = { participantsFor = null }
        AlertDialog(onDismissRequest = close, containerColor = palette.surface,
            title = { Text(stringResource(R.string.recent_participants), style = type.titleLarge) },
            text = { Column {
                Text(destinationLabel(selected.latest.conversation), style = type.titleSmall)
                Text(stringResource(R.string.recent_participants_hint), Modifier.padding(vertical = 8.dp),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(selected.participants, key = { it.id }) { person ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                            close(); dispatch(Action.ViewProfile(person))
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Text(person.displayName(), Modifier.weight(1f), style = type.bodyLarge)
                            if (person.id == me.id) Text(stringResource(R.string.you), style = type.labelMedium, color = palette.onSurfaceVariant)
                        }
                    }
                }
            } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
    } else if (participantsFor != null) LaunchedEffect(participantsFor) { participantsFor = null }
    @Composable fun Options(chat: Conversation.Thread, anchor: Long?, menu: Boolean, show: (Boolean) -> Unit,
                            preview: (() -> Unit)? = null) {
        TopicOptions(chat, state, level, dispatch, anchor, menu, show) { close ->
            PreviewItem(preview)
            if (recent && rows.any { it.latest.conversation.key == chat.key && it.participants.isNotEmpty() }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.recent_participants)) }, onClick = { close(); participantsFor = chat.key })
            }
            RangeChoice(Feed.Chat(chat), close)
            deleteItem(chat, anchor, close)
        }
    }
    unread?.let { request ->
        if (state.listedUnread(request.target, level) == request && mark != null) {
            val label = when (val target = request.target) {
                is Feed.ChannelHistory -> stringResource(R.string.whole_channel, target.channel.name)
                is Feed.Chat -> destinationLabel(target.conversation)
                else -> return@let
            }
            AlertDialog(onDismissRequest = { unread = null }, containerColor = palette.surface,
                title = { Text(stringResource(R.string.mark_all_unread), style = type.titleLarge) },
                text = { Text(stringResource(R.string.range_scope, label)) },
                confirmButton = { TextButton({ unread = null; dispatch(Action.MarkListedUnread(request)) }) { Text(stringResource(R.string.mark_unread)) } },
                dismissButton = { TextButton({ unread = null }) { Text(stringResource(R.string.cancel)) } })
        } else LaunchedEffect(request) { unread = null }
    }
    val filter = state.inboxFilter
    val includeMuted = filter.topics == RecentTopics.All
    val entries = remember(inInbox, inbox, includeMuted, if (inbox == null) visible else null, state.mutedUsers) {
        when {
            !inInbox -> emptyList()
            inbox == null -> state.inboxPage()
            includeMuted -> state.inbox(me, includeMutedTopics = true)?.rows.orEmpty()
            else -> inbox.rows
        }
    }
    val inboxChannels = remember(inInbox, state.subscriptions) { if (inInbox) state.channels else emptyList() }
    val unreadSummaries = remember(entries, emptyTopic, state.subscriptions, state.policies, state.mutedUsers, preferences.topicOrder) {
        if (entries.isEmpty()) null else InboxSummaries(state, entries, preferences, emptyTopic, inboxChannels)
    }
    val sections = remember(unreadSummaries, filter.topics, filter.query) {
        unreadSummaries?.sections(filter) ?: InboxSections(emptyList(), emptyList())
    }
    val groupInbox = preferences.enabled(Preference.InboxFolders) == true && active.isNotEmpty()
    val inboxFolders = remember(sections, active, state.subscriptions, groupInbox) {
        if (inInbox && groupInbox) sections.channels.inFolders(active) { state.subscriptions[it.channel.id]?.folder } else null
    }
    val previews = remember(visible, inInbox) { if (inInbox) visible.associateBy { it.id } else emptyMap() }
    // Keep the initial Back position. A subsequent change of results starts at the top.
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(query, if (recent) state.recentFilter else null, state.topicFilter, order, filter.topics, filter.query) {
        if (started) {
            pendingPosition = null
            list.scrollToItem(0)
        }
        started = true
    }
    if ((recent || direct || channel != null || inInbox) && !state.loading && !searching && state.problem == null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val unread = remember(entries) { entries.associateBy { it.chat.key } }
        LaunchedEffect(lifecycle, list, rows, topics, channel, state.newer, unread, state.visit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow {
                    val items = list.layoutInfo.visibleItemsInfo
                    // Folding or filtering Inbox can replace every row at the same indices.
                    if (inInbox) items.map { it.key } else if (items.isEmpty()) null else items.first().index..items.last().index
                }.collectLatest { viewport ->
                    // Skip rows passing through during a fling. Resolve destinations
                    // only after the visible range settles, never on every frame.
                    if (viewport == null) return@collectLatest
                    delay(220)
                    val items = list.layoutInfo.visibleItemsInfo
                    val ordered = if (list.lastScrolledForward) items.asReversed() else items
                    val chats = ordered.mapNotNull { item ->
                        val index = item.index - if (state.newer) 1 else 0
                        if (inInbox) {
                            val row = unread[item.key as? String ?: return@mapNotNull null] ?: return@mapNotNull null
                            row.chat to row.last
                        } else if (channel != null) {
                            val topic = topics.getOrNull(index)?.topic?.takeIf { it.lastMessageId == item.key } ?: return@mapNotNull null
                            Conversation.Thread(channel, topic.name) to topic.lastMessageId
                        } else {
                            val row = rows.getOrNull(index)?.takeIf { it.latest.conversation.key == item.key && it.match == null }
                                ?: return@mapNotNull null
                            row.latest.conversation to row.latest.id
                        }
                    }
                    if (chats.isNotEmpty()) prefetch(state.visit, chats)
                }
            }
        }
    }
    RefreshList(modifier.fillMaxSize(), list, state.loading, refresh, fill = true,
        older = if (state.more && (!inInbox || inbox == null)) ({ dispatch(Action.Older) }) else null,
        newer = if (state.newer) ({ dispatch(Action.Newer) }) else null, autoPage = !searching && state.problem == null) {
        if (state.newer) item {
            TextButton({ dispatch(Action.Newer) }, Modifier.fillMaxWidth(), enabled = !state.loading) {
                Text(stringResource(R.string.newer))
            }
        }
        when (val screen = state.screen) {
            is Screen.Results -> {
                if (inbox?.incomplete == true) item {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.unread_incomplete), style = type.bodySmall, color = palette.onSurfaceVariant)
                        TextButton({ dispatch(Action.Find((state.feed as Feed.Results).query.text)) }) { Text(stringResource(R.string.search_unreads)) }
                    }
                }
                fun rows(rows: List<UnreadRow>, grouped: Boolean = false) {
                    items(rows, key = { it.chat.key }) { entry ->
                        val preview = previews[entry.last]?.takeIf { it.conversation.key == entry.chat.key && it.unread }
                        ConversationRow(preview, true, me, preview != null && state.canPreviewLinkedMedia(preview),
                            availability = availability, count = entry,
                            modifier = rowKeys(entry.chat), deleteItem = deleteItem,
                            visibility = entry.chat.visibility(state.policies, state.subscriptions), grouped = grouped, mark = markChat(entry.chat),
                            options = { chat, menu, show, open -> Options(chat, entry.last, menu, show, open) }) {
                            dispatch(Action.OpenUnread(entry.chat.key))
                        }
                    }
                }
                rows(sections.direct)
                val foldable = filter.query.isBlank()
                fun channels(list: List<InboxChannel>) {
                    for ((source, threads) in list) {
                        val folded = foldable && source.id in filter.foldedChannels
                        item("inbox:${source.id}") {
                            FolderHeading("#${source.name}", threads.sumOf { it.count }, folded, foldable, unread = true, channel = source,
                                mark = mark?.let { read -> { read(Feed.ChannelHistory(source)) } }) {
                                val ids = if (folded) filter.foldedChannels - source.id else filter.foldedChannels + source.id
                                dispatch(Action.FilterInbox(filter.copy(foldedChannels = ids)))
                            }
                        }
                        if (!folded) rows(threads, grouped = true)
                    }
                }
                if (inboxFolders != null) {
                    folderSections(inboxFolders, filter.foldedFolders, foldable,
                        { dispatch(Action.FilterInbox(filter.copy(foldedFolders = it))) }) { channels(it.rows) }
                } else channels(sections.channels)
            }
            is Screen.Topics -> items(topics, key = { it.topic.lastMessageId }) { row ->
                val topic = row.topic
                val policy = row.visibility
                val chat = Conversation.Thread(screen.channel, topic.name)
                val count = state.topicUnread(chat)
                SimpleRow(R.drawable.ms_chat_bubble, topic.name.ifEmpty { emptyTopic }, policy, count = count?.count,
                    modifier = rowKeys(chat),
                    mentions = count?.mentions ?: 0, dot = policy == TopicVisibility.Muted,
                    mark = count?.let { markChat(chat) }, trailing = { menu, show ->
                        Options(chat, topic.lastMessageId, menu, show)
                    }) { dispatch(Action.Open(chat)) }
            }
            Screen.Directory -> {
                if (suggestions.isNotEmpty()) item {
                    Text(stringResource(R.string.existing_groups), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = type.labelMedium, color = palette.onSurfaceVariant)
                }
                items(suggestions, key = { it.key }) { chat ->
                    SimpleRow(R.drawable.ms_group, chat.displayTitle()) { dispatch(Action.Open(chat)) }
                }
                items(people, key = { it.id }) { person ->
                    if (state.recipients != null) RecipientRow(person, state.recipients.orEmpty().any { it.id == person.id },
                        availability.description(person), dispatch)
                    else SimpleRow(R.drawable.ms_account_circle, person.displayName(), detail = availability.description(person),
                        profile = { dispatch(Action.ViewProfile(person)) }) {
                        dispatch(Action.Open(Conversation.Direct.of(listOf(person), me)))
                    }
                }
            }
            else -> if (channels != null) {
                item {
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        if (folders.limits != null) TextButton(openFolders) { Text(stringResource(R.string.channel_folders)) }
                        TextButton(openDefaults) { Text(stringResource(R.string.default_channels)) }
                    }
                }
                fun rows(entries: List<Subscription>) {
                    items(entries, key = { it.channel.id }) { subscription ->
                        val channel = subscription.channel
                        val counter = counters[channel.id]
                        SimpleRow(if (channel.private) R.drawable.ms_lock_fill else R.drawable.ms_tag, channel.name,
                            options = subscription.options, count = counter?.count,
                            dot = counter?.dot == true, mark = mark?.takeIf { counter != null }?.let { read ->
                                { read(Feed.ChannelHistory(channel)) }
                            }, trailing = { menu, show ->
                                ChannelRowMenu(channel, dispatch, menu, show, channelInfo) { close -> RangeChoice(Feed.ChannelHistory(channel), close) }
                            }) { dispatch(Action.SelectChannel(channel)) }
                    }
                }
                rows(channels.pinned)
                val selection = state.channelFilter
                folderSections(channels.sections, selection.foldedFolders, query.isBlank(),
                    { dispatch(Action.FilterChannels(selection.copy(foldedFolders = it))) }) { section ->
                    rows(section.rows)
                    if (section.inactive.isNotEmpty()) {
                        val key = section.inactiveKey(grouped)
                        val expanded = key in selection.revealedInactive
                        item("inactive:$key") {
                            val nested = section.folder != null || channels.sections.size > 1
                            Box(Modifier.padding(start = if (nested) 16.dp else 0.dp)) {
                                FolderHeading(stringResource(R.string.inactive_channels), section.inactive.size, !expanded, true) {
                                    dispatch(Action.FilterChannels(selection.toggleInactive(key)))
                                }
                            }
                        }
                        if (expanded) rows(section.inactive)
                    }
                }
            } else {
                items(rows, key = { it.latest.conversation.key }) { row ->
                    val match = row.match?.takeIf { it.message.id > 0 && !it.message.collapsed && it.message.conversation.key !in state.topicMoves }
                    ConversationRow(row.latest, row.unread, me, state.canPreviewLinkedMedia(match?.message ?: row.latest),
                        availability = availability, count = row.count, visibility = row.visibility,
                        modifier = rowKeys(row.latest.conversation), match = match, deleteItem = deleteItem,
                        participants = row.participants, showParticipants = { participantsFor = row.latest.conversation.key },
                        mark = row.count?.let { markChat(it.chat) },
                        options = { chat, menu, show, open -> Options(chat, row.latest.id.takeIf { it > 0 }, menu, show, open) }) {
                        if (match != null) dispatch(Action.OpenMatch(state.visit, match)) else dispatch(Action.Open(row.latest.conversation))
                    }
                }
            }
        }
        val lookingUpEmail = state.screen == Screen.Directory && state.recipients == null && '@' in query
        val noMessages = if (inInbox) sections.empty && inbox?.incomplete != true else rows.isEmpty()
        if (searching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (!lookingUpEmail && noMessages && channels?.empty != false && topics.isEmpty() && people.isEmpty() && suggestions.isEmpty() && !state.loading && state.problem == null) {
            item { Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) {
                val filtered = query.isNotBlank() || channel != null && state.topicFilter != TopicFilter() || recent && state.recentFilter.active ||
                    inInbox && filter.filtered
                Text(stringResource(if (filtered) R.string.no_matches else R.string.empty), color = palette.onSurfaceVariant)
            } }
        }
        if (state.more && (!inInbox || inbox == null)) item { Older(state.loading, dispatch) }
        if (state.historyLimited && (!inInbox || inbox == null)) item { HistoryLimit() }
    }
}

private fun <T> LazyListScope.folderSections(sections: List<FolderSection<T>>, collapsed: Set<Long>,
    collapsible: Boolean, update: (Set<Long>) -> Unit, rows: (FolderSection<T>) -> Unit) {
    for (group in sections) {
        val folder = group.folder
        if (folder == null) {
            if (sections.size > 1) item { FolderHeading(stringResource(R.string.no_folder), group.size, false, false) {} }
            rows(group)
            continue
        }
        val folded = collapsible && folder.id in collapsed
        item(key = "folder:${folder.id}") {
            FolderHeading(folder.name, group.size, folded, collapsible) {
                update(if (folded) collapsed - folder.id else collapsed + folder.id)
            }
        }
        if (!folded) rows(group)
    }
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
                      modifier: Modifier = Modifier,
                      count: Int? = null, mentions: Int = 0, dot: Boolean = false, mark: (() -> Unit)? = null,
                       detail: StatusLine? = null, profile: (() -> Unit)? = null, trailing: (@Composable (Boolean, (Boolean) -> Unit) -> Unit)? = null,
                      onClick: () -> Unit) {
    val muted = policy == TopicVisibility.Muted || options?.muted == true
    val label = stringResource(R.string.mark_destination_read, title)
    var menu by remember(title) { mutableStateOf(false) }
    val open = if (trailing == null) Modifier.clickable(onClick = onClick)
        else Modifier.combinedClickable(onClick = onClick, onLongClickLabel = stringResource(if (policy == null) R.string.channel_actions else R.string.topic_options, title),
            onLongClick = { menu = true })
    Row(modifier.fillMaxWidth().then(open).heightIn(min = 56.dp).padding(horizontal = 16.dp),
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
        if (policy == TopicVisibility.Unmuted) Text(stringResource(R.string.unmuted), style = type.labelSmall, color = palette.secondary)
        if (muted) Text(stringResource(R.string.muted), style = type.labelSmall, color = palette.onSurfaceVariant)
        if (count != null) RowCounter(count, mentions, label, mark, dot)
        if (trailing != null) trailing(menu) { menu = it } else Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(start = 49.dp), color = palette.outlineVariant)
}

@Composable
private fun ChannelRowMenu(channel: Channel, dispatch: (Action) -> Unit, menu: Boolean, show: (Boolean) -> Unit,
                           channelInfo: (Channel) -> Unit, range: @Composable (close: () -> Unit) -> Unit) {
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.channel_actions, channel.name)) { show(true) }
        DropdownMenu(menu, { show(false) }, containerColor = palette.surface) {
            DropdownMenuItem(text = { Text(stringResource(R.string.channel_topics)) },
                onClick = { show(false); dispatch(Action.OpenChannel(channel)) })
            DropdownMenuItem(text = { Text(stringResource(R.string.channel_feed)) },
                onClick = { show(false); dispatch(Action.OpenFeed(channel)) })
            DropdownMenuItem(text = { Text(stringResource(R.string.channel_info)) }, onClick = { show(false); channelInfo(channel) })
            CopyLinkItem(Screen.Topics(channel), null) { show(false) }
            ViewPinMenuItems(channel) { show(false) }
            if (menu) range { show(false) }
        }
    }
}

@Composable
private fun RowCounter(count: Int, mentions: Int, label: String, mark: (() -> Unit)?, dot: Boolean = false) {
    val action = if (mark == null) Modifier else Modifier.clickable(onClickLabel = label, onClick = mark)
    Box(action.sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
        if (dot) UnreadDot(label = stringResource(R.string.unread_count, count)) else UnreadCount(count, mentions)
    }
}

@Composable
private fun PreviewItem(open: (() -> Unit)?) {
    if (open != null) DropdownMenuItem(text = { Text(stringResource(R.string.preview_message)) }, onClick = open)
}

@Composable
private fun ConversationRow(message: Message?, unread: Boolean, me: Person, images: Boolean,
                            modifier: Modifier = Modifier, match: LocalMatch? = null,
                            participants: List<Person> = emptyList(), showParticipants: () -> Unit = {},
                            availability: AvailabilityState? = null, count: UnreadRow? = null,
                            visibility: TopicVisibility? = null, grouped: Boolean = false,
                            mark: (() -> Unit)?, deleteItem: ChatDeletionItem,
                            options: @Composable (Conversation.Thread, Boolean, (Boolean) -> Unit, (() -> Unit)?) -> Unit,
                            onClick: () -> Unit) {
    val chat = count?.chat ?: requireNotNull(message).conversation
    var menu by remember(chat.key) { mutableStateOf(false) }
    val muted = LocalMutedUsers.current
    val target = (match?.message ?: message)?.takeUnless { it.collapsed || it.sender.id in muted || chat.mutedDirect(muted) }
    var reviewing by remember(target) { mutableStateOf(false) }
    if (reviewing && target != null) PreviewDialog({ reviewing = false }) { ReviewListedMessage(target, images) }
    fun openPreview() {
        menu = false
        reviewing = true
    }
    val preview = if (target == null) null else ::openPreview
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val label = stringResource(if (chat is Conversation.Thread) R.string.topic_actions else R.string.conversation_actions)
        ConversationSummary(Modifier.weight(1f).combinedClickable(onClick = onClick, onLongClickLabel = label,
            onClickLabel = if (match != null) stringResource(R.string.view_in_context) else null, onLongClick = { menu = true }),
            chat, message, unread, me, availability, count, visibility, grouped, match, participants)
        if (count != null) RowCounter(count.count, count.mentions,
            stringResource(R.string.mark_destination_read, destinationLabel(chat)), mark)
        if (chat is Conversation.Thread) options(chat, menu, { menu = it }, preview)
        else Box {
            Tool(R.drawable.ms_more_vert, label) { menu = true }
            DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
                CopyLinkItem(Screen.Thread(chat), null) { menu = false }
                PreviewItem(preview)
                if (participants.isNotEmpty()) DropdownMenuItem(text = { Text(stringResource(R.string.recent_participants)) },
                    onClick = { menu = false; showParticipants() })
                if (mark != null) DropdownMenuItem(text = { Text(stringResource(R.string.mark_all_read)) }, onClick = { menu = false; mark() })
                if (menu) deleteItem(chat, message?.id ?: count?.last) { menu = false }
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 16.dp), color = palette.outlineVariant)
}

@Composable
internal fun ChannelSymbol(channel: Channel) {
    val label = if (channel.private) stringResource(R.string.private_channel) else null
    val icon = if (channel.private) R.drawable.ms_lock_fill else R.drawable.ms_tag
    Symbol(icon, Modifier.size(16.dp).semantics { if (label != null) contentDescription = label }, palette.onSurfaceVariant)
}

@Composable
private fun ConversationSummary(modifier: Modifier, chat: Conversation, message: Message?, unread: Boolean, me: Person,
                                availability: AvailabilityState?, count: UnreadRow?, visibility: TopicVisibility?, grouped: Boolean,
                                match: LocalMatch?, participants: List<Person>) {
    val hidden = LocalMutedUsers.current
    val channel = (chat as? Conversation.Thread)?.channel
    val muted = palette.onSurfaceVariant
    Column(modifier.heightIn(min = 48.dp)
        .padding(start = if (grouped) 48.dp else 16.dp, end = if (count != null) 4.dp else 16.dp, top = 13.dp, bottom = 13.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (!grouped) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (channel != null) ChannelSymbol(channel)
            else Symbol(if (chat is Conversation.Direct && chat.people.size > 1) R.drawable.ms_group else R.drawable.ms_chat_bubble,
                Modifier.size(16.dp), muted)
            val person = (chat as? Conversation.Direct)?.people?.singleOrNull()?.takeUnless { it.id in hidden }
            val status = if (person == null) null else availability?.description(person)
            StatusText(status, Modifier.weight(1f), channel?.name ?: stringResource(R.string.direct_messages), type.labelMedium, maxLines = 1)
            if (visibility == TopicVisibility.Muted || visibility == TopicVisibility.Followed) {
                Text(stringResource(if (visibility == TopicVisibility.Muted) R.string.muted else R.string.followed), color = muted, style = type.labelSmall)
            }
            if (message != null) Text(timeLabel(match?.message?.timestamp ?: message.timestamp), color = muted, style = type.labelSmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(chat.titleWithStatus(), Modifier.weight(1f), style = type.titleMedium,
                fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (grouped && visibility != null && visibility != TopicVisibility.Default) {
                Text(stringResource(visibility.label), Modifier.padding(horizontal = 6.dp), style = type.labelSmall, color = muted)
            }
            if (unread && count == null) UnreadDot(Modifier.padding(start = 8.dp))
        }
        if (message == null) return@Column
        if (participants.size > 1 && chat is Conversation.Thread && match == null) {
            val names = participants.take(3).map { if (it.id == me.id) stringResource(R.string.you) else it.displayName(it.name.substringBefore(' ')) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Symbol(R.drawable.ms_group, Modifier.size(15.dp), muted)
                Text(names.joinToString(", "), Modifier.weight(1f, fill = false), style = type.labelSmall, color = muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (participants.size > names.size) Text("+${participants.size - names.size}", style = type.labelSmall, color = muted)
            }
        }
        if (match != null && match.message.sender.id !in hidden) {
            val name = if (match.message.sender.id == me.id) stringResource(R.string.you) else match.message.sender.displayName(match.message.sender.name.substringBefore(' '))
            val prefix = if (match.sender) stringResource(R.string.local_match_sender, "") else stringResource(R.string.preview, name, "")
            SummaryText(match.runs, 2, prefix = prefix, query = match.excerpt.substring(match.range))
            Text(stringResource(R.string.local_view_match), style = type.labelMedium, color = muted)
        } else if (message.sender.id in hidden) Text(stringResource(R.string.muted_message), color = muted, style = type.bodyMedium)
        else if (message.collapsed) Text(stringResource(R.string.collapsed_message), color = muted, style = type.bodyMedium)
        else {
            val from = if (message.sender.id == me.id) stringResource(R.string.you) else message.sender.displayName(message.sender.name.substringBefore(' '))
            MessageSummary(message, 1, from = from, color = muted)
        }
    }
}

@Composable
internal fun ReadCounterDialog(review: CounterRead, cancel: () -> Unit, confirm: () -> Unit) {
    val explanation = when (val target = review.target) {
        is Feed.Chat -> stringResource(R.string.range_scope, destinationLabel(target.conversation))
        is Feed.ChannelHistory -> stringResource(R.string.mark_channel_review, target.channel.name)
        is Feed.Results -> stringResource(R.string.mark_combined_review)
        Feed.Directs -> stringResource(R.string.mark_direct_review)
        else -> return
    }
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(stringResource(R.string.mark_all_read), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(explanation)
            Text(if (review.incomplete) stringResource(R.string.mark_incomplete_review)
                else stringResource(R.string.unread_count, review.rows.sumOf { it.count }),
                style = type.labelMedium, color = palette.onSurfaceVariant)
        } }, confirmButton = { TextButton(confirm) { Text(stringResource(R.string.mark_read)) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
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
internal fun UnreadDot(modifier: Modifier = Modifier, label: String = stringResource(R.string.unread)) {
    Box(modifier.size(8.dp).background(palette.secondary, CircleShape).semantics { contentDescription = label })
}
