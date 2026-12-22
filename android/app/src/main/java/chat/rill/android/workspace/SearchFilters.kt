package chat.rill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val SearchIssue.label get() = when (this) {
    SearchIssue.InvalidId -> R.string.search_invalid_id
    SearchIssue.InvalidDate -> R.string.search_invalid_date
    SearchIssue.MultipleAnchors -> R.string.search_one_anchor
    SearchIssue.UnsupportedDate -> R.string.search_no_dates
    SearchIssue.ConflictingScope -> R.string.search_scope_conflict
    SearchIssue.UnsupportedWith -> R.string.search_no_with
    SearchIssue.MultipleWith -> R.string.search_one_with
    SearchIssue.UnsupportedMentions -> R.string.search_no_mentions
    SearchIssue.ChoosePerson -> R.string.search_choose_person
    SearchIssue.MissingOperand -> R.string.search_missing_value
    SearchIssue.UnknownOperand -> R.string.search_unknown_value
    SearchIssue.UnsupportedFilter -> R.string.search_unsupported_filter
    SearchIssue.MixedDestinations -> R.string.search_mixed_destinations
}

internal val SearchFilter.label get() = when (this) {
    SearchFilter.Public -> R.string.search_public
    SearchFilter.WebPublic -> R.string.search_web_public
    SearchFilter.Archived -> R.string.archived_channels
    SearchFilter.Unread -> R.string.unread
    SearchFilter.Starred -> R.string.starred
    SearchFilter.Mentioned -> R.string.mentions
    SearchFilter.Alerted -> R.string.alert_words
    SearchFilter.Direct -> R.string.direct_messages
    SearchFilter.Resolved -> R.string.resolved_topics
    SearchFilter.Followed -> R.string.followed
    SearchFilter.Muted -> R.string.muted
    SearchFilter.Link -> R.string.search_links
    SearchFilter.Attachment -> R.string.files
    SearchFilter.Image -> R.string.search_images
    SearchFilter.Reaction -> R.string.received_reactions
    SearchFilter.Home -> R.string.combined_feed
    SearchFilter.All -> R.string.search_everywhere
}

@Composable
internal fun SearchFilters(level: Int, scoped: Boolean, insert: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { open = true }, label = { Text(stringResource(R.string.search_filters), style = type.labelMedium) })
        DropdownMenu(open, { open = false }, containerColor = palette.surface) {
            var exclude by remember { mutableStateOf(false) }
            Box(Modifier.padding(horizontal = 16.dp)) {
                Option(exclude, R.string.search_exclude, true) { exclude = it }
            }
            HorizontalDivider()
            @Composable fun option(prefix: String, label: Int, example: String) {
                val operator = if (exclude) "-$prefix" else prefix
                DropdownMenuItem(text = { Column {
                    Text(stringResource(label), style = type.bodyMedium)
                    Text(operator + example, style = type.bodySmall, color = palette.onSurfaceVariant)
                } }, onClick = { open = false; insert(operator) })
            }
            option("has:", R.string.search_contains, "image")
            option("is:", R.string.search_status, "unread")
            if (!scoped) option("channels:", R.string.search_channel_type, "public")
            option("in:", R.string.search_in_feed, "home")
            if (!exclude) {
                option("id:", R.string.search_id, "12345")
                if (!scoped && level >= 271) option("with:", R.string.search_with, "12345")
                option("near:", R.string.search_near, "12345")
                if (level >= 445) option("date:", R.string.search_date, "2025-01-31")
            }
            option("sender:", R.string.search_sender, "me")
            if (level >= 446) option("mentions:", R.string.search_mentions, "42")
            if (!scoped) {
                option("channel:", R.string.search_channel, "design")
                option("topic:", R.string.search_topic, "\"Inbox layout\"")
                option("dm:", R.string.direct_messages, "42,57")
                if (level >= 177) option("dm-including:", R.string.search_including, "42,57")
            }
        }
    }
}

@Composable
internal fun SearchChoices(input: Selection, store: WorkspaceStore, state: Workspace, level: Int, change: (Selection) -> Unit) {
    val channels = remember(state.subscriptions) { state.channels }
    val completion = remember(input, channels, level) { input.searchCompletion(channels, level) } ?: return
    val suggestions = store.searchSuggestions
    val data by suggestions.state.collectAsStateWithLifecycle()
    val source = completion.source
    DisposableEffect(suggestions, source) {
        suggestions.show(source)
        onDispose { suggestions.show(null) }
    }
    val me = store.client.me.id
    val empty = LocalEmptyTopic.current
    val recent = if (source is SearchSource.Topics && source.channel == null) state.messages else null
    val index by store.directs.index.collectAsStateWithLifecycle()
    val conversations = remember(completion.direct, index, data.people, state.mutedUsers, me) {
        if (completion.direct) index.resolve(store.client.me, data.people.associateBy { it.id }, state.mutedUsers, groupsOnly = true) else emptyList()
    }
    val options = remember(completion, data, channels, recent, state.mutedUsers, state.mutesLoaded, empty, me, conversations) {
        completion.options(state, data, empty, me, channels, conversations)
    }
    val problem = data.problem
    if (data.source != source || data.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (problem != null) Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ProblemText(problem, Modifier.weight(1f))
        TextButton(suggestions::retry) { Text(stringResource(R.string.retry)) }
    } else if (options.isEmpty()) Text(stringResource(R.string.no_suggestions), style = type.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.onSurfaceVariant)
    else key(completion) {
        val height = if (source is SearchSource.Filters) 216.dp else 152.dp
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = height)) {
            items(options) { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { change(completion.choose(option)) }
                    .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val filter = option.filter
                    if (option.group) Symbol(R.drawable.ms_group, Modifier.padding(end = 8.dp).size(18.dp), palette.onSurfaceVariant)
                    if (filter != null) {
                        Text(stringResource(filter.label), Modifier.weight(1f), style = type.bodyMedium)
                        Text(option.label, style = type.bodySmall, color = palette.onSurfaceVariant)
                    } else Text(option.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = type.bodyLarge)
                    option.id?.let { Text("#$it", Modifier.padding(horizontal = 8.dp), style = type.bodySmall, color = palette.onSurfaceVariant) }
                    if (completion.direct && !option.group && option.id != me && input.text.getOrNull(completion.range.end) != ',') {
                        Tool(R.drawable.ms_add, stringResource(R.string.search_add_next, option.label)) { change(completion.choose(option, another = true)) }
                    }
                }
            }
        }
    }
}
