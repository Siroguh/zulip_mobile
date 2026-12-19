package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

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
