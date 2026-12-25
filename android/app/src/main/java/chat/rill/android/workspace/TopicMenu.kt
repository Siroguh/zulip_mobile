package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val LocalEmptyTopic = compositionLocalOf { "" }

@Composable
internal fun Screen.rangeLabel() = when (this) {
    is Screen.Topics -> "#${channel.name}"
    is Screen.Timeline -> channel?.let { stringResource(R.string.whole_channel, it.name) }
        ?: stringResource(if (direct) R.string.direct_messages else R.string.combined_feed)
    is Screen.Results -> query.scope?.let { "${destinationLabel(it)} · ${query.text}" } ?: query.text
    is Screen.Thread -> destinationLabel(chat)
    else -> stringResource(R.string.whole_organization)
}

private val TopicRead.label get() = when (this) {
    TopicRead.Muted -> R.string.mark_muted_read
    TopicRead.Unfollowed -> R.string.mark_unfollowed_read
}

@Composable
internal fun TopicIssue.label(rules: TopicRules) = when (this) {
    TopicIssue.Required -> stringResource(R.string.channel_requires_topic)
    TopicIssue.GeneralOnly -> stringResource(R.string.channel_general_only, LocalEmptyTopic.current)
    TopicIssue.TooLong -> stringResource(R.string.topic_too_long, rules.limit)
}

