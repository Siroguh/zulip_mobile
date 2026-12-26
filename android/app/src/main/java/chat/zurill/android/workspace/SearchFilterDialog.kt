package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val labels = mapOf(
    "date" to R.string.search_date, "near" to R.string.search_near, "with" to R.string.search_with,
    "id" to R.string.search_id, "channel" to R.string.search_channel, "topic" to R.string.search_topic,
    "sender" to R.string.search_sender, "mentions" to R.string.search_mentions, "dm" to R.string.search_exact_dm,
    "dm-including" to R.string.search_including, "channels" to R.string.search_channel_type,
    "has" to R.string.search_contains, "is" to R.string.search_status, "in" to R.string.search_in_feed,
)

private data class EditFilter(val operator: String, val excluded: Boolean, val previous: SearchClause? = null)

private fun Term.day() = runCatching { LocalDate.parse(operand) }.getOrNull()

@Composable
internal fun SearchFilters(text: String, scope: Conversation?, store: WorkspaceStore, state: Workspace, level: Int,
                          change: (TextFieldValue) -> Unit) {
    val focus = LocalFocusManager.current
    val initial = remember(text, scope) { Search(text, scope) }
    var open by remember(store, state.visit, initial, level) { mutableStateOf(false) }
    FilterChip(initial.hasFilters, onClick = { focus.clearFocus(); open = true }, label = {
        Text(if (initial.hasFilters) stringResource(R.string.search_filter_count, initial.filters.size)
            else stringResource(R.string.search_filters), style = type.labelMedium)
    })
    if (!open) return
    var draft by remember { mutableStateOf(initial) }
    var edit by remember { mutableStateOf<EditFilter?>(null) }
    fun back() { if (edit != null) edit = null else open = false }
    fun pick(term: Term) {
        val target = edit ?: return
        draft = draft.editFilter(target.previous, term)
        edit = null
    }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().imePadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                val current = edit
                if (current == null || current.operator == "date") {
                    FilterHeader(R.string.message_filters, ::back, apply = {
                        open = false
                        if (draft != initial) draft.resumeTyping().let { change(TextFieldValue(it, TextRange(it.length))) }
                    })
                    FilterList(draft, state, store.searchSuggestions.knownPeople, level, { edit = it }, { clause ->
                        if (clause in draft.filters) draft = draft.editFilter(clause, null)
                    })
                    if (current != null) {
                        MessageDatePicker(current.previous?.term?.day(), ::back) { pick(Term("date", it.toString())) }
                    }
                } else FilterEditor(current, draft, store, state, level, ::back, ::pick)
            }
        }
    }
}

@Composable
private fun FilterHeader(title: Int, back: () -> Unit, enabled: Boolean = true, apply: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), back)
        Text(stringResource(title), Modifier.weight(1f).semantics { heading() }, style = type.titleMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (apply != null) TextButton(apply, enabled = enabled) { Text(stringResource(R.string.done)) }
    }
    HorizontalDivider(color = palette.outlineVariant)
}

@Composable
private fun Term.description(state: Workspace, directory: Map<Long, Person>): String {
    val choice = SearchFilter.choices(operator)?.find { it.operand == operand }
    val value = when (operator) {
        "date" -> day()?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) ?: operand
        "topic" -> operand.ifEmpty { LocalEmptyTopic.current }
        "channel" -> operand.toLongOrNull()?.let { state.subscriptions[it]?.channel?.name } ?: operand
        "sender", "mentions", "dm", "dm-including" -> {
            val you = stringResource(R.string.you)
            operand.split(',').joinToString { id ->
                val number = id.toLongOrNull()
                val person = number?.let { directory[it] ?: state.inboxPeople[it] }
                when {
                    id == "me" -> you
                    number == null -> id
                    state.mutesLoaded && number !in state.mutedUsers && person != null -> "${person.name} (#$id)"
                    else -> "#$id"
                }
            }
        }
        else -> operand
    }
    val summary = if (choice != null) stringResource(choice.label)
        else stringResource(R.string.search_filter_value, stringResource(labels.getValue(operator)), value)
    return if (negated) stringResource(R.string.search_excluded, summary) else summary
}

