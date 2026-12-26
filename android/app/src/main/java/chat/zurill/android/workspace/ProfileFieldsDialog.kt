package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.util.UUID

private val FieldKind.title get() = when (this) {
    FieldKind.ShortText -> R.string.field_short
    FieldKind.Paragraph -> R.string.field_paragraph
    FieldKind.Choice -> R.string.field_dropdown
    FieldKind.Date -> R.string.field_date
    FieldKind.Link -> R.string.field_link
    FieldKind.People -> R.string.field_users
    FieldKind.External -> R.string.field_external
    FieldKind.Pronouns -> R.string.field_pronouns
    FieldKind.Unknown -> R.string.field_unavailable
}

@Composable
internal fun ProfileFieldsDialog(panel: FieldsPanel, settings: ProfileFieldSettings, organization: String) {
    val schema = panel.schema
    var picking by remember(schema) { mutableStateOf(false) }
    var draft by remember(schema) { mutableStateOf<FieldChange.Write?>(null) }
    var order by remember(schema) { mutableStateOf<List<CustomField>?>(null) }
    var review by remember(panel) { mutableStateOf<FieldChange?>(null) }
    var filter by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val edit = draft
    val sorted = order
    val ready = !panel.saving && !panel.loading && schema != null
    val browsing = edit == null && !picking && sorted == null
    fun back() {
        when {
            panel.saving -> return
            review != null -> review = null
            edit != null -> draft = null
            picking -> picking = false
            sorted != null -> order = null
            else -> settings.close()
        }
    }
    LaunchedEffect(filter, panel.notice, panel.problem) {
        if (browsing) list.scrollToItem(0)
    }
    if (schema != null) review?.let { change ->
        FieldReview(organization, schema, change, ::back) {
            draft = null
            order = null
            review = null
            picking = false
            filter = ""
            settings.save(schema, change)
        }
        return
    }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().imePadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
                    Text(stringResource(when {
                        sorted != null -> R.string.fields_order
                        picking -> R.string.field_add
                        edit != null -> R.string.field_edit
                        else -> R.string.profile_fields
                    }), Modifier.weight(1f), style = type.titleMedium)
                    if (browsing && !panel.saving && !panel.loading)
                        Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), settings::refresh)
                    if (ready && browsing) Tool(R.drawable.ms_add, stringResource(R.string.field_add)) { picking = true }
                    val proposal = edit?.copy(spec = edit.spec.normalized()) ?: sorted?.let { FieldChange.Reorder(it.map(CustomField::id)) }
                    if (proposal != null) TextButton({ review = proposal }, enabled = ready && schema.allows(proposal)) {
                        Text(stringResource(R.string.joining_review))
                    }
                }
                HorizontalDivider(color = palette.outlineVariant)
                if (panel.saving || panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                when {
                    schema != null && edit != null -> FieldEditor(schema, edit, { draft = edit.copy(spec = it) }, { review = FieldChange.Delete(it) })
                    schema != null && picking -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { Text(stringResource(R.string.field_pick), style = type.bodyMedium) }
                        items(schema.kinds) { kind ->
                            ActionButton(stringResource(kind.title), secondary = true) {
                                draft = FieldChange.Write(null, FieldSpec(kind, choices = if (kind == FieldKind.Choice) listOf(newChoice()) else emptyList()))
                            }
                        }
                        if (schema.availableProviders.isNotEmpty()) item { Text(stringResource(R.string.field_providers), style = type.titleMedium) }
                        items(schema.availableProviders.entries.toList()) { (key, provider) ->
                            ActionButton(provider.name, secondary = true) {
                                draft = FieldChange.Write(null, FieldSpec(FieldKind.External, provider.name, provider.hint, provider = key))
                            }
                        }
                    }
                    sorted != null -> LazyColumn(contentPadding = PaddingValues(16.dp)) {
                        itemsIndexed(sorted, key = { _, field -> field.id }) { index, field ->
                            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(field.spec.name, Modifier.weight(1f))
                                MoveButtons(index, sorted.lastIndex, field.spec.name) { to -> order = sorted.moved(index, to) }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                    else -> LazyColumn(state = list, contentPadding = PaddingValues(16.dp)) {
                        item { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(stringResource(R.string.fields_scope, organization), style = type.bodyMedium)
                            panel.problem?.let { ProblemText(it) }
                            panel.notice?.let { Text(stringResource(when (it) {
                                FieldNotice.Changed -> R.string.fields_changed
                                FieldNotice.Saved -> R.string.fields_saved
                                FieldNotice.Unconfirmed -> R.string.fields_unconfirmed
                            }), color = if (it == FieldNotice.Saved) palette.onSurface else palette.error) }
                            if (schema != null) {
                                Field(filter, { filter = it }, stringResource(R.string.fields_filter), icon = R.drawable.ms_search)
                                if (schema.fields.size > 1) TextButton({ order = schema.fields }, enabled = ready) { Text(stringResource(R.string.fields_order)) }
                            }
                        } }
                        val visible = schema?.fields.orEmpty().filter { it.spec.name.contains(filter.trim(), ignoreCase = true) }
                        if (ready && visible.isEmpty()) item { Text(stringResource(R.string.empty)) }
                        items(visible, key = { it.id }) { field ->
                            val spec = field.spec
                            HorizontalDivider(color = palette.outlineVariant)
                            Column(Modifier.fillMaxWidth().clickable(enabled = ready && spec.kind != FieldKind.Unknown,
                                onClickLabel = stringResource(R.string.field_edit)) { draft = FieldChange.Write(field, spec) }
                                .padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(spec.name, Modifier.weight(1f), style = type.titleMedium)
                                    if (spec.kind != FieldKind.Unknown) Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
                                }
                                Text(listOfNotNull(stringResource(spec.kind.title), if (spec.required) stringResource(R.string.field_required) else null,
                                    if (spec.summary) stringResource(R.string.field_summary_short) else null,
                                    if (!spec.editable) stringResource(R.string.field_admin_only) else null).joinToString(" · "),
                                    style = type.bodyMedium, color = palette.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun newChoice() = FieldChoice(UUID.randomUUID().toString(), "")
private fun <T> List<T>.moved(from: Int, to: Int) = toMutableList().apply { add(to, removeAt(from)) }

@Composable
private fun MoveButtons(index: Int, last: Int, name: String, move: (Int) -> Unit) {
    if (index > 0) Tool(R.drawable.ms_arrow_upward, stringResource(R.string.folder_up, name)) { move(index - 1) }
    if (index < last) Tool(R.drawable.ms_arrow_downward, stringResource(R.string.folder_down, name)) { move(index + 1) }
}

@Composable
private fun FieldEditor(schema: ProfileSchema, edit: FieldChange.Write, update: (FieldSpec) -> Unit, delete: (CustomField) -> Unit) {
    val spec = edit.spec
    val issue = schema.issue(edit.original, spec.normalized())
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(spec.kind.title), style = type.titleMedium)
        if (spec.provider == null) {
            Field(spec.name, { update(spec.copy(name = it)) }, stringResource(R.string.field_label_hint), label = stringResource(R.string.field_label))
            Field(spec.hint, { update(spec.copy(hint = it)) }, stringResource(R.string.field_help_hint), label = stringResource(R.string.field_help))
            if (spec.kind == FieldKind.External) Field(spec.pattern, { update(spec.copy(pattern = it)) },
                stringResource(R.string.field_pattern_hint), label = stringResource(R.string.field_pattern))
        } else {
            Text(spec.name)
            if (spec.hint.isNotBlank()) Text(spec.hint, style = type.bodyMedium)
        }
        if (spec.kind == FieldKind.Choice) {
            spec.choices.forEachIndexed { index, choice -> key(choice.key) {
                val label = stringResource(R.string.field_option, index + 1)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Field(choice.text, { value -> update(spec.copy(choices = spec.choices.map { if (it.key == choice.key) it.copy(text = value) else it })) },
                        label, Modifier.weight(1f))
                    MoveButtons(index, spec.choices.lastIndex, choice.text.ifBlank { label }) { to -> update(spec.copy(choices = spec.choices.moved(index, to))) }
                    Tool(R.drawable.ms_close, stringResource(R.string.item_remove, index + 1)) { update(spec.copy(choices = spec.choices - choice)) }
                }
            } }
            TextButton({ update(spec.copy(choices = spec.choices + newChoice())) }) { Text(stringResource(R.string.add_option)) }
        }
        if (issue != null && !(issue == FieldIssue.Name && spec.name.isEmpty())) Text(stringResource(when (issue) {
            FieldIssue.Name -> R.string.field_name_error
            FieldIssue.Duplicate -> R.string.field_duplicate
            FieldIssue.Hint -> R.string.field_hint_error
            FieldIssue.Pattern -> R.string.field_pattern_error
            FieldIssue.Choices -> R.string.field_options_error
            FieldIssue.Summary -> R.string.field_summary_error
            FieldIssue.Unsupported -> R.string.field_unavailable
        }), color = palette.error, style = type.bodyMedium)
        HorizontalDivider(color = palette.outlineVariant)
        if (schema.level >= 244) Option(spec.required, R.string.field_required, true) { update(spec.copy(required = it)) }
        if (schema.level >= 296) Option(spec.editable, R.string.field_editable, true) { update(spec.copy(editable = it)) }
        if (schema.supportsSummary(spec.kind)) {
            val room = schema.fields.count { it.id != edit.original?.id && it.spec.summary } < 2
            Option(spec.summary, R.string.field_summary, room || spec.summary) { update(spec.copy(summary = it)) }
            if (!room && !spec.summary) Text(stringResource(R.string.field_summary_error), style = type.bodySmall, color = palette.onSurfaceVariant)
        }
        if (schema.supportsMatching(spec.kind)) Option(spec.matching, R.string.field_matching, true) { update(spec.copy(matching = it)) }
        edit.original?.let { field -> TextButton({ delete(field) }) { Text(stringResource(R.string.field_delete), color = palette.error) } }
    }
}

@Composable
private fun FieldReview(organization: String, schema: ProfileSchema, change: FieldChange, back: () -> Unit, save: () -> Unit) {
    val deleting = change is FieldChange.Delete
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        title = { Text(stringResource(if (deleting) R.string.field_delete else R.string.review_changes), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            when (change) {
                is FieldChange.Delete -> Text(stringResource(R.string.field_delete_warning, change.field.spec.name), color = palette.error)
                is FieldChange.Reorder -> {
                    val names = schema.fields.associate { it.id to it.spec.name }
                    change.ids.forEachIndexed { index, id -> Text("${index + 1}. ${names.getValue(id)}") }
                }
                is FieldChange.Write -> with(change.spec) {
                    Text("$name · ${stringResource(kind.title)}", style = type.titleMedium)
                    val old = change.original?.spec
                    if (old != null && name != old.name) Text(stringResource(R.string.field_was, old.name))
                    if (hint.isNotEmpty()) Text(hint) else if (!old?.hint.isNullOrEmpty()) Text(stringResource(R.string.field_clear_help))
                    if (pattern.isNotEmpty()) Text(pattern) else if (!old?.pattern.isNullOrEmpty()) Text(stringResource(R.string.field_clear_pattern))
                    val previous = old?.choices.orEmpty().associate { it.key to it.text }
                    choices.forEachIndexed { index, option ->
                        val before = previous[option.key]
                        Text("${index + 1}. " + if (before == null || before == option.text) option.text else "$before → ${option.text}")
                    }
                    if (change.removed.isNotEmpty()) Text(stringResource(R.string.field_remove_warning, change.removed.joinToString { it.text }), color = palette.error)
                    HorizontalDivider(color = palette.outlineVariant)
                    if (schema.level >= 244) Text(stringResource(if (required) R.string.field_required else R.string.field_optional))
                    if (schema.level >= 296) Text(stringResource(if (editable) R.string.field_editable else R.string.field_admin_only))
                    if (schema.supportsSummary(kind)) Text(stringResource(if (summary) R.string.field_summary else R.string.field_no_summary))
                    if (schema.supportsMatching(kind)) Text(stringResource(if (matching) R.string.field_matching else R.string.field_no_matching))
                }
            }
        } }, confirmButton = { TextButton(save) { Text(stringResource(if (deleting) R.string.delete else R.string.save),
            color = if (deleting) palette.error else palette.primary) } },
        dismissButton = { TextButton(back) { Text(stringResource(if (deleting) R.string.cancel else R.string.back)) } })
}