@Composable
internal fun ConversationMenu(state: Workspace, channels: Channels, views: NavigationViews, viewState: ViewState,
                              preferences: PreferenceState, summaries: TopicSummaries, demo: Boolean, disconnected: Boolean,
                              setHomeCount: (Boolean) -> Unit, inbox: Inbox?,
                              check: suspend (TopicDeletion) -> MoveAccess?, participants: suspend (Conversation, Participants?) -> Participants,
                              dispatch: (Action) -> Unit, startTopic: (() -> Unit)?, openMedia: (() -> Unit)?) {
    val screen = state.screen
    val featureLevel = preferences.featureLevel
    val thread = (screen as? Screen.Thread)?.chat as? Conversation.Thread
    var menu by remember(screen) { mutableStateOf(false) }
    val connections = topicConnections(thread, state, menu)
    val review = state.topicDeletion()
    var deleting by remember(screen, review) { mutableStateOf(false) }
    var jumping by remember(screen) { mutableStateOf(false) }
    var printing by remember(state.visit) { mutableStateOf(false) }
    var people by remember(state.visit) { mutableStateOf(false) }
    if (people && screen is Screen.Thread && state.mutesLoaded && screen.chat.key !in state.topicMoves) {
        ParticipantDialog(screen.chat, state, participants, { people = false }) {
            people = false
            dispatch(Action.ViewProfile(it))
        }
    }
    val target = if (disconnected) null else state.summaryTarget(preferences)
    var summary by remember(target) { mutableStateOf(false) }
    var read by remember(state.visit, featureLevel) { mutableStateOf<Boolean?>(null) }
    val topicReads = state.topicReads(featureLevel)
    var reviewTopics by remember(state.visit, topicReads) { mutableStateOf<TopicRead?>(null) }
    val stars = state.starReview(featureLevel)
    var unstar by remember(stars) { mutableStateOf(false) }
    val anchor = state.messages.lastOrNull()?.id
    val links = LocalConversationLinks.current
    val copyView = rememberViewCopy(state.visit)
    val context = LocalContext.current
    val available = state.changing == null && !state.markingRange
    val ready = anchor != null && available && !state.sending
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(if (thread == null) R.string.view_actions else R.string.topic_actions)) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = palette.surface,
            shape = MaterialTheme.shapes.large) {
            if (menu && review != null && thread != null) key(review) {
                var loading by remember { mutableStateOf(true) }
                var failed by remember { mutableStateOf(false) }
                var permissions by remember { mutableStateOf<MoveAccess?>(null) }
                LaunchedEffect(Unit) {
                    try { permissions = check(review) } catch (e: ChatFailure) { failed = e.problem != Problem.Forbidden }
                    loading = false
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                if (failed) Text(stringResource(R.string.topic_check_failed), Modifier.padding(12.dp), style = type.bodySmall)
                permissions?.let { access ->
                    val sent = state.messages.last().timestamp
                    val move = access.movable(sent, policyTime(state.messageRules, sent))
                    val target = thread.toggleResolved()
                    val resolve = access.resolve && thread.topic.isNotEmpty() && target.topic.isNotEmpty() &&
                        state.topicRules.canonical(target.topic) == target.topic
                    if (resolve) DropdownMenuItem(text = { Text(stringResource(if (thread.resolved) R.string.unresolve else R.string.resolve)) },
                        enabled = ready && state.topicIssue(target) == null, onClick = { menu = false; dispatch(Action.ToggleResolved) })
                    if (move) DropdownMenuItem(text = { Text(stringResource(R.string.move_topic)) }, enabled = ready,
                        onClick = { menu = false; dispatch(Action.MoveTopic(review)) })
                    if (access.admin) DropdownMenuItem(text = { Text(stringResource(R.string.delete_topic), color = palette.error) }, enabled = ready,
                        onClick = { menu = false; deleting = true })
                    if (resolve || move || access.admin) HorizontalDivider(color = palette.outlineVariant)
                }
            }
            if (menu && state.mutesLoaded && inbox != null &&
                (screen is Screen.Thread || screen is Screen.Home || screen is Screen.Results && screen.inbox)) {
                val direct = screen == Screen.Home(Tab.Direct)
                val choices = (if (direct) listOf(UnreadKind.Direct) else UnreadKind.entries).filter { inbox.next(state, it) != null }
                for (kind in choices) {
                    // When only one type remains, the general action already opens it.
                    if (!direct && kind == UnreadKind.Direct && UnreadKind.Topic !in choices ||
                        kind == UnreadKind.Topic && UnreadKind.Direct !in choices) continue
                    DropdownMenuItem(text = { Text(stringResource(kind.label)) },
                        onClick = { menu = false; dispatch(Action.NextUnread(kind)) })
                }
            }
            if (screen is Screen.Home || screen is Screen.Results || screen is Screen.Timeline) {
                DropdownMenuItem(text = { Text(stringResource(R.string.views)) }, onClick = { menu = false; views.open() })
            }
            if (preferences.home != null && preferences.home?.view == screen.navigationView) preferences.showHomeCount?.let { enabled ->
                DropdownMenuItem(text = { Text(stringResource(if (enabled) R.string.hide_home_count else R.string.show_home_count)) },
                    enabled = preferences.saving == null, onClick = { menu = false; setHomeCount(!enabled) })
            }
            if (screen is Screen.Results && screen.inbox) {
                val filter = state.inboxFilter
                if (filter.folded) DropdownMenuItem(text = { Text(stringResource(R.string.expand_inbox)) }, onClick = {
                    menu = false
                    dispatch(Action.FilterInbox(filter.copy(foldedChannels = emptySet(), foldedFolders = emptySet())))
                })
                if (!filter.canMarkAll) return@DropdownMenu
            }
            if (screen is Screen.Results && !screen.query.anchored && viewState.configured != null) {
                val existing = viewState.items.firstOrNull { it.query == screen.query }
                val fragment = existing?.fragment ?: screen.query.viewFragment(state.channels)
                val known = existing != null || viewState.items.any { it.fragment == fragment }
                DropdownMenuItem(text = { Text(stringResource(when {
                    fragment == null -> R.string.view_needs_ids
                    known -> R.string.edit_view
                    else -> R.string.save_view
                })) }, enabled = fragment != null && !viewState.loading,
                    onClick = { menu = false; if (fragment != null) views.edit(fragment) })
            }
            if (screen is Screen.Results && !screen.inbox) links.searchLink(screen.query)?.let { link ->
                DropdownMenuItem(text = { Text(stringResource(R.string.copy_search_link)) }, onClick = {
                    menu = false
                    copyView(link)
                })
            }
            val channel = (screen as? Screen.Topics)?.channel ?: thread?.channel
            if (openMedia != null)
                DropdownMenuItem(text = { Text(stringResource(R.string.conversation_media)) }, onClick = { menu = false; openMedia() })
            if (screen is Screen.Thread && state.mutesLoaded && screen.chat.key !in state.topicMoves)
                DropdownMenuItem(text = { Text(stringResource(R.string.conversation_people)) }, onClick = { menu = false; people = true })
            if (thread != null && startTopic != null) DropdownMenuItem(text = { Text(stringResource(R.string.new_topic)) },
                onClick = { menu = false; startTopic() })
            if (menu && target != null) key(target) {
                SummaryMenuItem(summaries, target) { menu = false; summary = true }
            }
            if (channel != null) DropdownMenuItem(text = { Text(stringResource(R.string.channel_feed)) },
                onClick = { menu = false; dispatch(Action.OpenFeed(channel)) })
            (thread?.channel ?: (screen as? Screen.Timeline)?.channel)?.let { source ->
                if (source.id in state.subscriptions) DropdownMenuItem(text = { Text(stringResource(R.string.channel_topics)) },
                    onClick = { menu = false; dispatch(Action.OpenChannel(source)) })
            }
            screen.channelContext?.let { source ->
                DropdownMenuItem(text = { Text(stringResource(R.string.channel_info)) },
                    onClick = { menu = false; channels.details(source, source.id in state.subscriptions) })
            }
            if (screen is Screen.Topics) DropdownMenuItem(text = { Text(stringResource(R.string.channel_preferences)) },
                onClick = { menu = false; channels.options(screen.channel) })
            if (screen is Screen.Thread && screen.chat is Conversation.Direct) DropdownMenuItem(
                text = { Text(stringResource(R.string.new_group_with)) }, onClick = { menu = false; dispatch(Action.NewGroup) })
            if (connections != null) DropdownMenuItem(text = { Text(stringResource(R.string.view_links)) },
                onClick = { menu = false; connections() })
            CopyLinkItem(screen, anchor) { menu = false }
            if (screen is Screen.Thread || screen is Screen.Timeline || screen is Screen.Results && !screen.inbox) {
                DropdownMenuItem(text = { Text(stringResource(R.string.jump_to)) }, enabled = available && !state.sending,
                    onClick = { menu = false; jumping = true })
                if (context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PRINTING))
                    DropdownMenuItem(text = { Text(stringResource(R.string.print_messages)) },
                        enabled = anchor != null && state.mutesLoaded && !state.loading && state.changing == null && state.problem == null,
                        onClick = { menu = false; printing = true })
            }
            if (screen is Screen.Results && !screen.query.canMarkRange) return@DropdownMenu
            if (featureLevel >= 155) DropdownMenuItem(text = { Text(stringResource(R.string.mark_all_read)) }, enabled = available,
                onClick = { menu = false; read = true })
            for (scope in topicReads) DropdownMenuItem(text = { Text(stringResource(scope.label)) }, enabled = available,
                onClick = { menu = false; reviewTopics = scope })
            if (featureLevel >= 155 && screen !is Screen.Home && !(screen is Screen.Results && screen.inbox))
                DropdownMenuItem(text = { Text(stringResource(R.string.mark_all_unread)) }, enabled = available,
                onClick = { menu = false; read = false })
            if (stars != null) DropdownMenuItem(text = { Text(stringResource(
                if (stars.scope is StarScope.Topic) R.string.unstar_topic else R.string.unstar_all)) }, enabled = available,
                onClick = { menu = false; unstar = true })
            if (thread == null) return@DropdownMenu
            HorizontalDivider(color = palette.outlineVariant)
            TopicChoices(thread, state, featureLevel) { value ->
                menu = false
                dispatch(Action.SetVisibility(value))
            }
        }
    }
    if (jumping) JumpDialog(screen !is Screen.Results, featureLevel >= 445, { jumping = false }, dispatch)
    if (printing) PrintDialog(state) { printing = false }
    if (summary && target != null) key(target) {
        TopicSummaryDialog(summaries, target, demo, available && state.hasUnread(target),
            markRead = { summary = false; read = true }, close = { summary = false })
    }
    reviewTopics?.let { scope ->
        AlertDialog(onDismissRequest = { reviewTopics = null }, containerColor = palette.surface,
            title = { Text(stringResource(scope.label), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(when (scope) {
                    TopicRead.Muted -> R.string.mark_muted_review
                    TopicRead.Unfollowed -> R.string.mark_unfollowed_review
                }))
                TextButton({ reviewTopics = null; dispatch(Action.Find(scope.query.text)) }) {
                    Text(stringResource(R.string.view_matching_messages))
                }
            } },
            confirmButton = { TextButton({ reviewTopics = null; dispatch(Action.ReadTopics(scope, state.visit)) }, enabled = available) {
                Text(stringResource(R.string.mark_read))
            } }, dismissButton = { TextButton({ reviewTopics = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (unstar && stars != null) {
        val topic = (stars.scope as? StarScope.Topic)?.chat
        AlertDialog(onDismissRequest = { unstar = false }, containerColor = palette.surface,
            title = { Text(stringResource(if (topic != null) R.string.unstar_topic else R.string.unstar_all), style = type.titleLarge) },
            text = { Text(if (topic != null) stringResource(R.string.unstar_topic_review, destinationLabel(topic))
                else stringResource(R.string.unstar_all_review)) },
            confirmButton = { TextButton({ unstar = false; dispatch(Action.Unstar(stars)) }, enabled = available) {
                Text(stringResource(R.string.remove_stars), color = palette.error)
            } }, dismissButton = { TextButton({ unstar = false }) { Text(stringResource(R.string.cancel)) } })
    }
    read?.let { value ->
        AlertDialog(onDismissRequest = { read = null }, containerColor = palette.surface,
            title = { Text(stringResource(if (value) R.string.mark_all_read else R.string.mark_all_unread), style = type.titleLarge) },
            text = { Text(when {
                value && state.feed == Feed.Directs -> stringResource(R.string.mark_direct_review)
                screen is Screen.Results && screen.inbox -> stringResource(R.string.mark_inbox_review)
                value && screen is Screen.Timeline && screen.channel == null -> stringResource(R.string.mark_combined_review)
                value && (screen is Screen.Topics || screen is Screen.Timeline) -> stringResource(R.string.mark_channel_review, requireNotNull(screen.channelContext).name)
                else -> stringResource(R.string.range_scope, screen.rangeLabel())
            }) },
            confirmButton = { TextButton({ read = null; dispatch(Action.MarkRange(value)) }, enabled = available) {
                Text(stringResource(R.string.continue_label))
            } }, dismissButton = { TextButton({ read = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (deleting && review != null) AlertDialog(onDismissRequest = { deleting = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.delete_topic), style = type.titleLarge) },
        text = { Text(stringResource(R.string.confirm_delete_topic, destinationLabel(review.thread))) },
        confirmButton = { TextButton({ deleting = false; dispatch(Action.DeleteTopic(review)) }, enabled = ready) {
            Text(stringResource(R.string.delete_topic), color = palette.error)
        } }, dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun Option(value: Boolean, label: Int, enabled: Boolean, change: (Boolean) -> Unit) {
    Option(value, stringResource(label), enabled, change)
}

@Composable
internal fun Option(value: Boolean, label: String, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled, Role.Checkbox, onValueChange = change).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(value, null, enabled = enabled)
        Text(label, style = type.bodyMedium)
    }
}

@Composable
internal fun MoveDialog(editor: MoveEditor, state: Workspace, check: suspend (Move) -> MoveOptions, dispatch: (Action) -> Unit) {
    editor.impact?.let { impact ->
        MoveImpactDialog(impact, state, dispatch)
        return
    }
    val move = editor.move
    val enabled = state.changing == null && !state.sending && !editor.finding
    val target = move.to
    val destination = state.destination(move)
    var retry by remember { mutableIntStateOf(0) }
    val options = key(move.messageId, move.range, target.channel, state.permissionVersion, state.topicMoves[move.from.key], retry) {
        produceState<Result<MoveOptions>?>(null) {
            value = try { Result.success(check(move)) } catch (e: ChatFailure) { Result.failure(e) }
        }.value
    }
    val choices = options?.getOrNull()
    val issue = state.topicRules.issue(target.topic, choices?.policy ?: state.topicPolicy(target.channel))
    val restriction = if (choices != null && destination != null) choices.issue(move.copy(to = destination),
        policyTime(state.messageRules, choices.timestamp)) else null
    fun close() = dispatch(Action.CancelMove)
    fun edit(next: Move) = dispatch(Action.EditMove(next))
    var channelMenu by remember { mutableStateOf(false) }
    var rangeMenu by remember { mutableStateOf(false) }
    val labels = mapOf(MoveRange.One to R.string.this_message, MoveRange.FromHere to R.string.from_here,
        MoveRange.EntireTopic to R.string.whole_topic)
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.move_messages), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(destinationLabel(move.from), style = type.titleSmall)
            if (move.range != MoveRange.EntireTopic) {
                val timestamp = editor.start?.timestamp ?: state.messages.messageById(move.messageId)?.timestamp
                if (timestamp != null) Text(stringResource(R.string.move_start, move.messageId, LocalClock.current.exact(timestamp)),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            Box {
                ActionButton(stringResource(labels.getValue(move.range)), enabled, secondary = true) { rangeMenu = true }
                DropdownMenu(expanded = rangeMenu, onDismissRequest = { rangeMenu = false }, containerColor = palette.surface) {
                    labels.forEach { (range, label) ->
                        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                            rangeMenu = false
                            edit(move.copy(range = range))
                        })
                    }
                }
            }
            if (state.screen !is Screen.Thread && move.range != MoveRange.One) {
                Text(stringResource(R.string.move_outside_view), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            Box {
                ActionButton("#${target.channel.name}", enabled && editor.channels.isNotEmpty() &&
                    (choices?.access?.across == true || target.channel.id != move.from.channel.id), secondary = true) { channelMenu = true }
                DropdownMenu(expanded = channelMenu, onDismissRequest = { channelMenu = false }, containerColor = palette.surface) {
                    editor.channels.forEach { channel ->
                        DropdownMenuItem(text = { Text("#${channel.name}") }, onClick = {
                            channelMenu = false
                            val name = if (state.topicPolicy(channel) == TopicPolicy.GeneralOnly) "" else target.topic
                            edit(move.copy(to = Conversation.Thread(channel, name)))
                        })
                    }
                }
            }
            TopicField(target.topic, { edit(move.copy(to = target.copy(topic = it))) }, enabled = enabled)
            if (options == null || editor.finding || state.changing != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (options?.isFailure == true) {
                ProblemText((options.exceptionOrNull() as ChatFailure).problem)
                TextButton({ retry++ }, enabled = enabled) { Text(stringResource(R.string.retry)) }
            }
            if (issue != null) Text(issue.label(state.topicRules), style = type.bodySmall, color = palette.error)
            else if (editor.deadline != null || restriction == MoveIssue.Expired) {
                val window = editor.deadline
                val whole = move.range == MoveRange.EntireTopic
                val allowed = window?.allowed
                val total = window?.total
                val message = when {
                    !whole -> stringResource(R.string.move_expired)
                    allowed != null && total != null -> stringResource(R.string.move_recent_count, allowed, total)
                    else -> stringResource(R.string.move_topic_expired)
                }
                Text(message, style = type.bodySmall, color = palette.error)
                if (whole) {
                    Text(stringResource(R.string.move_ask_moderator), style = type.bodySmall)
                    if (window?.first != null || window == null && state.messageRules.level >= 445)
                        ActionButton(stringResource(R.string.move_review_recent), enabled && choices != null, secondary = true) {
                            dispatch(Action.ReviewRecentMove(editor))
                        }
                }
            } else if (restriction != null) Text(stringResource(when (restriction) {
                MoveIssue.Topic -> R.string.move_topic_denied
                MoveIssue.Channel -> R.string.move_channel_denied
                MoveIssue.Resolve -> R.string.move_resolve_denied
                MoveIssue.Post -> R.string.move_post_denied
                MoveIssue.Create -> R.string.move_create_denied
                MoveIssue.Expired -> R.string.move_expired
            }), style = type.bodySmall, color = palette.error)
            else if (destination?.topic == "") Text(destinationLabel(destination), style = type.bodySmall)
            if (target.channel.id != move.from.channel.id) Text(stringResource(R.string.move_audience), style = type.bodySmall)
            Option(move.notifyOld, R.string.notify_old, enabled) { edit(move.copy(notifyOld = it)) }
            Option(move.notifyNew, R.string.notify_new, enabled) { edit(move.copy(notifyNew = it)) }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton({ dispatch(Action.ConfirmMove) }, enabled = enabled && destination != null &&
            choices != null && issue == null && restriction == null && editor.deadline == null) {
            Text(stringResource(R.string.move))
        } }, dismissButton = { TextButton(::close, enabled = state.changing == null) { Text(stringResource(R.string.cancel)) } })
}
