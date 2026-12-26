package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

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
internal fun SearchChoices(input: Selection, store: WorkspaceStore, state: Workspace, level: Int, change: (Selection) -> Unit) {
    val channels = remember(state.subscriptions) { state.channels }
    val completion = remember(input, channels, level) { input.searchCompletion(channels, level) } ?: return
    val height = if (completion.source is SearchSource.Filters) 216.dp else 152.dp
    SearchOptions(completion, store, state, channels, Modifier.heightIn(max = height)) { option, another ->
        change(completion.choose(option, another))
    }
}

@Composable
internal fun SearchOptions(completion: SearchCompletion, store: WorkspaceStore, state: Workspace, channels: List<Channel>,
                          modifier: Modifier, header: (@Composable () -> Unit)? = null, choose: (SearchOption, Boolean) -> Unit) {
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
    val list = remember(if (header == null) completion else null) { LazyListState() }
    if (header != null) LaunchedEffect(completion.selected) { list.requestScrollToItem(0) }
    LazyColumn(modifier.fillMaxWidth(), state = list) {
        if (header != null) item { header() }
        if (data.source != source || data.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (problem != null) item {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                ProblemText(problem, Modifier.weight(1f))
                TextButton(suggestions::retry) { Text(stringResource(R.string.retry)) }
            }
        } else if (options.isEmpty()) item {
            Text(stringResource(R.string.no_suggestions), style = type.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = palette.onSurfaceVariant)
        } else items(options) { option ->
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { choose(option, false) }.heightIn(min = 48.dp)
                .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val filter = option.filter
                if (option.group) Symbol(R.drawable.ms_group, Modifier.padding(end = 8.dp).size(18.dp), palette.onSurfaceVariant)
                if (filter != null) {
                    Text(stringResource(filter.label), Modifier.weight(1f), style = type.bodyMedium)
                    if (header == null) Text(option.label, style = type.bodySmall, color = palette.onSurfaceVariant)
                } else Text(option.label, Modifier.weight(1f), maxLines = if (header == null) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis, style = type.bodyLarge)
                option.id?.let { Text("#$it", Modifier.padding(horizontal = 8.dp), style = type.bodySmall, color = palette.onSurfaceVariant) }
                if (completion.direct && !option.group && option.id != me && completion.range.text.getOrNull(completion.range.end) != ',') {
                    Tool(R.drawable.ms_add, stringResource(R.string.search_add_next, option.label)) { choose(option, true) }
                }
            }
        }
    }
}