@Composable
private fun FilterList(draft: Search, state: Workspace, known: List<Person>, level: Int,
                       edit: (EditFilter) -> Unit, remove: (SearchClause) -> Unit) {
    val directory = remember(known) { known.associateBy { it.id } }
    var exclude by remember { mutableStateOf(false) }
    val available = draft.filterOperators(level, exclude)
    val editable = draft.filterOperators(level, false)
    val anchor = draft.filters.singleOrNull { it.term.operator == "near" || it.term.operator == "date" }
    val issue = draft.issue(level)
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 16.dp)) {
        draft.scope?.let { chat -> item {
            Text(stringResource(R.string.search_filter_value, stringResource(R.string.search_conversation), destinationLabel(chat)),
                Modifier.padding(16.dp), style = type.bodyMedium)
        } }
        if (issue != null) item {
            Text(stringResource(issue.label), Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = type.bodySmall, color = palette.error)
        }
        items(draft.filters) { clause ->
            val term = clause.term
            val label = term.description(state, directory)
            val canEdit = term.operator in editable
            Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val action = if (!canEdit) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.edit)) {
                    edit(EditFilter(term.operator, term.negated, clause))
                }
                Row(Modifier.weight(1f).then(action).heightIn(min = 48.dp).padding(start = 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f).padding(vertical = 8.dp), style = type.bodyMedium)
                    if (canEdit) Symbol(R.drawable.ms_edit_square, color = palette.primary)
                }
                Tool(R.drawable.ms_close, stringResource(R.string.search_remove_filter, label)) { remove(clause) }
            }
        }
        item {
            HorizontalDivider(color = palette.outlineVariant)
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.search_filters), Modifier.padding(top = 12.dp).semantics { heading() },
                    style = type.titleSmall, color = palette.primary)
                Option(exclude, R.string.search_exclude, true) { exclude = it }
            }
        }
        items(available) { operator ->
            val position = operator == "date" || operator == "near"
            if (position && draft.anchored && (anchor == null || anchor.term.operator == operator)) return@items
            if (operator == "with" && draft.followsMessage) return@items
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { edit(EditFilter(operator, exclude)) }
                .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.Center) {
                val name = stringResource(labels.getValue(operator))
                Text(if (position && anchor != null) stringResource(R.string.search_replace_anchor, name) else name, style = type.bodyLarge)
                if (operator == "date") Text(stringResource(R.string.date_jump_hint, ZoneId.systemDefault().id),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ColumnScope.FilterEditor(edit: EditFilter, draft: Search, store: WorkspaceStore, state: Workspace, level: Int,
                                   back: () -> Unit, pick: (Term) -> Unit) {
    val operator = edit.operator
    val original = edit.previous?.term
    val numeric = operator == "near" || operator == "with" || operator == "id"
    val direct = operator == "dm" || operator == "dm-including"
    var excluded by remember { mutableStateOf(edit.excluded) }
    var query by remember { mutableStateOf(if (numeric) original?.operand.orEmpty() else "") }
    var people by remember { mutableStateOf(if (direct) original?.operand.orEmpty().split(',').filter(String::isNotEmpty) else emptyList()) }
    val title = labels.getValue(operator)
    val candidate = when {
        numeric -> Term(operator, query, excluded)
        direct -> Term(operator, people.joinToString(","), excluded)
        else -> original?.copy(negated = excluded)
    }
    val valid = remember(candidate, level) {
        candidate != null && Search("").editFilter(null, candidate).let {
            it.filters.singleOrNull()?.term == candidate && it.issue(level) == null
        }
    }
    FilterHeader(title, back, valid && (numeric || query.isEmpty()), candidate?.let { term -> { pick(term) } })
    if (numeric) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Field(query, { query = it }, stringResource(R.string.search_message_number), keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
            if (query.isNotEmpty() && !valid) Text(stringResource(R.string.search_invalid_id), style = type.bodySmall, color = palette.error)
        }
        return
    }
    val channels = remember(state.subscriptions) { state.channels }
    val data by store.searchSuggestions.state.collectAsStateWithLifecycle()
    val directory = remember(data.people) { data.people.associateBy { it.id } }
    val completion = remember(draft, operator, excluded, people, query, channels, level) {
        draft.filterCompletion(operator, excluded, people, query, channels, level)
    }
    val header: @Composable () -> Unit = {
        Column(Modifier.padding(horizontal = 16.dp)) {
            if (!direct && candidate != null) Text(candidate.description(state, directory), Modifier.padding(top = 8.dp), style = type.bodyMedium)
            Option(excluded, R.string.search_exclude, true) { excluded = it }
            if (people.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                people.forEachIndexed { index, person ->
                    val id = person.toLongOrNull()
                    val name = if (id != null && state.mutesLoaded && id !in state.mutedUsers) directory[id]?.name else null
                    val label = when {
                        person == "me" -> stringResource(R.string.you)
                        name != null -> "$name (#$id)"
                        id != null -> "#$id"
                        else -> person
                    }
                    val remove = stringResource(R.string.remove_recipient, label)
                    InputChip(selected = true, onClick = { people = people.filterIndexed { i, _ -> i != index } },
                        label = { Text(label) }, trailingIcon = { Symbol(R.drawable.ms_close) }, shape = control,
                        modifier = Modifier.semantics { contentDescription = remove })
                }
            }
            if (SearchFilter.choices(operator) == null) {
                val hint = when (operator) {
                    "channel" -> R.string.filter_channels
                    "topic" -> R.string.filter_topics
                    else -> R.string.filter_people
                }
                Field(query, { query = it }, stringResource(hint), Modifier.padding(bottom = 8.dp), icon = R.drawable.ms_search) {
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
                // Without a channel, suggestions only cover topics in the loaded messages.
                if (operator == "topic" && query.isNotBlank()) TextButton({ pick(Term(operator, query, excluded)) }) {
                    Text(stringResource(R.string.search_use_topic, query))
                }
            }
        }
    }
    if (completion == null) Column(Modifier.verticalScroll(rememberScrollState())) {
        header()
        Text(stringResource(R.string.no_suggestions), Modifier.padding(16.dp), style = type.bodySmall)
    } else SearchOptions(completion, store, state, channels, Modifier.weight(1f), header) { option, another ->
        if (!direct) pick(option.term(operator, excluded))
        else {
            val selected = people.map { if (it == "me") store.client.me.id.toString() else it } + option.operand
            if (another) { people = selected; query = "" }
            else pick(Term(operator, selected.joinToString(","), excluded))
        }
    }
}
