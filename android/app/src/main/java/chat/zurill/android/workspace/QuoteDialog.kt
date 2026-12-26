package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun QuoteDialog(panel: QuotePanel, quotes: MessageQuotes, state: Workspace, me: Person, account: String,
                         schedule: Schedule, library: Library) {
    val shared = panel.sharedText
    val moving = panel.moving
    val scheduled = panel.scheduled
    val serverDraft = panel.serverDraft
    val files = panel.files
    val pending = files.filter { it.result == null }
    val oversized = pending.any { it.oversized(state.uploadLimitMiB) }
    val uncertain = pending.firstOrNull { it.uncertain }
    var retry by remember(panel) { mutableStateOf(false) }
    if (retry && uncertain != null) {
        RetryUpload(uncertain, { retry = false }) { retry = false; quotes.compose(panel) }
        return
    }
    var channelFilter by remember { mutableStateOf("") }
    var peopleFilter by remember { mutableStateOf("") }
    var topic by remember(panel.channel) { mutableStateOf("") }
    val visible = remember(state.messages, state.screen, state.mutesLoaded, state.mutedUsers, state.policies, state.subscriptions) {
        if (state.mutesLoaded) state.quotable() else emptyList()
    }
    val selected = panel.selected.map { it.id }.toSet()
    val changed = if (moving != null) !quotes.canMoveDraft || state.draft != moving.text
        else remember(visible, panel.selected) { !panel.matches(visible) }
    val step = panel.step
    val waiting = (shared != null || scheduled != null || serverDraft != null) && !state.mutesLoaded
    val unavailable = scheduled != null && (!LocalSavedFeatures.current.canChangeDestination(scheduled) ||
        panel.destination?.let { !state.acceptsScheduledDestination(it) || it is Conversation.Direct && panel.people.isEmpty() } == true)
    val enabled = !panel.busy && !changed && !waiting && !unavailable
    val first = step == QuoteStep.Messages || step == QuoteStep.Channels && !panel.choosing
    val channel = panel.channel
    val policy = channel?.let(state::topicPolicy)
    val name = state.topicRules.canonical(topic)
    val issue = policy?.let { state.topicRules.issue(topic, it) }
    val recipientsReady = panel.recipients.isNotEmpty() && panel.recipients.all { it in panel.people && it.id !in state.mutedUsers }
    val list = rememberLazyListState(visible.indexOfFirst { it.id == panel.anchor }.coerceAtLeast(0))
    val title = when (step) {
        QuoteStep.Messages -> R.string.select_messages
        QuoteStep.Channels -> when {
            moving != null || scheduled != null || serverDraft != null -> R.string.change_destination
            shared == null -> R.string.forward_to
            else -> R.string.share_destination
        }
        QuoteStep.Topic -> R.string.forward_topic
        QuoteStep.People -> R.string.forward_direct
        QuoteStep.Review -> when {
            scheduled != null -> R.string.schedule_destination_review
            serverDraft != null -> R.string.server_draft_destination_review
            moving != null -> R.string.move_draft_review
            files.isNotEmpty() -> R.string.share_files_review
            shared == null -> R.string.forward_review
            else -> R.string.share_review
        }
    }
    AlertDialog(onDismissRequest = quotes::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (shared != null || serverDraft != null) Text(account, style = type.labelMedium, color = palette.onSurfaceVariant)
            if (panel.busy || waiting) UploadProgress(if (panel.uploading != null) pending.firstOrNull() else null)
            panel.uploading?.let { Text(stringResource(R.string.share_uploading, files.indexOfFirst { row -> row.file === it } + 1,
                files.size, it.name), style = type.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            when {
                waiting -> Text(stringResource(R.string.share_waiting), style = type.bodySmall)
                unavailable || scheduled != null && panel.problem == Problem.QuoteUnavailable ->
                    Text(stringResource(R.string.schedule_destination_unavailable), color = palette.error, style = type.bodyMedium)
                moving != null && (changed || panel.problem == Problem.QuoteUnavailable) ->
                    Text(stringResource(R.string.move_draft_unavailable), color = palette.error, style = type.bodyMedium)
                changed -> Text(stringResource(R.string.quote_missing), color = palette.error, style = type.bodyMedium)
                shared != null && panel.problem == Problem.QuoteUnavailable -> Text(stringResource(R.string.share_unavailable),
                    color = palette.error, style = type.bodyMedium)
                panel.problem != null -> {
                    panel.problem?.let { UploadProblem(it, pending.firstOrNull()?.takeIf { step == QuoteStep.Review }) }
                    if (step == QuoteStep.People || step == QuoteStep.Topic) TextButton(quotes::retry) { Text(stringResource(R.string.retry)) }
                }
            }
            when (step) {
                QuoteStep.Messages -> {
                    Text(stringResource(R.string.quote_count, selected.size), style = type.titleSmall)
                    if (selected.isNotEmpty() && panel.reply == null) Text(stringResource(R.string.quote_mixed), style = type.bodySmall)
                    LazyColumn(Modifier.weight(1f, fill = false), state = list) {
                        items(visible, key = Message::id) { message ->
                            val checked = message.id in selected
                            Row(Modifier.fillMaxWidth().toggleable(checked, !panel.busy, Role.Checkbox) { quotes.toggle(message.id) }
                                .heightIn(min = 56.dp).padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked, null)
                                Column(Modifier.weight(1f)) {
                                    if (state.screen !is Screen.Thread) Text(destinationLabel(message.conversation), style = type.labelSmall)
                                    Text("${message.sender.displayName()} · ${timeLabel(message.timestamp, true)}", style = type.titleSmall)
                                    MessageSummary(message, 3)
                                }
                                if (!panel.busy) PreviewAction(message) {
                                    ReviewListedMessage(message, state.canPreviewLinkedMedia(message))
                                }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                    TextButton(quotes::forward, enabled = enabled && selected.isNotEmpty()) { Text(stringResource(R.string.forward_to)) }
                }
                QuoteStep.Channels -> if (!panel.awaitingFiles) {
                    TextButton(quotes::direct, enabled = enabled) { Text(stringResource(R.string.forward_direct)) }
                    Field(channelFilter, { channelFilter = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search)
                    val available = remember(state.subscriptions) { state.channels }
                    val channels = remember(available, channelFilter) {
                        val query = channelFilter.trim().removePrefix("#")
                        if (query.isEmpty()) available else available.filter { it.name.contains(query, true) }
                    }
                    if (channels.isEmpty() && !waiting) Text(stringResource(R.string.no_matches), style = type.bodySmall)
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(channels, key = Channel::id) { row ->
                            QuoteChoice("#${row.name}", enabled) { quotes.channel(row) }
                        }
                    }
                }
                QuoteStep.Topic -> if (channel != null) {
                    Text("#${channel.name}", style = type.titleSmall)
                    if (panel.problem == null) panel.posting?.let { PostingNotice(it) }
                    if (policy != TopicPolicy.GeneralOnly && (panel.posting == null || panel.posting == PostingIssue.RepliesOnly)) {
                        TopicField(topic, { topic = it }, enabled = enabled, search = true)
                        if (issue != null && topic.isNotEmpty()) Text(issue.label(state.topicRules), color = palette.error, style = type.bodySmall)
                        val rows = remember(panel.topics, state.topicRules.emptyLabel, topic) {
                            val query = topic.trim()
                            if (query.isEmpty()) panel.topics else panel.topics.filter {
                                it.name.ifEmpty { state.topicRules.emptyLabel.orEmpty() }.contains(query, true)
                            }
                        }
                        if (rows.isEmpty() && !panel.busy && panel.problem == null) Text(stringResource(
                            if (panel.posting == PostingIssue.RepliesOnly) R.string.no_matches else R.string.forward_no_topics), style = type.bodySmall)
                        LazyColumn(Modifier.weight(1f, fill = false)) {
                            items(rows, key = Topic::name) { row ->
                                QuoteChoice(row.name.ifEmpty { LocalEmptyTopic.current }, enabled) {
                                    quotes.reviewTopic(row.name)
                                }
                            }
                        }
                    }
                }
                QuoteStep.People -> {
                    val loaded = !panel.busy && panel.problem == null
                    if (loaded && panel.recipients.isNotEmpty() && !recipientsReady)
                        Text(stringResource(R.string.recipients_unavailable), color = palette.error, style = type.bodySmall)
                    else Text(stringResource(R.string.forward_recipient_hint), style = type.bodySmall)
                    panel.posting?.let { PostingNotice(it) }
                    Field(peopleFilter, { peopleFilter = it }, stringResource(R.string.filter_people), icon = R.drawable.ms_search)
                    if (panel.recipients.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(panel.recipients, key = Person::id) { person ->
                            RecipientChip(person, person.id in state.mutedUsers, loaded && person !in panel.people, !panel.busy) {
                                quotes.toggleRecipient(person)
                            }
                        }
                    }
                    val people = remember(panel.people, state.mutedUsers, peopleFilter) {
                        val query = peopleFilter.trim()
                        panel.people.filter { it.id !in state.mutedUsers && it.name.contains(query, true) }
                    }
                    if (people.isEmpty() && !panel.busy && panel.problem == null) Text(stringResource(R.string.no_matches))
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        items(people, key = Person::id) { person ->
                            val label = if (person.id == me.id) stringResource(R.string.forward_self, person.name) else person.displayName()
                            MemberChoice(label, "#${person.id}", person in panel.recipients, enabled && panel.canChoose(person, me)) { quotes.toggleRecipient(person) }
                        }
                    }
                }
                QuoteStep.Review -> if (!changed) LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    (panel.destination as? Conversation.Direct)?.let { chat -> item { GuestNotice(chat, me.id) } }
                    if (scheduled != null) item {
                        ScheduledDestinationReview(scheduled, panel)
                    } else if (serverDraft != null) item {
                        ServerDraftReview(serverDraft, panel)
                    } else if (moving != null) item {
                        DraftDestination(moving, panel)
                    } else item {
                        Text(destinationLabel(panel.destination), style = type.titleMedium)
                        Text(stringResource(when {
                            files.isNotEmpty() -> R.string.share_files_note
                            shared == null -> R.string.forward_note
                            else -> R.string.share_note
                        }), style = type.bodyMedium)
                        if (files.isNotEmpty()) state.uploadLimitMiB?.let {
                            Text(stringResource(R.string.upload_limit, it), style = type.bodySmall)
                        }
                    }
                    items(files) { row ->
                        SharedFileRow(row, state.uploadLimitMiB, !panel.busy && (files.size > 1 || !shared.isNullOrBlank()),
                            panel.problem != null && pending.firstOrNull() == row) { quotes.exclude(row) }
                    }
                    if (!shared.isNullOrEmpty()) item {
                        HorizontalDivider(color = palette.outlineVariant)
                        LocalReading { MarkdownReview(shared, sourceToggle = true) }
                    }
                    if (panel.selected.any { (it.conversation as? Conversation.Thread)?.channel?.private != false &&
                            it.conversation.key != panel.destination?.key }) item {
                        Text(stringResource(R.string.forward_private), style = type.titleSmall)
                    }
                    items(panel.selected, key = Message::id) { selectedMessage ->
                        // The selection pins the text, but link visibility can change during review.
                        val row = state.messages.messageById(selectedMessage.id) ?: return@items
                        HorizontalDivider(color = palette.outlineVariant)
                        val excerpt = panel.excerpt
                        if (excerpt == null) ReviewListedMessage(row, state.canPreviewLinkedMedia(row))
                        else {
                            Text(destinationLabel(row.conversation), style = type.labelMedium)
                            Text(row.sender.displayName(), style = type.titleSmall)
                            MarkdownReview(excerpt.text, widgets = false, images = state.canPreviewLinkedMedia(row))
                        }
                    }
                }
            }
        } }, confirmButton = {
            when (step) {
                QuoteStep.Messages -> TextButton(quotes::compose, enabled = enabled && panel.reply != null) { Text(stringResource(R.string.quote)) }
                QuoteStep.Channels -> Unit
                QuoteStep.Topic -> TextButton({ quotes.reviewTopic(topic) }, enabled = enabled && issue == null && panel.canPost(name) &&
                    (name.isNotEmpty() || policy != TopicPolicy.Inherit || state.topicRules.allowEmpty != null)) {
                    Text(if (name.isEmpty() && issue == null) stringResource(R.string.open_empty_topic, LocalEmptyTopic.current)
                        else stringResource(R.string.continue_label))
                }
                QuoteStep.People -> TextButton(quotes::reviewPeople, enabled = enabled && recipientsReady) { Text(stringResource(R.string.continue_label)) }
                QuoteStep.Review -> if (scheduled != null) TextButton({ schedule.useDestination(panel) }, enabled = enabled && !panel.sameDestination) {
                    Text(stringResource(R.string.schedule_destination_use))
                } else if (serverDraft != null) {
                    val drafts by library.state.collectAsStateWithLifecycle()
                    TextButton({ library.saveDestination(panel) }, enabled = enabled && !panel.sameDestination && drafts?.busy == false) {
                        Text(stringResource(R.string.server_draft_save_destination))
                    }
                } else if (moving != null) TextButton({ quotes.confirmMove(panel) }, enabled = enabled && !panel.sameDestination) {
                    Text(stringResource(R.string.transfer_draft))
                } else TextButton({ if (uncertain == null) quotes.compose() else retry = true }, enabled = enabled && !oversized) {
                    Text(stringResource(when {
                        pending.firstOrNull()?.confirmed != null -> R.string.resume_upload
                        uncertain != null -> R.string.share_retry
                        pending.isNotEmpty() -> R.string.share_upload
                        else -> R.string.forward_compose
                    }))
                }
            }
        }, dismissButton = { TextButton(quotes::back) { Text(stringResource(when {
            first -> R.string.cancel
            step == QuoteStep.Review && panel.busy && files.isNotEmpty() -> R.string.share_stop
            else -> R.string.back
        })) } })
}

