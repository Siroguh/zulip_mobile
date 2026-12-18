package chat.rill.android.workspace

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun EditProfileDialog(editor: ProfileEditor, busy: Boolean, problem: Problem?, profiles: Profiles) {
    var picker by remember { mutableStateOf<Long?>(null) }
    val selected = editor.fields.find { it.id == picker }
    if (selected != null) {
        PeoplePicker(selected, editor.directory, profiles::change) { picker = null }
        return
    }
    AlertDialog(onDismissRequest = profiles::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.edit_profile), style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            problem?.let { ProblemText(it) }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                for (field in editor.fields) key(field.id) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val label = if (field.required) stringResource(R.string.required_profile_field, field.name) else field.name
                        when (field.kind) {
                            FieldKind.Choice -> {
                                Text(label, style = type.titleSmall)
                                var expanded by remember { mutableStateOf(false) }
                                Box {
                                    ActionButton(field.display.ifEmpty { stringResource(R.string.select_option) }, !busy, true) { expanded = true }
                                    DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
                                        for ((value, name) in field.options) DropdownMenuItem(text = { Text(name) }, onClick = {
                                            profiles.change(field.copy(value = value))
                                            expanded = false
                                        })
                                    }
                                }
                            }
                            FieldKind.Date -> {
                                Text(label, style = type.titleSmall)
                                val context = LocalContext.current
                                val date = runCatching { LocalDate.parse(field.value) }.getOrNull()
                                val title = date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
                                    ?: stringResource(R.string.select_date)
                                ActionButton(title, !busy, true) {
                                    val initial = date ?: LocalDate.now()
                                    DatePickerDialog(context, { _, year, month, day ->
                                        profiles.change(field.copy(value = LocalDate.of(year, month + 1, day).toString()))
                                    }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
                                }
                            }
                            FieldKind.People -> {
                                Text(label, style = type.titleSmall)
                                ActionButton(field.display.ifEmpty { stringResource(R.string.select_people) }, !busy, true) { picker = field.id }
                            }
                            else -> Field(field.value, { profiles.change(field.copy(value = it)) }, field.hint,
                                label = label, enabled = !busy, maxLines = if (field.kind == FieldKind.Paragraph) 6 else 1,
                                keyboard = if (field.kind == FieldKind.Link) KeyboardOptions(keyboardType = KeyboardType.Uri) else KeyboardOptions.Default)
                        }
                        if (field.kind in listOf(FieldKind.People, FieldKind.Choice, FieldKind.Date)) {
                            if (field.hint.isNotBlank()) Text(field.hint, style = type.bodySmall, color = palette.onSurfaceVariant)
                            if (!field.required && !field.empty) TextButton({
                                profiles.change(field.copy(value = "", people = emptyList()))
                            }, enabled = !busy) { Text(stringResource(R.string.clear_field, field.name)) }
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(profiles::save, enabled = !busy && editor.valid) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(profiles::back, enabled = !editor.saving) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun PeoplePicker(field: ProfileField, directory: List<Person>, change: (ProfileField) -> Unit, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val people = remember(directory, field.id) { (field.people + directory).distinctBy { it.id } }
    val visible = remember(people, query) { people.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(field.name, style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(query, { query = it }, stringResource(R.string.filter_people))
            if (visible.isEmpty()) Text(stringResource(R.string.no_matches), color = palette.onSurfaceVariant)
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(visible, key = Person::id) { person ->
                    val selected = field.people.any { it.id == person.id }
                    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) {
                        val people = if (selected) field.people.filterNot { it.id == person.id } else field.people + person
                        change(field.copy(people = people))
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Checkbox(selected, null)
                        Text(person.name)
                    }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.done)) } })
}
