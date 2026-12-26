package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val WidgetKind.addLabel get() = if (this == WidgetKind.Poll) R.string.add_option else R.string.add_task
internal val WidgetKind.titleLabel get() = if (this == WidgetKind.Poll) R.string.poll_question else R.string.task_list_title
internal val WidgetKind.itemLabel get() = if (this == WidgetKind.Poll) R.string.poll_option else R.string.task_name
private val WidgetKind.editLabel get() = if (this == WidgetKind.Poll) R.string.edit_question else R.string.edit_task_title

internal val MessageWidget.voteScale get() = items.maxOfOrNull { it.votes }?.coerceAtLeast(1) ?: 1
internal val MessageWidget.completed get() = items.count { it.completed }

@Composable
internal fun MessageWidget.summaryRuns(): List<Run> {
    val label = stringResource(if (poll) R.string.poll else R.string.task_list)
    return remember(this, label) {
        listOf(Run("$label: ", bold = true), Run((listOf(title) + items.map { it.label }).filter { it.isNotBlank() }.joinToString(" · ")))
    }
}

@Composable
private fun ResultBar(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(4.dp).background(palette.surfaceContainerHigh, control)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(palette.secondary, control))
    }
}

@Composable
internal fun WidgetCard(widget: MessageWidget, message: Message? = null, me: Person? = null,
                        busy: Boolean = false, dispatch: (Action) -> Unit = {}) {
    val interactive = me != null && message != null
    Column(Modifier.fillMaxWidth().background(palette.surface, control).border(1.dp, palette.outlineVariant, control)
        .padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (widget.poll) R.string.poll else R.string.task_list), Modifier.weight(1f).padding(vertical = 8.dp),
                style = type.labelMedium, color = palette.onSurfaceVariant)
            if (message != null && message.sender.id == me?.id) TextButton({
                dispatch(Action.Inspect(message.id, Detail.RenameWidget))
            }, enabled = !busy) { Text(stringResource(widget.kind.editLabel), style = type.labelMedium) }
            ShareWidget(widget)
        }
        if (widget.title.isNotBlank()) Text(widget.title, Modifier.padding(bottom = 10.dp), style = messageType.titleMedium)
        val scale = widget.voteScale
        if (!widget.poll && widget.items.isNotEmpty()) {
            Text(stringResource(R.string.tasks_completed, widget.completed, widget.items.size),
                Modifier.padding(bottom = 8.dp), style = type.labelMedium, color = palette.onSurfaceVariant)
            ResultBar(widget.completed.toFloat() / widget.items.size)
        }
        for (item in widget.items) {
            if (!widget.poll && item != widget.items.first()) HorizontalDivider(color = palette.outlineVariant)
            val checked = if (widget.poll) me?.id in item.voters else item.completed
            Row(verticalAlignment = Alignment.CenterVertically) {
                val toggle = if (message == null || me == null) Modifier else Modifier.toggleable(checked, !busy, Role.Checkbox) {
                    dispatch(Action.ChangeMessage(message.id, MessageChange.Interact(widget.toggle(item, me.id))))
                }
                Row(Modifier.weight(1f).heightIn(min = 48.dp).then(toggle).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!widget.poll || interactive) Checkbox(checked, onCheckedChange = null, enabled = !busy)
                    Column {
                        Text(item.label, style = messageType.bodyLarge, textDecoration = if (item.completed) TextDecoration.LineThrough else null)
                        if (item.description.isNotBlank()) Text(item.description, style = messageType.bodyMedium, color = palette.onSurfaceVariant)
                    }
                }
                if (widget.poll && message != null) TextButton({ dispatch(Action.Inspect(message.id, Detail.Voters, item.key)) },
                    enabled = !busy && item.voters.isNotEmpty()) {
                    Text(stringResource(if (item.votes == 1) R.string.one_vote else R.string.votes, item.votes))
                } else if (widget.poll && item.votes > 0) {
                    Text(stringResource(if (item.votes == 1) R.string.one_vote else R.string.votes, item.votes), style = type.labelMedium)
                }
            }
            if (widget.poll) {
                ResultBar(item.votes.toFloat() / scale)
                Spacer(Modifier.height(6.dp))
            }
        }
        if (interactive) {
            HorizontalDivider(color = palette.outlineVariant)
            TextButton({ dispatch(Action.Inspect(requireNotNull(message).id, Detail.AddItem)) },
                enabled = !busy && widget.nextIndex(requireNotNull(me).id) != null) {
                Text(stringResource(widget.kind.addLabel))
            }
        }
    }
}

@Composable
internal fun WidgetEditor(view: Inspection, widget: MessageWidget?, me: Person, state: Workspace, dispatch: (Action) -> Unit) {
    val original = (view.info as? MessageInfo.Widget)?.original ?: return
    val kind = original.kind
    val rename = view.detail == Detail.RenameWidget
    var value by remember(view) { mutableStateOf(if (rename) original.title else "") }
    var description by remember(view) { mutableStateOf("") }
    val name = value.trim()
    val conflict = widget == null || widget.kind != kind || (rename && widget.title != original.title)
    val duplicate = !rename && widget?.items?.any { it.label == name } == true
    val index = widget?.nextIndex(me.id)
    val busy = state.changing != null || view.id in state.updating
    val valid = !busy && !duplicate && !conflict && name.isNotEmpty() && if (rename) name != original.title else index != null
    fun close() { if (!busy) dispatch(Action.CloseInspection) }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(if (rename) kind.editLabel else kind.addLabel), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(value, { value = it }, stringResource(if (rename) kind.titleLabel else kind.itemLabel),
                enabled = !busy, textStyle = messageType.bodyLarge)
            if (!rename && !original.poll) Field(description, { description = it }, stringResource(R.string.task_description),
                enabled = !busy, textStyle = messageType.bodyLarge)
            if (duplicate) Text(stringResource(R.string.duplicate_item), color = palette.error)
            if (conflict) Text(stringResource(R.string.widget_changed), color = palette.error)
            state.problem?.let { ProblemText(it) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        } }, confirmButton = { TextButton({
            val action = if (rename) WidgetAction.Rename(kind, name)
                else WidgetAction.Add(kind, requireNotNull(index), name, description.trim())
            dispatch(Action.ChangeMessage(view.id, MessageChange.Interact(action)))
        }, enabled = valid) { Text(stringResource(if (rename) R.string.save else kind.addLabel)) } },
        dismissButton = { TextButton(::close, enabled = !busy) { Text(stringResource(R.string.cancel)) } })
}
