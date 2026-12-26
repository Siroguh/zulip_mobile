package chat.zurill.android.workspace

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.*
import chat.zurill.android.R
import chat.zurill.android.openBrowser
import chat.zurill.android.account.Session
import chat.zurill.android.account.ConfirmSignOut
import chat.zurill.android.account.OfflineSettings
import chat.zurill.android.account.LaunchScreen
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val LocalSavedFeatures = compositionLocalOf { SavedFeatures(0) }
internal val LocalViewPins = compositionLocalOf<ViewPinActions?> { null }
internal val LocalWebsite = staticCompositionLocalOf<(String) -> Boolean> { error("No workspace") }

@Composable
fun WorkspaceView(store: WorkspaceStore, session: Session, pause: AlertPause, unreadElsewhere: Boolean,
                  switchAccount: () -> Unit, signOut: () -> Unit, signInAgain: () -> Unit,
                  choosePanelAccount: (ExternalConversation) -> Boolean) {
    var reconnect by remember(store) { mutableIntStateOf(0) }
    val credentials by store.account.keys.generation.collectAsStateWithLifecycle()
    LifecycleResumeEffect(store, reconnect, credentials) {
        val job = store.startRefreshing()
        store.writer?.visible(true)
        onPauseOrDispose {
            store.cloudConversion?.disconnect()
            store.rememberPlace(immediate = true)
            store.writer?.visible(false)
            job.cancel()
        }
    }
    val preview by store.preview.collectAsStateWithLifecycle()
    preview?.let {
        LaunchScreen(it, session.accounts.first(), store.offlineHistory.files, store::dismissPreview)
        return
    }
    val state by store.state.collectAsStateWithLifecycle()
    val pins by store.viewPins.state.collectAsStateWithLifecycle()
    val disconnected by store.disconnected.collectAsStateWithLifecycle()
    val scope = remember(state.screen) { state.screen.pinScope() }
    val joined = state.pinSubscriptions(disconnected)
    val pinActions = remember(store, state.visit, scope, joined, pins) { ViewPinActions(store, state.visit, scope, joined, pins) }
    val emoji by store.emoji.catalog.collectAsStateWithLifecycle()
    val linkifiers by store.composer.linkifiers.collectAsStateWithLifecycle()
    val preferences by store.preferences.state.collectAsStateWithLifecycle()
    val guests = store.guests.state.collectAsStateWithLifecycle()
    val guestLabels by remember(guests) { derivedStateOf { guests.value.guests.takeIf { guests.value.indicator } } }
    val device by store.reading.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val website = remember(context, store) {
        { url: String -> runCatching { context.openBrowser(url, store.reading.state.value.options?.inAppBrowser == true) }.isSuccess }
    }
    CompositionLocalProvider(LocalMutedUsers provides state.mutedUsers, LocalDownloads provides store.downloads,
        LocalViewPins provides pinActions,
        LocalGuestDirectory provides store.guests, LocalGuestLabels provides guestLabels,
        LocalAccountKinds provides guests.value.accountKinds,
        LocalWebsite provides website,
        LocalPanelAccount provides choosePanelAccount,
        LocalReviewImages provides state.canPreviewUploads(null), LocalReviewWorkspace provides state,
        LocalReviewRenderer provides remember(store, state.subscriptions, preferences.emoticons, emoji, linkifiers, state.permissionVersion) {
            { destination: Conversation? -> store.localRenderer(destination) }
        },
        LocalAutoplayImages provides (device.options?.autoplayImages == true),
        LocalPreviewSize provides state.previews.size,
        LocalEmoji provides emoji,
        LocalEmojiFrequency provides store.emojiFrequency,
        LocalPlaygrounds provides store.playgrounds,
        LocalEmojiStyle provides rememberEmojiStyle(preferences.emojiSet),
        LocalSavedFeatures provides preferences.savedFeatures,
        LocalEmptyTopic provides (state.topicRules.emptyLabel ?: stringResource(R.string.no_topic)),
        LocalClock provides rememberClock(preferences),
        LocalSmallImages provides remember(store) { store.downloads.workspacePictures() },
        LocalThumbnails provides remember(store) { ThumbnailCache(store.downloads, context.cacheDir) },
        LocalProfiles provides store.profiles, LocalUserGroups provides store.groups, LocalConversationLinks provides store.links) {
        WorkspaceContent(store, session, state, preferences, pinActions, disconnected, pause, unreadElsewhere, switchAccount, signOut, signInAgain) { reconnect++ }
        ConversationSearchDialog(store.conversationSearch)
        BroadcastDialog(store.broadcasts)
        ConversationLinkDialog(store.links)
        val quotes by store.quotes.state.collectAsStateWithLifecycle()
        quotes?.let { panel ->
            val account = session.accounts.firstOrNull()?.let { "${it.email} · ${it.id.origin.removePrefix("https://")}" }
                ?: store.client.organization
            key(panel.anchor, panel.sharedText, panel.scheduled?.id, panel.serverDraft?.id) {
                val from = panel.moving?.chat ?: panel.serverDraft?.to ?: (panel.scheduled?.target as? DeliveryTarget.Message)?.chat
                // Selected excerpts are literal text; a displayed URL can differ from its target.
                val images = panel.excerpt == null && state.canPreviewUploads(from) && state.canPreviewUploads(panel.destination)
                CompositionLocalProvider(LocalReviewImages provides images) {
                    QuoteDialog(panel, store.quotes, state, store.client.me, account, store.schedule, store.library)
                }
            }
        }
    }
}

@Composable
private fun WorkspaceContent(store: WorkspaceStore, session: Session, state: Workspace, preferences: PreferenceState,
                             pins: ViewPinActions, disconnected: Boolean, pause: AlertPause,
                             unreadElsewhere: Boolean, switchAccount: () -> Unit, signOut: () -> Unit, signInAgain: () -> Unit,
                             reconnect: () -> Unit) {
    val dispatch = store::dispatch
    val refresh = {
        if (disconnected) reconnect()
        dispatch(Action.Refresh)
    }
    val client = store.client
    val name by store.account.name.collectAsStateWithLifecycle()
    val inbox = remember(state.unreads, state.subscriptions, state.policies, state.mutedUsers, state.inboxPeople) {
        state.inbox(client.me)
    }
    val activity by store.availability.state.collectAsStateWithLifecycle()
    val views by store.views.state.collectAsStateWithLifecycle()
    val folders by store.folders.state.collectAsStateWithLifecycle()
    val privacyState by store.typing.privacy.collectAsStateWithLifecycle()
    val editingStatus by store.availability.editor.collectAsStateWithLifecycle()
    val availability = remember(activity, privacyState) {
        if (privacyState.settings[Privacy.Presence] == false) activity.copy(online = activity.online?.minus(client.me.id))
        else activity
    }
    val screen = state.screen
    val counts = ViewCounters(preferences.home?.view, screen.navigationView, preferences.showHomeCount, inbox)
    val channelList = screen is Screen.Topics || screen == Screen.Home(Tab.Channels)
    val counters = remember(channelList, inbox, preferences.channelCounts) {
        if (channelList) state.channelCounters(inbox, preferences.channelCounts) else emptyMap()
    }
    val headerCount = when {
        screen is Screen.Topics -> counters[screen.channel.id]?.count
        counts.active == counts.home -> counts.count(counts.active)
        else -> null
    }
    var account by remember(screen) { mutableStateOf(screen is Screen.Home && state.topicBrowser != null) }
    var help by remember(screen, state.linkedDialog) { mutableStateOf(false) }
    var about by rememberSaveable(screen, state.linkedDialog) { mutableStateOf(false) }
    val dismissGuide = rememberGuidePrompt(session.demo)
    var guide by remember(screen) { mutableStateOf(false) }
    fun openGuide() {
        store.interaction()
        dismissGuide?.invoke()
        guide = true
    }
    var leaving by remember(screen) { mutableStateOf(false) }
    var offlineSettings by remember(screen) { mutableStateOf(false) }
    val draftSaveFailed by store.draftSaveFailed.collectAsStateWithLifecycle()
    var privacy by remember(screen) { mutableStateOf(false) }
    var notifications by remember(screen) { mutableStateOf(false) }
    var time by remember(screen) { mutableStateOf(false) }
    var navigation by remember(screen) { mutableStateOf(false) }
    var appearance by remember(screen) { mutableStateOf(false) }
    var language by remember(screen) { mutableStateOf(false) }
    var shortcuts by remember(screen) { mutableStateOf(false) }
    var emojiSettings by remember(screen) { mutableStateOf(false) }
    var sendKeys by remember(screen) { mutableStateOf(false) }
    val searchScope = when (screen) {
        is Screen.Thread -> screen.chat
        is Screen.Results -> screen.query.scope
        else -> null
    }
    var searchIssue by remember(screen, state.visit) { mutableStateOf<SearchIssue?>(null) }
    val recent = screen == Screen.Home(Tab.Recent)
    val direct = screen == Screen.Home(Tab.Direct)
    val channels = screen == Screen.Home(Tab.Channels)
    @Composable fun filters() = RecentFilters(state.recentFilter, folders.active) { dispatch(Action.FilterRecent(it)) }
    var composing by remember(state.visit) { mutableStateOf<Channel?>(null) }
    val replyFocus = remember(state.visit) { FocusRequester() }
    var focusVisit by remember(store) { mutableStateOf<Long?>(null) }
    var filter by remember(screen, state.visit, screen == Screen.Directory && state.recipients != null) { mutableStateOf(when {
        screen == Screen.Directory -> TextFieldValue()
        screen is Screen.Topics && state.topicFilter.query.isNotEmpty() -> state.topicFilter.query.let { TextFieldValue(it, TextRange(it.length)) }
        recent && state.recentFilter.query.isNotEmpty() -> state.recentFilter.query.let { TextFieldValue(it, TextRange(it.length)) }
        direct && state.directFilter.isNotEmpty() -> TextFieldValue(state.directFilter, TextRange(state.directFilter.length))
        channels && state.channelFilter.query.isNotEmpty() -> state.channelFilter.query.let { TextFieldValue(it, TextRange(it.length)) }
        else -> null
    }) }
    fun updateFilter(value: TextFieldValue?) {
        searchIssue = null
        filter = value
        if (screen is Screen.Topics) dispatch(Action.FilterTopics(state.topicFilter.copy(query = value?.text.orEmpty())))
        if (recent) dispatch(Action.FilterRecent(state.recentFilter.copy(query = value?.text.orEmpty())))
        if (direct) dispatch(Action.FilterDirect(value?.text.orEmpty()))
        if (channels) dispatch(Action.FilterChannels(state.channelFilter.copy(query = value?.text.orEmpty())))
    }
    val filtering = filter != null && screen != Screen.Directory
    val compactKeyboard = with(LocalDensity.current) {
        val keyboard = WindowInsets.ime.getBottom(this)
        keyboard > 0 && LocalWindowInfo.current.containerSize.height - keyboard < 320.dp.roundToPx()
    }
    val compactSearch = filtering && state.feed != null && compactKeyboard
    var managingPins by remember(store, state.visit, pins.scope) { mutableStateOf(false) }
    fun managePins() {
        store.interaction()
        managingPins = true
    }
    val canReply = screen is Screen.Thread && !filtering && state.mutesLoaded && !screen.chat.mutedDirect(state.mutedUsers)
    LaunchedEffect(focusVisit, state.visit) {
        if (focusVisit == state.visit && canReply) replyFocus.requestFocus()
        focusVisit = null
    }
    fun composeIn(thread: Conversation.Thread) {
        val now = store.state.value
        if (now.visit != state.visit || now.newTopicIssue(thread.channel) != null || now.topicIssue(thread) != null) return
        composing = null
        if ((now.screen as? Screen.Thread)?.chat?.key != thread.key) dispatch(Action.Open(thread))
        else if (filtering) updateFilter(null)
        focusVisit = store.state.value.visit
    }
    val appContext = LocalContext.current
    fun replyTo(message: Message, kind: Reply) {
        if (!store.replyTo(message, kind, state.visit)) {
            Toast.makeText(appContext, R.string.reply_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        if (filtering && store.state.value.visit == state.visit) updateFilter(null)
        focusVisit = store.state.value.visit
    }
    val context = screen.channelContext
    val generalOnly = context != null && state.topicPolicy(context) == TopicPolicy.GeneralOnly
    val startTopic: (() -> Unit)? = if (context == null || state.newTopicIssue(context) != null ||
        generalOnly && screen is Screen.Thread) null else {
        { if (generalOnly) composeIn(Conversation.Thread(context, "")) else composing = context }
    }
    val searchFocus = remember(screen, state.visit) { FocusRequester() }
    fun openSearch() {
        if (filter != null) {
            searchFocus.requestFocus()
            return
        }
        val initial = when (screen) {
            is Screen.Results -> if (screen.inbox) (state.feed as Feed.Results).query.text else screen.query.text
            is Screen.Timeline -> if (screen.direct) "is:dm " else screen.channel?.let { "channel:${it.id} " } ?: "in:home "
            else -> ""
        }
        updateFilter(TextFieldValue(initial, TextRange(initial.length)))
    }
    var expanded by remember(state.visit, state.jump) { mutableStateOf(false) }
    val lookup by store.lookup.state.collectAsStateWithLifecycle()
    val page = lookup.takeIf { screen is Screen.Thread && !filtering }
    val openMedia: (() -> Unit)? = if (screen !is Screen.Thread || disconnected || !store.lookup.canOpenMedia(state.visit)) null else ({
        updateFilter(null)
        store.lookup.openMedia(state.visit)
    })
    val focus = LocalFocusManager.current
    LaunchedEffect(page != null) {
        if (page != null) {
            expanded = false
            focus.clearFocus()
        }
    }
    LaunchedEffect(state.outgoing.lastOrNull()?.id, state.sentId) {
        if (state.outgoing.isNotEmpty() || state.sentId != null && state.draft.isEmpty()) expanded = false
    }
    val writing = expanded && screen is Screen.Thread && !screen.chat.mutedDirect(state.mutedUsers) && state.mutesLoaded
    val back = {
        if (page != null) store.lookup.back()
        else if (writing) expanded = false
        else if (filtering) updateFilter(null)
        else dispatch(Action.Back)
    }
    BackHandler(screen !is Screen.Home || filtering, back)
    val rowFocus = if (state.mutesLoaded && !filtering && (recent || screen is Screen.Results && screen.inbox))
        remember(state.visit) { ConversationFocus() } else null
    val transcript = screen is Screen.Thread || screen is Screen.Timeline || screen is Screen.Results && !screen.inbox
    val messageFocus = remember(state.visit) { MessageFocus() }
    if (!session.busy && !session.choosing && !writing && page == null && state.inspection == null && state.moving == null) {
        WorkspaceKeys(store, inbox, rowFocus, messageFocus.takeIf { transcript && !filtering }, { openSearch() }, startTopic,
            if (canReply) ({ replyFocus.requestFocus() }) else null) { shortcuts = true }
    }
    val stars = state.starCount?.takeIf { it > 0 && preferences.showStarCount == true }
    val transcriptList = key(state.visit) { rememberLazyListState() }
    val deleteItem = chatDeletionItem(state, disconnected, store::canDeleteChat, dispatch)
    val canDrop = !session.busy && !session.choosing && state.mutesLoaded && state.inspection == null &&
        state.moving == null && state.uploadLimitMiB != 0 && !state.browsingDrafts
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize().fileDrop(store, state.visit, canDrop,
        choose = screen !is Screen.Thread || filtering || page != null)) {
        if (page != null) LookupHeader(page, store, state, preferences.featureLevel)
        else if (!compactSearch) WorkspaceToolbar(state.visit, title = {
            if (screen is Screen.Home) {
                Box {
                    Tool(R.drawable.ms_account_circle, stringResource(if (unreadElsewhere) R.string.account_unread_elsewhere else R.string.account)) { account = true }
                    if (unreadElsewhere) Badge(Modifier.align(Alignment.TopEnd).padding(8.dp), containerColor = palette.onSurface)
                }
            } else Tool(R.drawable.ms_chevron_left, stringResource(if (writing) R.string.collapse_composer else R.string.back), back)
            val channel = screen.channelContext
            val info = if (channel == null || writing) Modifier else Modifier.heightIn(min = 48.dp)
                .clickable(onClickLabel = stringResource(R.string.channel_info), role = Role.Button) {
                    store.channels.details(channel, channel.id in state.subscriptions)
                }
            Header(state, client.organization, availability, headerCount, transcriptList, Modifier.weight(1f).then(info))
            if (!state.subscriptionsStale) ViewPinButton(pins, ::managePins)
        }) {
            if (writing) {
                TextButton({ store.composer.preview(state.draft, destination = (screen as? Screen.Thread)?.chat) }, enabled = state.draft.isNotBlank()) {
                    Text(stringResource(R.string.preview_message))
                }
                return@WorkspaceToolbar
            }
            if (screen is Screen.Thread && state.mutesLoaded) key(state.visit) { TopicUrlButton(state.messages.topicUrls(screen.chat)) }
            if (screen is Screen.Thread || screen is Screen.Topics || screen is Screen.Timeline || screen is Screen.Results ||
                screen is Screen.Home && screen.tab != Tab.Channels) {
                ConversationMenu(state, store.channels, store.views, views, preferences, store.summaries, session.demo, disconnected,
                    { store.preferences.set(Preference.HomeCount, Setting.Toggle(it)) }, inbox, store::topicAccess, store::participants,
                    dispatch, startTopic, openMedia, deleteItem)
            }
            if ((screen is Screen.Topics || screen is Screen.Timeline) && startTopic != null) {
                Tool(R.drawable.ms_edit_square, if (generalOnly) stringResource(R.string.open_empty_topic, LocalEmptyTopic.current)
                    else stringResource(R.string.new_topic), startTopic)
            } else if (screen == Screen.Directory && state.recipients != null) {
                TextButton({ dispatch(Action.OpenGroup) }, enabled = state.groupReady) { Text(stringResource(R.string.continue_label)) }
            } else if (screen == Screen.Home(Tab.Direct)) {
                Tool(R.drawable.ms_edit_square, stringResource(R.string.directory)) { dispatch(Action.NewDirect) }
            } else if (screen == Screen.Home(Tab.Channels)) {
                Tool(R.drawable.ms_add, stringResource(R.string.browse_channels), store.channels::browse)
            }
            if (screen != Screen.Directory) {
                Tool(R.drawable.ms_search, stringResource(when {
                    searchScope != null -> R.string.search_conversation
                    state.feed == null -> R.string.search
                    else -> R.string.search_messages
                })) {
                    if (filter != null) updateFilter(null) else openSearch()
                }
            }
            Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), refresh)
        }
        if (screen is Screen.Home && !compactSearch) Tabs(screen.tab, dispatch)
        if (page == null && !writing && !compactKeyboard) ViewPinShortcuts(pins)
        if (!managingPins) ViewPinProblem(pins)
        if (!filtering && (recent || screen is Screen.Results && screen.inbox || screen == Screen.Timeline())) {
            if (dismissGuide != null) GuidePrompt(::openGuide, dismissGuide)
            if (!disconnected && !session.busy && !session.choosing && !time) {
                ZonePrompt(preferences, "$name · ${client.organization}", store::interaction,
                    { store.preferences.dismissZone(it) }, { store.preferences.acceptZone(it) })
            }
        }
        if (recent && !filtering) ViewShortcuts(views, store, counts, stars) { filters() }
        val directIndex by store.directs.index.collectAsStateWithLifecycle()
        if (direct && !compactSearch) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                if (!filtering) TextButton({ dispatch(Action.DirectFeed) }) { Text(stringResource(R.string.direct_feed)) }
                if (state.mutesLoaded && directIndex.available) TextButton({ store.directs.browse(filter?.text.orEmpty()) }) {
                    Text(stringResource(R.string.find_directs))
                }
            }
            DirectHistoryDialog(store.directs, directIndex, client.me, state, disconnected, store::canDeleteChat, dispatch)
        }
        filter?.let { input ->
            val value = input.text
            var searchFocused by remember(searchFocus) { mutableStateOf(false) }
            LaunchedEffect(searchFocus) { if (screen !is Screen.Home && screen !is Screen.Topics || value.isEmpty()) searchFocus.requestFocus() }
            val hint = when {
                searchScope != null -> R.string.search_conversation
                screen is Screen.Results || screen is Screen.Timeline -> R.string.search_messages
                screen == Screen.Directory -> R.string.filter_people
                screen is Screen.Topics -> R.string.filter_topics
                state.feed == null -> R.string.filter_channels
                else -> R.string.search_hint
            }
            fun submit(query: String, scope: Conversation? = searchScope) {
                if (state.feed != null && query.isNotBlank()) {
                    searchIssue = Search(query.trim(), scope).issue(preferences.featureLevel)
                    if (searchIssue != null) return
                    filter = null
                    dispatch(Action.Find(query, scope))
                }
            }
            // Losing focus can emit a final selection change after a link closed Search.
            Field(input, { if (filter != null) updateFilter(it) }, stringResource(hint),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).focusRequester(searchFocus)
                    .onFocusChanged { searchFocused = it.isFocused }, icon = R.drawable.ms_search, maxLines = 1,
                keyboard = KeyboardOptions(imeAction = if (state.feed != null) ImeAction.Search else ImeAction.Done),
                actions = KeyboardActions(onSearch = { submit(value) })) {
                if (compactSearch && !state.subscriptionsStale) ViewPinButton(pins, ::managePins)
                if (screen != Screen.Directory) Tool(R.drawable.ms_close, stringResource(R.string.close)) { back() }
                else if (value.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter = TextFieldValue() }
            }
            if (channels || screen is Screen.Topics) Row(Modifier.padding(horizontal = 16.dp)) { FindConversations(store) { value } }
            if (state.feed != null) {
                searchIssue?.let { Text(stringResource(it.label), Modifier.padding(horizontal = 16.dp),
                    style = type.bodySmall, color = palette.error) }
                val chooseAccount = LocalPanelAccount.current
                val link = remember(value, client, session.accounts) {
                    if ('#' !in value) null else workspaceLink(value.trim(), client.webOrigin)
                        ?: ExternalConversation.parse(value.trim())?.takeIf { target ->
                            target.panel != null && session.accounts.any { target.matches(it.id) }
                        }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (link != null) AssistChip(onClick = {
                        updateFilter(null)
                        if (link is ExternalConversation) chooseAccount(link) else store.links.open(link)
                    },
                        label = { Text(stringResource(when (link) {
                            is ConversationLink.Results -> R.string.open_search_link
                            is ConversationLink.View -> R.string.open_view_link
                            is PanelLink -> link.openLabel
                            is ExternalConversation -> requireNotNull(link.panel).openLabel
                            else -> R.string.open_link
                        }), style = type.labelMedium) })
                    SearchFilters(value, searchScope, store, state, preferences.featureLevel, ::updateFilter)
                    if (value.isNotBlank() && searchScope != null) AssistChip(onClick = { submit(value) },
                        label = { Text(stringResource(R.string.search_here), style = type.labelMedium) })
                    if (value.isNotBlank()) AssistChip(onClick = { submit(value, null) },
                        label = { Text(stringResource(R.string.search_all), style = type.labelMedium) })
                    if (recent) filters()
                    FindConversations(store) { Search(value).terms.firstOrNull { it.operator == "search" }?.operand.orEmpty() }
                    for ((label, operator) in buildList {
                        for (choice in listOf(SearchFilter.Starred, SearchFilter.Mentioned, SearchFilter.Unread, SearchFilter.Followed, SearchFilter.Muted)) {
                            if (preferences.featureLevel >= choice.since) add(choice.label to choice.syntax)
                        }
                        add(R.string.sent_by_me to "sender:me")
                        add(R.string.files to "has:attachment")
                    }) {
                        AssistChip(onClick = { submit("$operator $value") },
                            label = { Text(stringResource(label), style = type.labelMedium) })
                    }
                }
                if (searchFocused) SearchChoices(Selection(value, input.selection.min, input.selection.max), store, state, preferences.featureLevel) { next ->
                    updateFilter(TextFieldValue(next.text, TextRange(next.start)))
                    searchFocus.requestFocus()
                }
            }
        }
        if (screen is Screen.Topics) TopicFilters(state.topicFilter) { dispatch(Action.FilterTopics(it)) }
        if (screen is Screen.Results && screen.inbox && !filtering) InboxFilters(state.inboxFilter) { dispatch(Action.FilterInbox(it)) }
        if (screen == Screen.Directory) {
            val email = filter?.text.orEmpty().trim()
            if (state.recipients == null && '@' in email) {
                TextButton({ store.profiles.lookup(email) }, Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(R.string.lookup_email))
                }
            } else RecipientBar(state, dispatch)
        }
        if (page?.loading ?: (state.loading || state.markingRange || state.deletingTopic != null || !state.mutesLoaded)) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        else HorizontalDivider(color = palette.outlineVariant)
        if (state.deletingTopic != null) Text(stringResource(R.string.deleting_chat), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = type.bodySmall, color = palette.onSurfaceVariant)
        if (!session.demo && !filtering && (screen is Screen.Home || screen is Screen.Results && screen.inbox || screen is Screen.Timeline && screen.combined))
            store.cloudConversion?.let { CloudExpiryNotice(it, session) }
        if (disconnected) Text(stringResource(if (state.mutesLoaded) R.string.disconnected else R.string.waiting_for_settings), color = palette.onSurfaceVariant,
            style = type.bodySmall, modifier = Modifier.fillMaxWidth().background(palette.surfaceContainerHigh)
                .padding(horizontal = 16.dp, vertical = 8.dp))
        if (draftSaveFailed) Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.draft_save_failed), Modifier.weight(1f).padding(vertical = 8.dp), style = type.bodyMedium, color = palette.error)
            TextButton(store::retryDraftSave) { Text(stringResource(R.string.retry)) }
        }
        if (preferences.failed == Preference.HomeCount && counts.home == counts.active) {
            preferences.problem?.let { ProblemText(it, Modifier.padding(horizontal = 16.dp)) }
        }
        if (screen is Screen.Topics) state.posting?.let { PostingNotice(it, retry = { dispatch(Action.Refresh) }) }
        if (screen is Screen.Thread && state.mutesLoaded) {
            val drafts by store.localDrafts.collectAsStateWithLifecycle()
            if (drafts.any { it.parked != null && !it.sending && it.chat.key == screen.chat.key && !it.chat.mutedDirect(state.mutedUsers) }) {
                TextButton({ store.browseDrafts(true) }, Modifier.padding(start = 8.dp)) { Text(stringResource(R.string.review_other_drafts)) }
            }
        }
        state.problem?.let { error ->
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                ProblemText(error, Modifier.weight(1f).padding(vertical = 10.dp))
                Tool(R.drawable.ms_close, stringResource(R.string.close)) { dispatch(Action.DismissError) }
            }
        }
        if (state.mutesLoaded || screen is Screen.Topics || screen == Screen.Home(Tab.Channels)) key(state.visit) {
            if (transcript) CompositionLocalProvider(LocalVideoPreviews provides LocalThumbnails.current.videos.takeUnless { disconnected }) {
                Transcript(state, store, availability.statuses, transcriptList, searching = filtering, expanded = writing, page, messageFocus, replyFocus, ::replyTo, refresh) {
                    store.lookup.close()
                    expanded = true
                }
            } else if (screen is Screen.Home && state.feed != null && remember(filter?.text) { Search(filter?.text.orEmpty()).hasFilters }) {
                Text(stringResource(R.string.search_run_filters), style = type.bodySmall, color = palette.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
            } else Browser(state, client.me, availability, if (screen is Screen.Results) "" else filter?.text.orEmpty().trim(), dispatch,
                folders, preferences, inbox, counters, store.folders::open, store.defaults::open, store::rememberBrowserPosition,
                rowFocus?.modifier ?: Modifier, refresh, store::prefetch, directIndex, deleteItem) { store.channels.details(it, it.id in state.subscriptions) }
        }
    }
    if (managingPins) key(store, state.visit, pins.scope) {
        ViewPinManager(pins, state, preferences, store::pinTopics) { managingPins = false }
    }
    composing?.let { channel ->
        NewTopic(channel, state.topicRules, state.topicPolicy(channel), state.newTopicIssue(channel),
            close = { composing = null }, open = ::composeIn)
    }
    LibraryDialog(store, store.library, (screen as? Screen.Thread)?.chat, state.draft)
    if (!session.demo) store.cloudConversion?.let { CloudConversionDialog(it, session, signOut) }
    if (state.browsingDrafts) LocalDraftDialog(store, state, session.demo) { store.browseDrafts(false) }
    ScheduleDialog(store, state)
    UploadsDialog(store, state)
    DownloadDialog(store, state, session.demo, page, openMedia)
    AlertWordsDialog(store.alerts)
    EmojiManagement(store.emoji, client.me.id, state.mutedUsers.takeIf { state.mutesLoaded })
    if (views.open) ViewsDialog(views, store, counts, stars)
    if (folders.open) FolderDialog(store.folders, folders, client.organization, state.subscriptions.values, store.preferences)
    DefaultChannelsDialog(store.defaults)
    GroupsDialog(store.groups, client.me, dispatch)
    UsersDialog(store, client.me.id, session.demo, dispatch)
    val mutePanel by store.mutes.panel.collectAsStateWithLifecycle()
    mutePanel?.let { MuteDialog(it, state.mutedUsers, store.mutes) } ?: ProfileDialog(store, state, availability)
    state.moving?.let { MoveDialog(it, state, store::moveOptions, dispatch) }
    val editor = editingStatus
    val details by store.account.panel.collectAsStateWithLifecycle()
    val organization by store.organization.state.collectAsStateWithLifecycle()
    val invitations by store.invitations.state.collectAsStateWithLifecycle()
    val browser = state.topicBrowser
    val linked = state.linkedDialog
    @Composable fun preferenceButtons() {
        TextButton({ time = true }) { Text(stringResource(R.string.time_settings)) }
        TextButton({ navigation = true }) { Text(stringResource(R.string.navigation_settings)) }
        TextButton({ appearance = true }) { Text(stringResource(R.string.appearance)) }
        AppLanguage()
        if (preferences.language != null) TextButton({ language = true }) { Text(stringResource(R.string.zulip_language)) }
        TextButton({ shortcuts = true }) { Text(stringResource(R.string.keyboard_shortcuts)) }
        if (preferences.emojiSettings) TextButton({ emojiSettings = true }) { Text(stringResource(R.string.emoji_settings)) }
        if (preferences.enterSends != null) TextButton({ sendKeys = true }) { Text(stringResource(R.string.send_keys)) }
    }
    if (browser != null) ConfiguredTopics(browser, state, preferences.featureLevel, dispatch, store::rememberTopicPosition)
    else if (editor != null) StatusDialog(editor, store.availability::change, store.availability::save, store.availability::close)
    else if (details != null) AccountDetailsDialog(requireNotNull(details), store.account, client.organization, session, signOut, signInAgain)
    else if (organization != null) OrganizationDialog(requireNotNull(organization), store.organization, client.organization, session, signOut)
    else if (invitations != null) InvitationsDialog(requireNotNull(invitations), store.invitations, client.me.id, state.mutedUsers, session.demo)
    else if (privacy) PrivacyDialog(store.typing, preferences, state.messageRules, "$name · ${client.organization}", store.preferences) { privacy = false }
    else if (notifications || linked == LinkedDialog.Notifications) NotificationDialog(preferences, store.preferences::set, state.subscriptions, store.channels::options,
        store.pushDevices, "$name · ${client.organization}", session, store.alerts, pause) {
        notifications = false
        if (linked == LinkedDialog.Notifications) store.dismissLinkedDialog()
    }
    else if (time) TimeSettings(preferences, store.preferences::set) { time = false }
    else if (appearance) AppearanceDialog(preferences, store.preferences::set, store.reading) { appearance = false }
    else if (language && preferences.language != null) LanguageDialog(requireNotNull(preferences.language),
        "$name · ${client.organization}", organization = false, ready = preferences.saving == null,
        problem = preferences.problem.takeIf { preferences.failed == Preference.Language }, close = { language = false }) {
        if (store.preferences.state.value.language == preferences.language) store.preferences.set(Preference.Language, it)
    }
    else if (emojiSettings && preferences.emojiSettings) EmojiSettings(preferences, store.preferences::set) { emojiSettings = false }
    else if (sendKeys && preferences.enterSends != null) SendKeys(preferences, store.preferences::set) { sendKeys = false }
    else if (shortcuts || linked == LinkedDialog.Shortcuts) ShortcutDialog(preferences) {
        shortcuts = false
        if (linked == LinkedDialog.Shortcuts) store.dismissLinkedDialog()
    }
    else if (navigation) NavigationSettings(preferences, store.preferences::set, store.reading, home = {
        navigation = false
        account = false
        store.dismissLinkedDialog()
        store.goHome()
    }) { navigation = false }
    else if (offlineSettings) {
        val identity = session.accounts.firstOrNull()?.let { "${it.email} · ${it.id.origin.removePrefix("https://")}" } ?: client.organization
        OfflineSettings(store.offlineHistory, store.offlineReplies, identity, session.demo) { offlineSettings = false }
    }
    else if (leaving) ConfirmSignOut(session.accounts.firstOrNull().takeUnless { session.demo }, { leaving = false }) {
        leaving = false
        signOut()
    }
    else if (guide) GettingStarted(session.demo, preferences, state.mutesLoaded, { guide = false }) { action ->
        guide = false
        account = false
        when (action) {
            GuideAction.Channels -> store.channels.browse()
            GuideAction.Topics -> dispatch(Action.Select(Tab.Channels))
            GuideAction.Inbox -> store.openView(NavigationView(BuiltInView.Inbox.fragment, true))
            GuideAction.Direct -> dispatch(Action.NewDirect)
            GuideAction.Profile -> store.profiles.open(client.me.id)
            GuideAction.Alerts -> notifications = true
        }
    }
    else if (help) HelpDialog { help = false }
    else if (linked != null || about) LinkedSettingsDialog(linked ?: LinkedDialog.About, store, preferences, "$name · ${client.organization}",
        session.demo, close = { if (linked != null) store.dismissLinkedDialog() else about = false },
        privacy = { privacy = true }, preferencesMenu = { preferenceButtons() })
    else if (account) AlertDialog(onDismissRequest = { account = false }, containerColor = palette.surface,
        title = { Text(name, style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(client.organization)
            if (pause.state.collectAsStateWithLifecycle().value.paused == true) {
                TextButton({ notifications = true }) { Text(stringResource(R.string.alert_paused)) }
            }
            if (!session.demo) session.accounts.firstOrNull()?.let { Text(it.email, style = type.bodySmall) }
            StatusText(availability.description(client.me), Modifier.padding(vertical = 6.dp))
            if (!session.demo) TextButton({ account = false; switchAccount() }, enabled = !session.busy) {
                Text(stringResource(R.string.switch_account))
                if (unreadElsewhere) Badge(Modifier.padding(start = 8.dp), containerColor = palette.onSurface)
            }
            TextButton({ account = false; store.profiles.open(client.me.id) }) { Text(stringResource(R.string.my_profile)) }
            TextButton(::openGuide) { Text(stringResource(R.string.getting_started)) }
            TextButton({ help = true }) { Text(stringResource(R.string.help)) }
            TextButton({ about = true }) { Text(stringResource(R.string.about_zulip)) }
            TextButton({ account = false; store.browseDrafts(true) }, enabled = state.mutesLoaded) { Text(stringResource(R.string.local_drafts)) }
            TextButton({ offlineSettings = true }) { Text(stringResource(R.string.offline_messages)) }
            TextButton({ account = false; store.uploads.open() }) { Text(stringResource(R.string.uploads)) }
            TextButton(store.account::open) { Text(stringResource(R.string.account_details)) }
            TextButton(store.availability::open) { Text(stringResource(R.string.set_status)) }
            TextButton({ account = false; store.users.open() }, enabled = state.mutesLoaded) { Text(stringResource(R.string.organization_users)) }
            TextButton(store.organization::open) { Text(stringResource(R.string.organization_settings)) }
            TextButton(store.invitations::open, enabled = state.mutesLoaded) { Text(stringResource(R.string.invitations)) }
            TextButton({ privacy = true }) { Text(stringResource(R.string.privacy)) }
            TextButton({ notifications = true }) { Text(stringResource(R.string.notifications)) }
            if (preferences.featureLevel >= 134) TextButton({ dispatch(Action.BrowseTopics(TopicBrowser())) }, enabled = state.mutesLoaded) {
                Text(stringResource(R.string.configured_topics))
            }
            preferenceButtons()
            TextButton({ account = false; store.alerts.open() }) { Text(stringResource(R.string.alert_words)) }
            TextButton({ account = false; store.emoji.open() }) { Text(stringResource(R.string.custom_emoji)) }
            TextButton({ account = false; store.mutes.list() }, enabled = state.mutesLoaded) { Text(stringResource(R.string.muted_users)) }
            TextButton({ account = false; store.groups.open() }, enabled = state.mutesLoaded) { Text(stringResource(R.string.user_groups)) }
            CollectionKind.entries.filter(preferences.savedFeatures::available).forEach { kind ->
                TextButton({ account = false; store.library.open(kind) }) { Text(stringResource(kind.label)) }
            }
            ScheduleKind.entries.filter(preferences.savedFeatures::available).forEach { kind ->
                TextButton({ account = false; store.schedule.open(kind) }) { Text(stringResource(kind.label)) }
            }
            session.problem?.let { ProblemText(it) }
        } },
        confirmButton = { TextButton({
            if (store.localDrafts.value.isEmpty() && !store.offlineHistory.state.value.enabled) signOut() else leaving = true
        }, enabled = !session.busy) {
            Text(stringResource(if (session.demo) R.string.leave_demo else R.string.sign_out), color = palette.error)
        } },
        dismissButton = { TextButton({ account = false }) { Text(stringResource(R.string.close)) } })
    ChannelDialog(store.channels, client.me, client.organization, folders.active, preferences,
        notifications || linked == LinkedDialog.Notifications) { dispatch(Action.OpenFeed(it)) }
}

