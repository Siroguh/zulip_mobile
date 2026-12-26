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
internal fun ParticipantDialog(view: Inspection, participants: MessageParticipants?, names: TranscriptNames, me: Person,
                               retryNames: () -> Unit, dispatch: (Action) -> Unit) {
    val receipts = view.detail == Detail.Readers
    val loading = receipts && view.info == null
    val problem = (view.info as? MessageInfo.Readers)?.problem
    var query by remember(view.id, view.detail, view.item) { mutableStateOf("") }
    val ids = participants?.ids.orEmpty()
    val you = stringResource(R.string.you)
    val filtered = remember(ids, names.people, query, you, me) {
        val term = query.trim()
        val exact = term.removePrefix("#").toLongOrNull()
        ids.mapNotNull { id ->
            val person = if (id == me.id) me else names.people[id]
            if (term.isEmpty() || exact == id || person?.name?.contains(term, true) == true || id == me.id && you.contains(term, true))
                person ?: Person(id, "#$id") else null
        }.sortedWith(compareBy<Person> { it.id != me.id }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
    }
    fun close() = dispatch(Action.CloseInspection)
    fun refresh() = dispatch(Action.Inspect(view.id, Detail.Readers))
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            val label = stringResource(if (receipts) R.string.readers else R.string.voters)
            Text(if (participants == null || problem != null) label else stringResource(R.string.participant_count, label, ids.size),
                Modifier.weight(1f), style = type.titleLarge)
            if (receipts && !loading && problem == null && participants != null)
                Tool(R.drawable.ms_refresh, stringResource(R.string.refresh)) { refresh() }
        } },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (problem != null) {
                ProblemText(problem)
                TextButton(::refresh) { Text(stringResource(R.string.retry)) }
            } else if (participants == null) Text(stringResource(R.string.participants_unavailable))
            else {
                if (ids.isNotEmpty()) Field(query, { query = it }, stringResource(R.string.filter_people), icon = R.drawable.ms_search)
                if (names.loading && ids.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    item {
                        if (receipts) Text(stringResource(R.string.receipt_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                        else Text(participants.option.orEmpty(), style = type.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider(color = palette.outlineVariant)
                    }
                    names.problem?.takeIf { ids.isNotEmpty() }?.let { failure -> item {
                        ProblemText(failure)
                        TextButton(retryNames) { Text(stringResource(R.string.retry)) }
                    } }
                    if (ids.isEmpty() || filtered.isEmpty() && !names.loading) item {
                        Text(stringResource(when {
                            ids.isNotEmpty() -> R.string.no_matches
                            receipts -> R.string.no_receipts
                            else -> R.string.no_voters
                        }), Modifier.padding(vertical = 12.dp))
                    }
                    items(filtered, key = Person::id) { ParticipantRow(it, me, dispatch) }
                }
            }
        } }, confirmButton = { TextButton(::close) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun ParticipantRow(person: Person, me: Person, dispatch: (Action) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.view_profile)) {
        dispatch(Action.CloseInspection)
        dispatch(Action.ViewProfile(person))
    }, verticalAlignment = Alignment.CenterVertically) {
        Text(if (person.id == me.id) stringResource(R.string.you) else person.displayName(), Modifier.weight(1f), style = type.bodyLarge)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
}
