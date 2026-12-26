package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun TopicFilters(filter: TopicFilter, change: (TopicFilter) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        TopicChoice(filter.view, TopicView.entries, { when (it) {
            TopicView.All -> R.string.all_topics
            TopicView.Standard -> R.string.standard_topics
            TopicView.Followed -> R.string.followed
            TopicView.NotFollowed -> R.string.not_followed
            TopicView.Muted -> R.string.muted_topics
        } }) { change(filter.copy(view = it)) }
        TopicChoice(filter.status, TopicStatus.entries, { when (it) {
            TopicStatus.Any -> R.string.any_topic_status
            TopicStatus.Unresolved -> R.string.unresolved_topics
            TopicStatus.Resolved -> R.string.resolved_topics
        } }) { change(filter.copy(status = it)) }
    }
}

@Composable
internal fun ConversationFilter(topics: RecentTopics, change: (RecentTopics) -> Unit) {
    val level = LocalSavedFeatures.current.level
    val choices = RecentTopics.entries.filter { it != RecentTopics.Followed || level >= 219 }
    TopicChoice(topics, choices, { when (it) {
        RecentTopics.Standard -> R.string.standard_topics
        RecentTopics.All -> R.string.all_topics
        RecentTopics.Followed -> R.string.followed_topics
    } }, change)
}

@Composable
internal fun InboxFilters(filter: InboxFilter, change: (InboxFilter) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ConversationFilter(filter.topics) { change(filter.copy(topics = it)) }
        Field(filter.query, { change(filter.copy(query = it)) }, stringResource(R.string.filter_inbox), Modifier.weight(1f)) {
            if (filter.query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { change(filter.copy(query = "")) }
        }
    }
}

@Composable
internal fun <T> TopicChoice(current: T, choices: List<T>, label: (T) -> Int, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton({ expanded = true }, Modifier.heightIn(min = 48.dp), shape = control) {
            Text(stringResource(label(current)), style = type.labelLarge)
            Symbol(R.drawable.ms_chevron_right, Modifier.rotate(90f))
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
            for (choice in choices) DropdownMenuItem(
                text = { Text(stringResource(label(choice))) }, modifier = Modifier.semantics { selected = choice == current },
                onClick = { expanded = false; choose(choice) },
            )
        }
    }
}
