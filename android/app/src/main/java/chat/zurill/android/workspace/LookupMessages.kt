package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun LookupHeader(page: LookupPage, store: WorkspaceStore, state: Workspace, level: Int) {
    val lookup = store.lookup
    val feed = page.feed
    val media = page.mediaChat
    if (media != null) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), lookup::close)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.conversation_media), style = type.titleMedium)
                Text(destinationLabel(media, labelBots = true), style = type.labelMedium, color = palette.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), lookup::refresh)
        }
        TextButton({ store.uploads.open() }, Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp)) {
            Text(stringResource(R.string.manage_uploaded_media))
        }
        return
    }
    var search by remember(feed) { mutableStateOf<TextFieldValue?>(null) }
    var focused by remember(feed) { mutableStateOf(false) }
    val input = search
    val query = remember(input?.text) { input?.text?.trim()?.takeIf(String::isNotEmpty)?.let { Search(it) } }
    val focus = remember { FocusRequester() }
    val issue = query?.issue(level)
    BackHandler(input != null) { search = null }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Tool(R.drawable.ms_chevron_left, stringResource(R.string.back)) { if (input == null) lookup.back() else search = null }
        if (input == null) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.lookup_messages), style = type.labelMedium, color = palette.onSurfaceVariant)
                Text(when (feed) {
                    is Feed.Chat -> destinationLabel(feed.conversation, labelBots = true)
                    is Feed.Results -> feed.query.text
                    else -> stringResource(R.string.recent)
                }, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (feed is Feed.Chat && state.mutesLoaded) key(feed) { TopicUrlButton(page.messages.topicUrls(feed.conversation)) }
            Tool(R.drawable.ms_search, stringResource(R.string.search_messages)) {
                val text = (feed as? Feed.Results)?.query?.text.orEmpty()
                search = TextFieldValue(text, TextRange(text.length))
            }
            Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), lookup::refresh)
        } else {
            fun submit() {
                if (query == null || issue != null) return
                search = null
                lookup.search(query)
            }
            Field(input, { search = it }, stringResource(R.string.search_messages),
                Modifier.weight(1f).focusRequester(focus).onFocusChanged { focused = it.isFocused },
                keyboard = KeyboardOptions(imeAction = ImeAction.Search), maxLines = 1, actions = KeyboardActions(onSearch = { submit() })) {
                if (input.text.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { search = TextFieldValue() }
            }
            LaunchedEffect(focus) { focus.requestFocus() }
            Tool(R.drawable.ms_search, stringResource(R.string.search_all), ::submit)
        }
    }
    if (input != null) Box(Modifier.padding(horizontal = 16.dp)) {
        SearchFilters(input.text, null, store, state, level) { search = it }
    }
    if (issue != null) Text(stringResource(issue.label), Modifier.padding(horizontal = 16.dp), style = type.bodySmall, color = palette.error)
    if (focused && input != null) SearchChoices(Selection(input.text, input.selection.min, input.selection.max), store, state, level) { next ->
        search = TextFieldValue(next.text, TextRange(next.start))
        focus.requestFocus()
    }
}

@Composable
internal fun ColumnScope.LookupMessages(page: LookupPage, lookup: ComposeLookup, state: Workspace, owner: Conversation,
                                        organization: String, statuses: Map<Long, UserStatus>) {
    page.problem?.let { problem ->
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            ProblemText(problem, Modifier.weight(1f))
            TextButton(lookup::retry) { Text(stringResource(R.string.retry)) }
        }
    }
    if (page.mediaChat != null) return ConversationMediaGrid(page, lookup, organization, state.previews.images)
    val chat = page.feed is Feed.Chat
    val recent = page.feed == Feed.Recent
    val messages = remember(page.feed, page.messages, state.mutesLoaded, state.mutedUsers, state.subscriptions, state.policies) {
        val rows = page.visible(state)
        if (chat) rows.asReversed() else rows
    }
    key(page.feed, page.position) {
        val restored = remember { page.returnTo?.indexIn(messages)?.takeIf { it >= 0 } }
        val leading = if (page.newer) 1 else 0
        val list = rememberLazyListState(if (restored == null) 0 else restored + leading, if (restored == null) 0 else page.returnTo?.offset ?: 0)
        var positioned by remember { mutableStateOf(restored != null) }
        val ids = remember(messages) { messages.asReversed().map { it.id } }
        KeepReadingPosition(list, ids, leading, positioned)
        LaunchedEffect(page.anchor, messages) {
            if (!positioned && messages.isNotEmpty()) {
                val index = page.anchor?.let { id -> messages.binarySearch { id.compareTo(it.id) } } ?: -1
                if (index >= 0) list.showAnchor(index + leading, page.anchor, chat)
                positioned = true
            }
        }
        RefreshList(Modifier.fillMaxWidth().weight(1f), list, page.loading, lookup::refresh, fill = true,
            older = if (page.more) lookup::older else null, newer = if (page.newer) lookup::newer else null,
            autoPage = positioned && page.problem == null, reverseLayout = chat, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Top)) {
            if (page.newer) item { TextButton(lookup::newer, Modifier.fillMaxWidth(), enabled = !page.loading) { Text(stringResource(R.string.newer)) } }
            if (messages.isEmpty() && !page.loading && page.problem == null && !page.limited) item {
                Text(stringResource(if (page.messages.isNotEmpty()) R.string.muted_page else R.string.no_matches), color = palette.onSurfaceVariant)
            }
            items(messages, key = { it.id }) { message ->
                val highlight = if (message.id == page.anchor) Modifier.background(palette.secondary.copy(alpha = .09f), control) else Modifier
                Column(highlight.fillMaxWidth()) {
                    if (!chat) FeedDestination(message) {
                        val first = list.firstVisibleItemIndex
                        val id = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }?.key as? Long
                        lookup.read(message, id?.let { LookupPosition(it, list.firstVisibleItemScrollOffset) })
                    }
                    LookupBody(message, recent, organization, state.senderDetails(message, organization, statuses),
                        state.canPreviewLinkedMedia(message))
                }
            }
            if (page.more) item { TextButton(lookup::older, Modifier.fillMaxWidth(), enabled = !page.loading) { Text(stringResource(R.string.older)) } }
            if (page.limited) item { HistoryLimit() }
        }
    }
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().background(palette.surfaceContainerHigh).clickable(onClickLabel = stringResource(R.string.go_to_conversation),
        onClick = lookup::close).heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.lookup_destination, destinationLabel(owner, labelBots = true)), Modifier.weight(1f), style = type.titleSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
}

@Composable
private fun LookupBody(message: Message, recent: Boolean, organization: String, sender: SenderDetails, linkedMedia: Boolean) {
    val muted = message.sender.id in LocalMutedUsers.current
    if (muted || message.collapsed) {
        Text(stringResource(if (muted) R.string.muted_message else R.string.collapsed_message), style = type.bodyMedium, color = palette.onSurfaceVariant)
        return
    }
    val name = message.sender.displayName()
    val label = name.takeUnless { message.action && message.widget == null && message.body.action && it == message.sender.name }
    SenderHeader(message, label, sender, Modifier.padding(vertical = 6.dp), showFlags = false)
    val widget = message.widget
    if (recent) PreviewAction(message, summary = { MessageSummary(message, 2, color = palette.onSurfaceVariant) }) {
        ReviewListedMessage(message, linkedMedia)
    } else if (widget != null) WidgetCard(widget)
    else CompositionLocalProvider(LocalEditPreview provides true) {
        SelectionContainer { MessageText(message.body, organization, linkedMedia = linkedMedia) }
    }
}