@Composable
private fun DraftDestination(draft: LocalDraft, panel: QuotePanel) {
    val destination = panel.destination ?: return
    val channel = (destination as? Conversation.Thread)?.channel
    val source = (draft.chat as? Conversation.Thread)?.channel
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.draft_from, destinationLabel(draft.chat)), style = type.labelLarge, color = palette.onSurfaceVariant)
        Text(stringResource(R.string.draft_to, destinationLabel(destination)), style = type.titleMedium)
        if (panel.sameDestination) {
            Text(stringResource(R.string.same_draft_destination), style = type.bodyMedium)
            return@Column
        }
        if (channel == null || channel.id != source?.id) Text(stringResource(when {
            channel == null -> R.string.move_draft_dm
            channel.private -> R.string.move_draft_private
            else -> R.string.move_draft_public
        }), style = type.bodyMedium)
        if (panel.displaced != null) Text(stringResource(R.string.draft_keep_separate), style = type.bodyMedium)
        Text(stringResource(R.string.move_draft_note), style = type.bodySmall, color = palette.onSurfaceVariant)
        HorizontalDivider(color = palette.outlineVariant)
        MarkdownReview(draft.text)
    }
}

@Composable
private fun QuoteChoice(label: String, enabled: Boolean, click: () -> Unit) {
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = type.bodyLarge)
        Symbol(R.drawable.ms_chevron_right)
    }
}
