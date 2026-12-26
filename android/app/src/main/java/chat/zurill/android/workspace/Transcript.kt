package chat.zurill.android.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Reverse layouts align a row's bottom at zero offset. Show the start of tall posts instead. */
internal suspend fun LazyListState.showAnchor(index: Int, id: Long?, reverse: Boolean) {
    scrollToItem(index)
    if (!reverse) return
    val layout = layoutInfo
    val row = layout.visibleItemsInfo.find { it.key == id } ?: return
    scrollToItem(index, row.size - layout.viewportEndOffset + layout.afterContentPadding)
}

/** LazyColumn keeps the first visible key stable on its own. If that key goes
 * away, retain the next visible message at its old offset, even in reverse layout. */
@Composable
internal fun KeepReadingPosition(list: LazyListState, ids: List<Long>, leading: Int, positioned: Boolean) {
    val previous = remember(list) { mutableStateOf(ids) }
    SideEffect {
        val old = previous.value
        previous.value = ids
        if (!positioned || ids.isEmpty() || old == ids) return@SideEffect
        val visible = list.layoutInfo.visibleItemsInfo
        val first = visible.find { it.index == list.firstVisibleItemIndex }?.key as? Long ?: return@SideEffect
        if (old.binarySearch(first) < 0) return@SideEffect
        val (index, offset) = ids.replacementPosition(first) {
            visible.mapNotNull { row -> (row.key as? Long)?.let { it to row.offset } }
        } ?: return@SideEffect
        list.requestScrollToItem(index + leading, offset)
    }
}

