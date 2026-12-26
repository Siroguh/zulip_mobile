package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val WidgetKind.createLabel get() = if (this == WidgetKind.Poll) R.string.create_poll else R.string.create_tasks

@Composable
internal fun WidgetComposer(kind: WidgetKind, close: () -> Unit, insert: (String) -> Unit) {
    var title by remember { mutableStateOf("") }
    val rows = remember { mutableStateListOf(mutableStateOf(DraftItem()), mutableStateOf(DraftItem())) }
    val draft = WidgetDraft(kind, title, rows.map { it.value })
    val scroll = rememberScrollState()
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(scroll.maxValue) {
        if (adding) { adding = false; scroll.animateScrollTo(scroll.maxValue) }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(kind.createLabel), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(title, { title = it }, stringResource(kind.titleLabel), textStyle = messageType.bodyLarge)
            rows.forEachIndexed { index, row -> key(row) {
                var item by row
                HorizontalDivider(color = palette.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(kind.itemLabel) + " ${index + 1}", Modifier.weight(1f), style = type.labelLarge)
                    if (index > 0) Tool(R.drawable.ms_arrow_upward, stringResource(R.string.item_up, index + 1)) {
                        rows.add(index - 1, rows.removeAt(index))
                    }
                    if (index < rows.lastIndex) Tool(R.drawable.ms_arrow_downward, stringResource(R.string.item_down, index + 1)) {
                        rows.add(index + 1, rows.removeAt(index))
                    }
                    Tool(R.drawable.ms_close, stringResource(R.string.item_remove, index + 1)) { rows.removeAt(index) }
                }
                Field(item.label, { item = item.copy(label = it) }, stringResource(kind.itemLabel) + " ${index + 1}",
                    textStyle = messageType.bodyLarge)
                if (kind == WidgetKind.Tasks) {
                    Field(item.description, { item = item.copy(description = it) }, stringResource(R.string.task_description),
                        textStyle = messageType.bodyLarge)
                    if (": " in item.label.trim()) Text(stringResource(R.string.task_separator), color = palette.error)
                }
            } }
            if (draft.duplicate) Text(stringResource(R.string.duplicate_item), color = palette.error)
            TextButton({ adding = true; rows.add(mutableStateOf(DraftItem())) }, enabled = rows.size < 1001) {
                Text(stringResource(kind.addLabel))
            }
        } }, confirmButton = { TextButton({ insert(draft.markdown()) }, enabled = draft.valid) { Text(stringResource(R.string.insert)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
