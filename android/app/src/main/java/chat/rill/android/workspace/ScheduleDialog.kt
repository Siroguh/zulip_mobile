package chat.rill.android.workspace

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal val ScheduleKind.label get() = when (this) {
    ScheduleKind.Messages -> R.string.scheduled_messages
    ScheduleKind.Reminders -> R.string.reminders
}

@Composable
private fun Delivery.label() = when (val to = target) {
    is DeliveryTarget.Message -> destinationLabel(to.chat)
    is DeliveryTarget.Reminder -> stringResource(R.string.reminder_for, to.messageId)
}

@Composable
private fun DeliveryEditor(item: Delivery, busy: Boolean, store: WorkspaceStore, workspace: Workspace, edit: (Delivery) -> Unit) {
    val context = LocalContext.current
    val instant = Instant.ofEpochSecond(item.at).atZone(ZoneId.systemDefault())
    val clock = LocalClock.current
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(item.label(), style = type.titleSmall, color = palette.onSurface)
        val reminder = item.target is DeliveryTarget.Reminder
        val features = LocalSavedFeatures.current
        if (!features.editable(item)) {
            Text(stringResource(R.string.saved_edit_unavailable), style = type.bodySmall, color = palette.error)
            SelectionContainer { Text(item.content) }
            if (features.reminders) TextButton({ edit(item.copy(content = "")) }, enabled = !busy) { Text(stringResource(R.string.remove_note)) }
            return@Column
        }
        if (!reminder || features.notes) {
            if (!busy) (item.target as? DeliveryTarget.Message)?.let { AudienceNotice(store, workspace, it.chat, item.content) }
            Field(item.content, { edit(item.copy(content = it)) }, stringResource(if (reminder) R.string.reminder_note else R.string.message),
                maxLines = 6, enabled = !busy)
            if (!reminder) MessageCounter(item.content.messageLength(), features.messageLimit)
            else features.noteLimit?.let { limit ->
                val count = item.content.codePointCount(0, item.content.length)
                Text("$count / $limit", style = type.labelSmall, color = if (count > limit) palette.error else palette.onSurfaceVariant)
            }
        }
        if (reminder && !features.available(item.kind)) Text(stringResource(R.string.reminder_create_only), style = type.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                DatePickerDialog(context, { _, year, month, day ->
                    val date = LocalDate.of(year, month + 1, day)
                    edit(item.copy(at = date.atTime(instant.toLocalTime()).atZone(instant.zone).toEpochSecond()))
                }, instant.year, instant.monthValue - 1, instant.dayOfMonth).show()
            }, shape = control, enabled = !busy) {
                Text(instant.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)), style = type.labelMedium)
            }
            OutlinedButton({
                TimePickerDialog(context, { _, hour, minute ->
                    edit(item.copy(at = instant.with(LocalTime.of(hour, minute)).toEpochSecond()))
                }, instant.hour, instant.minute, clock.use24).show()
            }, shape = control, enabled = !busy) {
                Text(clock.time.format(instant), style = type.labelMedium)
            }
        }
        Text(instant.zone.id, style = type.labelSmall)
        if (item.at <= Instant.now().epochSecond) Text(stringResource(R.string.future_time), style = type.bodySmall, color = palette.error)
    }
}