@Composable
internal fun ColumnScope.Transcript(state: Workspace, store: WorkspaceStore, statuses: Map<Long, UserStatus>, list: LazyListState,
                                    searching: Boolean, expanded: Boolean, lookup: LookupPage?,
                                    focus: MessageFocus, replyFocus: FocusRequester, reply: (Message, Reply) -> Unit,
                                    refresh: () -> Unit, expand: () -> Unit) {
    val client = store.client
    val dispatch = store::dispatch
    val owner = LocalLifecycleOwner.current
    val screen = state.screen as? Screen.Thread
    val results = state.screen is Screen.Results
    val messages = remember(state.screen, state.messages, state.policies, state.subscriptions, state.mutedUsers) { state.transcriptMessages() }
    // Keep the entry point still while visible rows are automatically marked read.
    val unreadStart = if (messages.isNotEmpty()) remember(state.visit, state.jump) { state.unreadStart() } else null
    val ids = remember(messages) { messages.map { it.id } }
    val outgoing = state.outgoing
    val leading = outgoing.size + if (state.newer) 1 else 0
    // Keep a route to the conversation in sight even during a long run of replies.
    val headings = remember(screen, messages, results) {
        buildSet {
            if (screen != null || results) return@buildSet
            var last: String? = null
            var count = 0
            for (message in messages) {
                val key = message.conversation.key
                if (key != last || count == 3) {
                    add(message.id)
                    last = key
                    count = 0
                }
                count++
            }
        }
    }
    val target = if (state.jump == 0L) screen?.target ?: state.feedAnchor else state.feedAnchor
    val active by store.typing.active.collectAsStateWithLifecycle()
    val reasons by store.reports.options.collectAsStateWithLifecycle()
    val report by store.reports.state.collectAsStateWithLifecycle()
    val alerts by store.alerts.words.collectAsStateWithLifecycle()
    val preferences by store.preferences.state.collectAsStateWithLifecycle()
    val level = preferences.featureLevel
    val canUnread = state.canUnreadFrom(level)
    var unread by remember(state.visit) { mutableStateOf<UnreadFrom?>(null) }
    fun markFrom(message: Message): (() -> Unit)? {
        if (!canUnread || message.sender.id in state.mutedUsers || message.conversation.mutedDirect(state.mutedUsers) ||
            message.conversation.key in state.topicMoves) return null
        return { state.unreadFrom(message.id, level)?.let {
            if (screen != null) dispatch(Action.MarkUnreadFrom(it)) else unread = it
        } }
    }
    unread?.let { review ->
        if (state.unreadFrom(review.id, level) != review) LaunchedEffect(review) { unread = null }
        else AlertDialog(onDismissRequest = { unread = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.unread_from), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.screen.rangeLabel(), style = type.titleSmall)
                Text(stringResource(R.string.move_start, review.id, LocalClock.current.exact(review.timestamp)),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
                Text(stringResource(R.string.unread_from_scope))
            } },
            confirmButton = { TextButton({ unread = null; dispatch(Action.MarkUnreadFrom(review)) },
                enabled = !state.markingRange && state.changing == null) { Text(stringResource(R.string.mark_unread)) } },
            dismissButton = { TextButton({ unread = null }) { Text(stringResource(R.string.cancel)) } })
    }
    val reminders by store.schedule.reminders.collectAsStateWithLifecycle()
    val inlineNames = preferences.reactionNames == true
    val inspected = state.inspection?.takeIf { it.detail == Detail.Reactions }
    val selected = inspected?.let { view -> messages.messageById(view.id)?.takeUnless { it.collapsed } }
    val history = state.inspection?.info as? MessageInfo.History
    val participants = remember(state.inspection, messages, state.mutedUsers) {
        state.inspection?.takeIf { it.detail == Detail.Readers || it.detail == Detail.Voters }?.let { view ->
            view.participants(messages.messageById(view.id), state.mutedUsers)
        }
    }
    val names by store.transcriptPeople.state.collectAsStateWithLifecycle()
    val hidden = expanded || lookup != null
    LaunchedEffect(list, messages, state.mutedUsers, inlineNames, inspected, hidden, history, participants) {
        if (hidden) {
            store.transcriptPeople.show(emptySet())
            return@LaunchedEffect
        }
        snapshotFlow {
            if (inlineNames) list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long } else emptyList()
        }.collect { visible ->
            store.transcriptPeople.show(buildSet {
                selected?.reactions?.mapTo(this) { it.userId }
                history?.revisions?.mapNotNullTo(this) { it.author }
                participants?.let { addAll(it.ids) }
                for (id in visible) {
                    val row = messages.messageById(id) ?: continue
                    if (row.inlineReactions() && row.sender.id !in state.mutedUsers) row.reactions.mapTo(this) { it.userId }
                }
                removeAll(state.mutedUsers)
            })
        }
    }
    val typists = remember(screen?.chat?.key, active, messages, state.mutedUsers) {
        if (screen == null) return@remember emptyMap()
        val here = active.filter { it.key == screen.chat.key && it.sender !in state.mutedUsers }
        val participants = (screen.chat as? Conversation.Direct)?.people.orEmpty()
        here.groupBy({ it.editing }) { actor ->
            participants.find { it.id == actor.sender }
                ?: messages.find { it.sender.id == actor.sender }?.sender ?: Person(actor.sender, "#${actor.sender}")
        }
    }
    var positioned by remember(state.jump) { mutableStateOf(target == null && state.jump == 0L) }
    key(state.visit, state.jump) { KeepReadingPosition(list, ids, leading, positioned && !hidden) }
    val diagrams = if (screen != null) remember(list, state.visit) { mutableStateListOf<TranscriptDiagram>() } else null
    if (diagrams != null && positioned && !hidden && !searching) {
        PrepareNearbyDiagrams(state, store, list, diagrams)
    }
    // LazyColumn retains the offset by message key, provided the new page still
    // contains that row. Track the key independently of automatic read marking.
    LaunchedEffect(list, state.visit, state.newer, positioned, hidden) {
        if (!positioned || hidden) return@LaunchedEffect
        snapshotFlow {
            val first = list.firstVisibleItemIndex
            val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= first && it.key is Long }
            // Keep tracking the row during a fling, and capture the exact offset at rest.
            val offset = if (row?.index == first && !list.isScrollInProgress) list.firstVisibleItemScrollOffset else 0
            Triple(row?.key as? Long, offset, !state.newer && !list.canScrollBackward)
        }.collect { (id, offset, following) ->
            if (id != null) store.rememberReadingMessage(state.visit, id, offset, following)
        }
    }
    // The IME can pan the underlying list while a widget dialog is open. Keep the
    // card at its original offset, even if another message arrived during editing.
    val editingWidget = state.inspection?.detail in listOf(Detail.AddItem, Detail.RenameWidget)
    var widgetAnchor by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    LaunchedEffect(editingWidget) {
        if (editingWidget) {
            val first = list.firstVisibleItemIndex - leading
            widgetAnchor = ids.getOrNull(ids.lastIndex - first)?.let { it to list.firstVisibleItemScrollOffset }
        } else {
            val (id, offset) = widgetAnchor ?: return@LaunchedEffect
            widgetAnchor = null
            val index = ids.displayIndex(id)
            if (index >= 0) list.scrollToItem(index + leading, offset)
        }
    }
    // LazyColumn keeps the previous message anchored when a new row arrives. Wait for
    // the sent row itself before scrolling, including when its event beats the POST.
    var scrolledTo by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(outgoing.lastOrNull()?.id, hidden) {
        if (!hidden && outgoing.isNotEmpty()) list.scrollToItem(0)
    }
    LaunchedEffect(state.sentId, messages.lastOrNull()?.id, state.newer, hidden) {
        if (hidden) return@LaunchedEffect
        val sent = state.sentId ?: return@LaunchedEffect
        if (sent != scrolledTo && !state.newer && ids.binarySearch(sent) >= 0) {
            list.scrollToItem(0)
            scrolledTo = sent
            positioned = true
        }
    }
    val reading by store.reading.state.collectAsStateWithLifecycle()
    val enabled = reading.policy?.automatic(state.screen) == true
    val automatic = enabled && !state.pausedForLink
    // A rejected automatic read restores its dot. Retry on the next visit or viewport
    // change, never in a loop triggered by the rollback itself.
    LaunchedEffect(owner, list, ids, automatic, state.jump, hidden) {
        if (hidden) return@LaunchedEffect
        if (!positioned && state.messages.isNotEmpty()) {
            val index = ids.displayIndex(target)
            val offset = state.feedOffset?.takeIf { state.jump == 0L }
            if (index < 0) list.scrollToItem(0)
            else if (offset != null) list.scrollToItem(index + leading, offset)
            else list.showAnchor(index + leading, target, !results)
            positioned = true
        }
        if (automatic) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long } }.collect { ids ->
                dispatch(Action.Seen(ids))
            }
        }
    }
    if (lookup != null && screen != null) LookupMessages(lookup, store.lookup, state, screen.chat, client.uploadHost, statuses)
    if (!hidden && !searching && state.jump == 0L && screen?.target != null && !state.loading && state.problem == null &&
        ids.displayIndex(target) < 0) {
        Text(stringResource(R.string.anchor_missing), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            style = type.bodySmall, color = palette.onSurfaceVariant)
    }
    if (!hidden && !searching && enabled && state.pausedForLink) {
        Row(Modifier.fillMaxWidth().background(palette.surfaceContainerHigh).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.paused_for_link), Modifier.weight(1f), style = type.bodySmall, color = palette.onSurfaceVariant)
            TextButton({ dispatch(Action.ResumeReading(state.visit)) }) { Text(stringResource(R.string.resume_reading)) }
        }
    }
    if (!hidden) Box(Modifier.weight(1f).fillMaxWidth()) {
        focus.Bind(list, messages, ids, state, positioned, leading, dispatch)
        @Composable fun row(message: Message, local: Outgoing? = null, muted: Boolean = false) {
            val channel = (message.conversation as? Conversation.Thread)?.channel
            MessageRow(message, state.senderDetails(message, client.organization, statuses), client, focus,
                channel != null && state.subscriptions[channel.id]?.channel == channel,
                screen == null, state.changing != null || message.id in state.updating || state.markingRange, dispatch, state.canHideLinkPreviews,
                state.messageRules, state.permissionVersion, store::messageAccess, if (inlineNames) names.people else emptyMap(),
                if (message.alerted) alerts else emptyList(), if (reasons.isEmpty()) null else { { store.reports.open(message) } },
                if (local == null) markFrom(message) else null, { store.links.context(message, state.visit) },
                if (local != null || muted || message.conversation.mutedDirect(state.mutedUsers)) null else { kind -> reply(message, kind) }, local,
                linkedMedia = local == null && state.canPreviewLinkedMedia(message))
        }
        RefreshList(Modifier.fillMaxSize().then(focus.viewportKeys()), list, state.loading, refresh, fill = true,
            older = if (state.more) ({ dispatch(Action.Older) }) else null,
            newer = if (state.newer) ({ dispatch(Action.Newer) }) else null,
            autoPage = positioned && state.problem == null, reverseLayout = !results,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp, if (results) Alignment.Top else Alignment.Bottom)) {
            items(outgoing.asReversed(), key = { it.id.toString() }) { row(it.preview, local = it) }
            if (state.newer) item {
                TextButton({ dispatch(Action.Newer) }, Modifier.fillMaxWidth(), enabled = !state.loading) {
                    Text(stringResource(R.string.newer))
                }
            }
            itemsIndexed(messages.asReversed(), key = { _, message -> message.id }) { index, message ->
                val highlight = if (message.id == target) Modifier.background(palette.secondary.copy(alpha = .09f), control) else Modifier
                Column(highlight) {
                    if (!results) {
                        val previous = messages.getOrNull(messages.lastIndex - index - 1)
                        DayBoundary(message.timestamp, previous?.timestamp)
                        if (message.id == unreadStart) TranscriptHeading(stringResource(R.string.first_unread), unread = true)
                    }
                    if (results || message.id in headings) FeedDestination(message) { dispatch(Action.Open(message.conversation, message.id)) }
                    val muted = message.sender.id in state.mutedUsers
                    var revealed by remember(muted, message.html) { mutableStateOf(false) }
                    if (muted) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.muted_message), Modifier.weight(1f), color = palette.onSurfaceVariant, style = type.bodyMedium)
                        TextButton({ revealed = !revealed }) {
                            Text(stringResource(if (revealed) R.string.hide_message else R.string.reveal_message))
                        }
                    }
                    if (!muted || revealed) {
                        CompositionLocalProvider(LocalTranscriptDiagrams provides diagrams) { row(message, muted = muted) }
                        if (!message.collapsed) reminders[message.id]?.forEach { mark ->
                            TextButton({ store.schedule.open(ScheduleKind.Reminders, mark.id) }) {
                                Text(stringResource(if (mark.failed) R.string.reminder_failed else R.string.reminder_at, timeLabel(mark.at, true)),
                                    style = type.labelMedium, color = if (mark.failed) palette.error else palette.onSurfaceVariant)
                                Symbol(R.drawable.ms_chevron_right, Modifier.size(16.dp), palette.onSurfaceVariant)
                            }
                        }
                    }
                    typists[message.id]?.let { TypingLabel(it, editing = true) }
                }
            }
            if (state.more) item { Older(state.loading, dispatch) }
            if (state.historyLimited) item { HistoryLimit() }
        }
        if (messages.isEmpty() && outgoing.isEmpty() && !state.loading && state.problem == null && !state.historyLimited) {
            Text(stringResource(when {
                state.messages.isNotEmpty() -> R.string.muted_page
                results -> R.string.no_matches
                else -> R.string.empty
            }),
                Modifier.align(Alignment.Center).padding(24.dp), color = palette.onSurfaceVariant)
        }
        val away by remember { derivedStateOf { list.canScrollBackward } }
        if (away || state.newer) Surface(Modifier.align(Alignment.BottomEnd).padding(12.dp), shape = control, color = palette.surfaceContainerHigh) {
            Tool(if (results) R.drawable.ms_arrow_upward else R.drawable.ms_arrow_downward, stringResource(R.string.latest)) {
                dispatch(Action.JumpBoundary(oldest = false))
            }
        }
    }
    if (!hidden && !searching && positioned && !results && !state.pausedForLink) {
        val bottom by remember(list) { derivedStateOf { !list.canScrollBackward && !list.isScrollInProgress } }
        if (bottom && !state.newer && WindowInsets.ime.getBottom(LocalDensity.current) == 0) {
            ReadAtEnd(state, level, automatic, dispatch)
        }
    }
    // Keep the dialog outside the lazy row: the keyboard or new arrivals can move it off screen.
    state.reactionPicker?.let { picker ->
        val target = picker.target
        val message = messages.messageById(target.id) ?: return@let
        key(target) {
            val mine = message.reactions.filter { it.userId == client.me.id }.map { it.emoji }
            fun toggle(emoji: Emoji) = dispatch(Action.ToggleReaction(target, emoji))
            EmojiPicker({ dispatch(Action.CloseReactions(target)) }, selected = mine.mapTo(mutableSetOf()) { it.key },
                reactByName = { toggle(Emoji(it)) }, picker = picker,
                selectedNames = mine.filter { it.type == "unicode_emoji" }.mapTo(mutableSetOf()) { it.name }) { toggle(it.emoji) }
        }
    }
    if (inspected != null) ReactionDialog(selected, names, client.me, store.transcriptPeople::resolve, dispatch)
    else if (history != null) {
        val message = state.inspection?.let { state.messages.messageById(it.id) }
        RevisionHistory(history.revisions, message, state, client.me, names.people) { dispatch(Action.CloseInspection) }
    }
    else state.inspection?.let { view ->
        if (view.edit != null) EditMessageDialog(view, state, store, preferences)
        else if (view.detail == Detail.Readers || view.detail == Detail.Voters) {
            ParticipantDialog(view, participants, names, client.me, store.transcriptPeople::resolve, dispatch)
        }
        else InspectionDialog(view, state, dispatch, client.me)
    }
    report?.let { ReportDialog(it, reasons, store.reports) }
    if (screen == null) return
    // Conversation search temporarily removes the field. Its selection belongs to this visit.
    val replyEditor = remember(state.visit) { mutableStateOf<TextFieldValue?>(null) }
    if (searching || lookup?.mediaChat != null) {
        // BasicTextField collapses the selection when disposed. Capture it before that callback.
        val saved = remember(replyEditor, state.draft) { replyEditor.value?.takeIf { it.text == state.draft }?.copy(composition = null) }
        SideEffect { replyEditor.value = saved }
        return
    }
    if (screen.chat.mutedDirect(state.mutedUsers)) {
        TextButton({ store.mutes.ask((screen.chat as Conversation.Direct).people.single()) }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.unmute_user))
        }
        return
    }
    if (!hidden) typists[null]?.let { Box(Modifier.padding(horizontal = 16.dp)) { TypingLabel(it, editing = false) } }
    Composer(state, store, preferences, dispatch, expanded, expand, replyFocus, replyEditor)
}