/** Keep navigation, the title and the pin button in place even when a narrow window
 * can't fit the full set of actions (including topic links or a compose button). */
@Composable
private fun WorkspaceToolbar(visit: Long, title: @Composable RowScope.() -> Unit, actions: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        val tools = (maxWidth - 168.dp).coerceAtLeast(96.dp)
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            title()
            val scroll = key(visit) { rememberScrollState() }
            Row(Modifier.widthIn(max = tools).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) { actions() }
        }
    }
}

@Composable
private fun Header(state: Workspace, organization: String, availability: AvailabilityState, count: Int?, list: LazyListState, modifier: Modifier) {
    val screen = state.screen
    val title = when (screen) {
        is Screen.Home -> organization
        is Screen.Results -> if (screen.inbox) stringResource(R.string.inbox) else screen.query.text
        is Screen.Topics -> screen.channel.name
        is Screen.Timeline -> stringResource(when {
            screen.direct -> R.string.direct_feed
            screen.combined -> R.string.combined_feed
            else -> R.string.channel_feed
        })
        is Screen.Thread -> screen.chat.titleWithStatus()
        Screen.Directory -> stringResource(if (state.recipients == null) R.string.directory else R.string.new_group)
    }
    Column(modifier.padding(horizontal = 4.dp, vertical = 6.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            screen.channelContext?.takeIf { it.private }?.let { ChannelSymbol(it) }
            Text(title, Modifier.weight(1f, fill = false), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count != null) UnreadCount(count)
        }
        if (screen is Screen.Timeline || screen is Screen.Results && !screen.inbox) {
            val top by remember(list, screen, state.messages) {
                derivedStateOf {
                    val items = list.layoutInfo.visibleItemsInfo
                    val row = if (screen is Screen.Timeline) items.lastOrNull { it.key is Long } else items.firstOrNull { it.key is Long }
                    (row?.key as? Long)?.let { state.messages.messageById(it)?.conversation }
                }
            }
            val chat = (screen as? Screen.Results)?.query?.scope ?: top
            val label = if (chat != null) destinationLabel(chat, labelBots = true) else (screen as? Screen.Timeline)?.channel?.let { "# ${it.name}" }
            if (label != null) Text(label, style = type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = palette.onSurfaceVariant)
        }
        if (screen is Screen.Thread) {
            val channel = (screen.chat as? Conversation.Thread)?.channel
            val label = when (screen.chat.visibility(state.policies, state.subscriptions)) {
                TopicVisibility.Followed -> R.string.followed
                TopicVisibility.Muted -> R.string.muted
                TopicVisibility.Unmuted -> R.string.unmuted
                else -> null
            }
            val person = (screen.chat as? Conversation.Direct)?.people?.singleOrNull()?.takeUnless { it.id in state.mutedUsers }
            val subtitle = channel?.let { "# ${it.name}" } ?: stringResource(R.string.direct_messages)
            StatusText(person?.let { availability.description(it, it.accountKind(inHeader = true)) }, maxLines = 1,
                fallback = if (label == null) subtitle else "$subtitle · ${stringResource(label)}")
        }
    }
}

@Composable
internal fun Tabs(active: Tab, dispatch: (Action.Select) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        Tab.entries.forEach { tab ->
            val (icon, label) = when (tab) {
                Tab.Recent -> R.drawable.ms_inbox to R.string.recent
                Tab.Channels -> R.drawable.ms_tag to R.string.channels
                Tab.Direct -> R.drawable.ms_chat_bubble to R.string.direct
            }
            val selected = active == tab
            val color = if (selected) palette.onSurface else palette.onSurfaceVariant
            Box(Modifier.weight(1f).selectable(selected, role = Role.Tab) {
                if (!selected) dispatch(Action.Select(tab))
            }.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Symbol(icon, Modifier.size(18.dp), color)
                    Text(stringResource(label), style = type.titleSmall, color = color)
                }
                if (selected) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth(.8f).height(2.dp).background(color))
            }
        }
    }
}
