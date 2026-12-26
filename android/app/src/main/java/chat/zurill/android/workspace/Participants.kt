package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ParticipantDialog(chat: Conversation, state: Workspace, load: suspend (Conversation, Participants?) -> Participants,
                               close: () -> Unit, profile: (Person) -> Unit) {
    var query by remember { mutableStateOf("") }
    var page by remember(state.permissionVersion, chat) { mutableStateOf<Participants?>(null) }
    var loading by remember(state.permissionVersion, chat) { mutableStateOf(true) }
    var problem by remember { mutableStateOf<Problem?>(null) }
    LaunchedEffect(loading, state.permissionVersion, chat) {
        if (loading) {
            problem = null
            try { page = load(chat, page) } catch (e: ChatFailure) { problem = e.problem }
            loading = false
        }
    }
    val list = rememberLazyListState()
    val members = page?.subscribers
    val matches = remember(page, query, state.mutedUsers) {
        val term = query.trim()
        page?.people.orEmpty().filter { it.id !in state.mutedUsers && (it.name.contains(term, true) || it.id.toString() == term.removePrefix("#")) }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.conversation_people), style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(destinationLabel(chat), style = type.titleSmall)
            Field(query, { query = it; list.requestScrollToItem(0) }, stringResource(R.string.filter_people), icon = R.drawable.ms_search)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (chat is Conversation.Thread && page != null && members == null) Text(stringResource(R.string.subscribers_unknown), style = type.bodySmall)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list) {
                items(matches, key = { it.id }) { person ->
                    Row(Modifier.fillMaxWidth().clickable { profile(person) }.heightIn(min = 52.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(person.displayName(), Modifier.weight(1f), style = type.bodyLarge)
                        if (members != null) Text(stringResource(if (person.id in members) R.string.person_joined else R.string.person_not_joined),
                            style = type.labelMedium, color = palette.onSurfaceVariant)
                    }
                }
                if (!loading && problem == null && matches.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                if (page?.limited == true) item { Text(stringResource(R.string.participant_limit), style = type.bodySmall) }
            }
            problem?.let { ProblemText(it) }
            if (!loading && (problem != null || page?.before != null)) TextButton({ loading = true }) {
                Text(stringResource(if (problem != null) R.string.retry else R.string.earlier_participants))
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun MoveImpactDialog(impact: MoveImpact, state: Workspace, dispatch: (Action) -> Unit) {
    val enabled = state.changing == null
    val crossing = impact.move.from.channel.id != impact.move.to.channel.id
    fun back() = dispatch(Action.ReviseMove)
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(if (impact.merge) R.string.merge_title else R.string.move_messages), style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text(destinationLabel(impact.move.from) + " → " + destinationLabel(impact.move.to), style = type.titleSmall) }
                if (impact.merge) item { Text(stringResource(R.string.merge_explanation), color = palette.error) }
                if (crossing) {
                    item { Text(stringResource(R.string.move_audience)) }
                    val missing = impact.missing
                    item { Text(stringResource(when {
                        missing == null -> R.string.subscribers_unknown
                        missing.isEmpty() -> R.string.move_members_present
                        else -> R.string.move_members_missing
                    }), style = type.titleSmall) }
                    items(missing.orEmpty(), key = { it.id }) {
                        Text(if (it.id in state.mutedUsers) stringResource(R.string.muted_user) else it.displayName())
                    }
                    if (impact.incomplete) item { Text(stringResource(R.string.participant_limit), color = palette.error) }
                }
            }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton({ dispatch(Action.AcceptMove(impact)) }, enabled = enabled) {
            Text(stringResource(if (impact.merge) R.string.merge_confirm else R.string.move))
        } }, dismissButton = { TextButton(::back, enabled = enabled) { Text(stringResource(R.string.back)) } })
}