@Composable
private fun DayBoundary(timestamp: Long, previous: Long?) {
    val zone = ZoneId.systemDefault()
    val day = remember(timestamp, previous, zone) {
        val date = Instant.ofEpochSecond(timestamp).atZone(zone).toLocalDate()
        date.takeUnless { previous != null && Instant.ofEpochSecond(previous).atZone(zone).toLocalDate() == date }
    } ?: return
    val today = LocalDate.now(zone)
    TranscriptHeading(when (day) {
        today -> stringResource(R.string.today)
        today.minusDays(1) -> stringResource(R.string.yesterday)
        else -> LocalClock.current.day(day)
    })
}

@Composable
private fun TranscriptHeading(label: String, unread: Boolean = false) {
    val color = if (unread) palette.primary else palette.onSurfaceVariant
    val line = if (unread) color else palette.outlineVariant
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider(Modifier.weight(1f), color = line)
        Text(label, Modifier.semantics { heading() }, style = type.labelMedium, color = color)
        HorizontalDivider(Modifier.weight(1f), color = line)
    }
}

@Composable
private fun ReadAtEnd(state: Workspace, level: Int, automatic: Boolean, dispatch: (Action) -> Unit) {
    if (state.markingRange || state.changing != null || state.loading || state.inspection != null || state.moving != null ||
        state.messages.isEmpty() && state.problem != null) return
    val target = remember(state.visit, state.screen, level, state.unreads, state.subscriptions, state.policies,
        state.mutesLoaded, state.mutedUsers, state.topicMoves) { state.endRead(level) } ?: return
    // Let visible-message reads settle before allocating space for unread history.
    var ready by remember(automatic, state.visit) { mutableStateOf(!automatic) }
    if (!ready) {
        LaunchedEffect(Unit) { delay(400); ready = true }
        return
    }
    var reviewing by remember(target) { mutableStateOf(false) }
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (target.incomplete) stringResource(R.string.unread)
            else stringResource(R.string.unread_count, target.rows.sumOf { it.count }),
            Modifier.weight(1f), style = type.bodySmall, color = palette.onSurfaceVariant)
        TextButton({ reviewing = true }) { Text(stringResource(R.string.mark_all_read)) }
    }
    if (reviewing) ReadCounterDialog(target, { reviewing = false }) {
        reviewing = false
        dispatch(Action.ReadAtEnd(target))
    }
}