@Composable
internal fun ScheduleDialog(store: WorkspaceStore, workspace: Workspace) {
    val schedule = store.schedule
    val current by schedule.state.collectAsStateWithLifecycle()
    val state = current ?: return
    val features = LocalSavedFeatures.current
    val editing = state.editing
    val chat = (editing?.target as? DeliveryTarget.Message)?.chat
    val issue = workspace.topicIssue(chat)
    val posting = workspace.postingIssue(chat)
    val moved = chat?.key in workspace.topicMoves
    val confirmed = state.confirmed
    var deleting by remember(state.kind, state.items, state.busy) { mutableStateOf<Delivery?>(null) }
    var reclaiming by remember(state.kind, state.items, state.busy) { mutableStateOf<Delivery?>(null) }
    val reclaim = reclaiming
    if (reclaim != null) {
        AlertDialog(onDismissRequest = { reclaiming = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.unschedule_compose), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${reclaim.label()}\n${timeLabel(reclaim.at, true)}", style = type.titleSmall)
                Text(stringResource(R.string.unschedule_review))
                Text(reclaim.content, style = type.bodyMedium, color = palette.onSurfaceVariant)
            } },
            confirmButton = { TextButton({ reclaiming = null; schedule.sendNow(reclaim) }) { Text(stringResource(R.string.unschedule_open)) } },
            dismissButton = { TextButton({ reclaiming = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.cancel_delivery), style = type.titleLarge) },
            text = { Text("${selected.label()}\n${timeLabel(selected.at, true)}\n\n${selected.summary}", maxLines = 7) },
            confirmButton = { TextButton({ deleting = null; schedule.remove(selected) }) { Text(stringResource(R.string.unschedule), color = palette.error) } },
            dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.keep)) } })
        return
    }
    val title = when {
        confirmed != null -> R.string.scheduled
        editing == null -> state.kind.label
        editing.id != null -> R.string.edit_scheduled
        state.kind == ScheduleKind.Messages -> R.string.send_later
        else -> R.string.remind_me
    }
    AlertDialog(onDismissRequest = schedule::back, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(title), Modifier.weight(1f), style = type.titleLarge)
            if (editing == null && confirmed == null && !state.busy && state.problem == null)
                Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), schedule::refresh)
        } },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.noteIgnored) Text(stringResource(R.string.note_ignored), style = type.bodyMedium, color = palette.error)
            state.notice?.let { notice ->
                Text(stringResource(when (notice) {
                    ScheduleNotice.Changed -> R.string.schedule_changed
                    ScheduleNotice.Blocked -> R.string.schedule_blocked
                    ScheduleNotice.Unconfirmed -> R.string.schedule_unconfirmed
                    ScheduleNotice.Parked -> R.string.schedule_parked
                }), style = type.bodyMedium, color = palette.error)
            }
            if (state.unavailable == null) state.problem?.let { ProblemText(it) }
            if (issue != null) Text(issue.label(workspace.topicRules), color = palette.error, style = type.bodySmall)
            (posting ?: state.posting)?.let { PostingNotice(it) }
            if (moved) Text(stringResource(R.string.moved_schedule), color = palette.error, style = type.bodySmall)
            when {
                confirmed != null -> Text("${confirmed.label()}\n${timeLabel(confirmed.at, true)}")
                editing != null -> DeliveryEditor(editing, state.busy, store, workspace, schedule::edit)
                else -> Deliveries(state, schedule::refresh, schedule::edit, schedule::original, { reclaiming = it }) { deleting = it }
            }
        } }, confirmButton = {
            when {
                editing != null -> TextButton(schedule::save, enabled = features.canSchedule(editing) && issue == null && posting == null && !moved && !state.busy && editing.at > Instant.now().epochSecond &&
                    (editing.kind == ScheduleKind.Reminders || editing.content.isNotBlank())) {
                    Text(stringResource(if (editing.id == null) R.string.schedule else R.string.save))
                }
                confirmed != null && features.available(state.kind) -> TextButton({ schedule.open(state.kind) }) { Text(stringResource(state.kind.label)) }
                state.problem != null && state.unavailable == null -> TextButton(schedule::refresh) { Text(stringResource(R.string.refresh)) }
                else -> Unit
            }
        }, dismissButton = { TextButton(schedule::back, enabled = !state.reclaiming && (editing == null || !state.busy)) {
            Text(stringResource(if (editing == null) R.string.close else R.string.cancel))
        } })
}

@Composable
private fun Deliveries(state: ScheduleState, refresh: () -> Unit, edit: (Delivery) -> Unit, original: (Delivery) -> Unit,
                       sendNow: (Delivery) -> Unit, remove: (Delivery) -> Unit) {
    val list = rememberLazyListState()
    val focus = state.focus
    val index = state.items.indexOfFirst { it.id == focus }
    LaunchedEffect(focus, index >= 0) { if (index >= 0) list.scrollToItem(index) }
    RefreshList(Modifier.fillMaxWidth().heightIn(max = 440.dp), list, state.busy, refresh) {
        if (!state.busy && state.items.isEmpty() && state.problem == null) item { Text(stringResource(R.string.empty)) }
        items(state.items, key = { requireNotNull(it.id) }) { item ->
            val highlight = if (item.id == focus) Modifier.background(palette.surfaceContainerHigh, control).padding(start = 8.dp) else Modifier
            Column(highlight.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.label(), style = type.titleSmall, color = palette.onSurface)
                        Text(timeLabel(item.at, true), style = type.labelSmall)
                    }
                    if (item.kind == ScheduleKind.Messages) Tool(R.drawable.ms_edit_square, stringResource(R.string.edit)) { edit(item) }
                    Tool(R.drawable.ms_close, stringResource(R.string.unschedule)) { if (!state.busy) remove(item) }
                }
                if (item.failed) Text(stringResource(R.string.failed_delivery), style = type.labelMedium, color = palette.error)
                var source by remember(item) { mutableStateOf(false) }
                val body = if (source) item.content else item.summary
                if (body.isNotBlank()) SelectionContainer { Text(body, Modifier.padding(vertical = 10.dp), style = type.bodyMedium) }
                if (item.kind == ScheduleKind.Messages) {
                    TextButton({ sendNow(item) }, enabled = !state.busy) { Text(stringResource(R.string.send_now)) }
                } else {
                    if (state.unavailable == item.id) {
                        Text(stringResource(R.string.original_unavailable), style = type.bodyMedium, color = palette.error)
                        state.problem?.let { ProblemText(it) }
                    }
                    FlowRow {
                        TextButton({ original(item) }, enabled = !state.busy) { Text(stringResource(R.string.open_original)) }
                        if (item.rendered != null && item.content != item.summary) TextButton({ source = !source }) {
                            Text(stringResource(if (source) R.string.hide_source else R.string.source))
                        }
                    }
                }
            }
            HorizontalDivider(color = palette.outlineVariant)
        }
    }
}