@Composable
internal fun FeedDestination(message: Message, open: () -> Unit) {
    val links = LocalConversationLinks.current
    val copy = rememberCopyLink()
    val thread = message.conversation as? Conversation.Thread
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { heading() }.combinedClickable(onClickLabel = stringResource(R.string.open_link), onClick = open,
        onLongClickLabel = stringResource(if (thread == null) R.string.copy_dm_link else R.string.copy_topic_link), onLongClick = {
            links.url(Screen.Thread(message.conversation), message.id)?.let { copy(it, thread?.channel, thread?.topic, false) }
        }),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (thread != null) ChannelSymbol(thread.channel)
        else Symbol(R.drawable.ms_chat_bubble, Modifier.size(16.dp), palette.onSurfaceVariant)
        val label = destinationLabel(message.conversation, labelBots = true).removePrefix("#")
        val highlight = palette.secondary.copy(alpha = .24f)
        val title = remember(label, message, highlight) { buildAnnotatedString {
            append(label)
            val chat = message.conversation as? Conversation.Thread ?: return@buildAnnotatedString
            val start = label.length - chat.topic.length
            for (range in message.topicMatches) addStyle(SpanStyle(background = highlight), start + range.first, start + range.last + 1)
        } }
        Text(title, Modifier.weight(1f), style = type.titleSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        TopicUrlButton(message.topicUrls)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
    HorizontalDivider(color = palette.outlineVariant)
}

@Composable
private fun TypingLabel(names: List<Person>, editing: Boolean) {
    val label = when {
        editing && names.size == 1 -> R.string.editing_message
        editing -> R.string.editing_together
        names.size == 1 -> R.string.typing_message
        else -> R.string.typing_together
    }
    Text(stringResource(label, names.map { it.displayName() }.joinToString()), style = type.bodySmall, color = palette.onSurfaceVariant,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun MessageRow(message: Message, sender: SenderDetails, client: ChatClient, focus: MessageFocus, subscribed: Boolean,
                       inFeed: Boolean, busy: Boolean, dispatch: (Action) -> Unit,
                       canHideLinkPreviews: Boolean, rules: MessagePolicy, permissionVersion: Long, checkAccess: suspend (Message) -> MessageAccess,
                       names: Map<Long, Person>, alerts: List<String>, report: (() -> Unit)?, unreadFrom: (() -> Unit)?,
                       context: () -> Unit, reply: ((Reply) -> Unit)?, local: Outgoing?, linkedMedia: Boolean) {
    var popup by remember(message.id, message.conversation.key, message.html) { mutableStateOf<MessagePopup?>(null) }
    var focused by remember { mutableStateOf(false) }
    val keys = if (reply == null) Modifier else messageKeys(focus, message, client, rules, subscribed, inFeed, busy, canHideLinkPreviews,
        dispatch, reply, unreadFrom, context) { popup = it }.onFocusChanged { focused = it.isFocused }
    val own = message.sender.id == client.me.id
    val name = message.sender.displayName()
    val action = message.action && !message.collapsed && message.widget == null && message.body.action
    val fill = if (own) Modifier.background(palette.surfaceContainerHigh, MaterialTheme.shapes.large).padding(start = 12.dp, bottom = 12.dp) else Modifier
    val ring = palette.primary
    val outline = if (focused && reply != null) Modifier.drawBehind {
        val gap = 6.dp.toPx()
        drawRoundRect(ring, Offset(-gap, -gap), Size(size.width + gap * 2, size.height + gap * 2),
            CornerRadius(10.dp.toPx()), style = Stroke(1.dp.toPx()))
    } else Modifier
    Column(Modifier.fillMaxWidth().then(outline).then(fill)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val header = Modifier.weight(1f).heightIn(min = 48.dp).then(keys)
            val author = if (local == null) header.combinedClickable(
                onClickLabel = stringResource(R.string.view_profile), onClick = { dispatch(Action.ViewProfile(message.sender)) },
                onLongClickLabel = stringResource(R.string.actions_for, name), onLongClick = { popup = MessagePopup.Menu }
            ) else {
                val delivery = stringResource(if (local.delivered == null) R.string.sending_message else R.string.sent_message)
                header.semantics { stateDescription = delivery }.clickable { dispatch(Action.ViewProfile(message.sender)) }
            }
            val label = if (action && name == message.sender.name) null else if (own) stringResource(R.string.you) else name
            SenderHeader(message, label, sender, author, showFlags = true)
            if (local == null) MessageMenu(message, client.me, subscribed, inFeed, busy, dispatch, report, canHideLinkPreviews,
                rules, permissionVersion, checkAccess, reply, unreadFrom, context, popup) { popup = it }
        }
        if (message.edited || message.moved) {
            val label = listOfNotNull(
                if (message.edited) stringResource(R.string.edited) else null,
                if (message.moved) stringResource(R.string.moved) else null,
            ).joinToString(" · ")
            val available = rules.canInspect(message, client.me.id, Detail.History) && (rules.history == HistoryAccess.All || message.moved)
            if (available) {
                val action = stringResource(if (rules.history == HistoryAccess.Moves) R.string.move_history else R.string.history)
                Row(Modifier.heightIn(min = 48.dp).clickable(enabled = !busy, onClickLabel = action) {
                    dispatch(Action.Inspect(message.id, Detail.History))
                }, verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = type.labelMedium, color = palette.onSurfaceVariant)
                    Symbol(R.drawable.ms_chevron_right, Modifier.size(16.dp), palette.onSurfaceVariant)
                }
            } else Text(label, Modifier.padding(bottom = 6.dp), style = type.labelSmall, color = palette.onSurfaceVariant)
        }
        if (message.collapsed) {
            TextButton({ dispatch(Action.ChangeMessage(message.id, MessageChange.Collapse(false))) }, enabled = !busy) {
                Text(stringResource(R.string.expand_message))
            }
        } else {
            Box(Modifier.padding(end = if (own) 12.dp else 0.dp)) {
                val widget = message.widget
                if (widget != null && local != null) WidgetCard(widget)
                else if (widget != null) WidgetCard(widget, message, client.me, busy, dispatch)
                else SelectableMessage(message, client.uploadHost, alerts, local == null && !busy, dispatch, linkedMedia)
            }
            if (message.reactions.isNotEmpty()) Reactions(message, client.me, busy, names, dispatch)
        }
    }
}

@Composable
private fun SelectableMessage(message: Message, organization: String, alerts: List<String>, enabled: Boolean,
                              dispatch: (Action) -> Unit, linkedMedia: Boolean) = key(message.id, message.html, message.match) {
    val selection = rememberSelectionState()
    val quote = stringResource(R.string.quote_selection)
    val forward = stringResource(R.string.forward_selection)
    fun use(forward: Boolean) {
        val text = selection.selectedTexts.joinToString("\n") { it.text }
        selection.clear()
        if (text.isNotBlank()) dispatch(Action.QuoteRendered(message, text, forward))
    }
    SelectionContainer(selection, Modifier.appendTextContextMenuComponents {
        if (enabled && selection.selectedTexts.any { it.text.isNotBlank() }) {
            item(R.string.quote_selection, quote) { use(false); close() }
            item(R.string.forward_selection, forward) { use(true); close() }
        }
    }) { MessageText(message.body, organization, alerts, linkedMedia) }
}
