package chat.zurill.android.workspace

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.time.*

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
private fun DeliveryEditor(item: Delivery, busy: Boolean, store: WorkspaceStore, workspace: Workspace, now: ZonedDateTime,
                           canChoose: Boolean, edit: (Delivery) -> Unit) {
    val context = LocalContext.current
    val instant = Instant.ofEpochSecond(item.at).atZone(now.zone)
    val clock = LocalClock.current
    var adjusted by remember(item.id, item.target) { mutableStateOf(false) }
    val composer = store.schedule.composer
    fun changeTime(at: Long) {
        val latest = store.schedule.state.value?.editing ?: return
        if (store.schedule.composer === composer && latest.id == item.id && latest.target == item.target)
            edit(latest.copy(at = at))
    }
    fun custom(local: LocalDateTime) {
        val selected = ZonedDateTime.ofLocal(local, instant.zone, instant.offset)
        adjusted = selected.toLocalDateTime() != local
        changeTime(selected.toEpochSecond())
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val chat = (item.target as? DeliveryTarget.Message)?.chat
        if (chat != null && item.id != null) {
            Text(stringResource(R.string.draft_to, scheduledAudience(chat)), style = type.titleSmall)
        } else Text(item.label(), style = type.titleSmall, color = palette.onSurface)
        val reminder = item.target is DeliveryTarget.Reminder
        val features = LocalSavedFeatures.current
        if (features.canChangeDestination(item)) {
            TextButton(store.schedule::chooseDestination, Modifier.heightIn(min = 48.dp), enabled = !busy && workspace.mutesLoaded && canChoose) {
                Text(stringResource(R.string.change_destination))
            }
        }
        if (!features.editable(item)) {
            Text(stringResource(R.string.saved_edit_unavailable), style = type.bodySmall, color = palette.error)
            MarkdownReview(item.content, item.rendered, widgets = !reminder, images = !reminder, sourceToggle = true, destination = chat)
            if (features.reminders) TextButton({ edit(item.copy(content = "")) }, enabled = !busy) { Text(stringResource(R.string.remove_note)) }
            return@Column
        }
        if (!reminder || features.notes) {
            if (!busy) (item.target as? DeliveryTarget.Message)?.let { AudienceNotice(store, workspace, it.chat, item.content) }
            if (reminder) Field(item.content, { edit(item.copy(content = it)) }, stringResource(R.string.reminder_note),
                maxLines = 6, enabled = !busy, textStyle = messageType.bodyLarge)
            else composer?.let { SavedMessageInput(store, it, busy) }
            if (!reminder) MessageCounter(item.content.messageLength(), features.messageLimit)
            else features.noteLimit?.let { limit ->
                val count = item.content.codePointCount(0, item.content.length)
                Text("$count / $limit", style = type.labelSmall, color = if (count > limit) palette.error else palette.onSurfaceVariant)
            }
        }
        DraftPreview(item.content, widgets = !reminder, images = !reminder, destination = chat)
        if (reminder && !features.available(item.kind)) Text(stringResource(R.string.reminder_create_only), style = type.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                DatePickerDialog(context, { _, year, month, day ->
                    val date = LocalDate.of(year, month + 1, day)
                    custom(date.atTime(instant.toLocalTime()))
                }, instant.year, instant.monthValue - 1, instant.dayOfMonth).show()
            }, Modifier.heightIn(min = 48.dp), shape = control, enabled = !busy) {
                Text(clock.day(instant.toLocalDate()), style = type.labelMedium)
            }
            OutlinedButton({
                TimePickerDialog(context, { _, hour, minute ->
                    custom(instant.toLocalDate().atTime(hour, minute))
                }, instant.hour, instant.minute, clock.use24).show()
            }, Modifier.heightIn(min = 48.dp), shape = control, enabled = !busy) {
                Text(clock.time.format(instant), style = type.labelMedium)
            }
        }
        Text("${instant.zone.id} · UTC${instant.offset.id.removeSuffix("Z")}", style = type.labelSmall)
        val warning = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        if (adjusted) Text(stringResource(R.string.schedule_clock_change, clock.global(instant)), warning, style = type.bodySmall, color = palette.error)
        if (item.at <= now.toEpochSecond()) Text(stringResource(R.string.future_time), warning, style = type.bodySmall, color = palette.error)
        val suggestions = remember(now) { scheduleSuggestions(now) }
        Column(Modifier.selectableGroup()) {
            for ((preset, time) in suggestions) key(time) {
                val label = stringResource(when (preset) {
                    SchedulePreset.ThisMorning -> R.string.schedule_this_morning
                    SchedulePreset.ThisAfternoon -> R.string.schedule_this_afternoon
                    SchedulePreset.TomorrowMorning -> R.string.schedule_tomorrow_morning
                    SchedulePreset.TomorrowAfternoon -> R.string.schedule_tomorrow_afternoon
                    SchedulePreset.MondayMorning -> R.string.schedule_monday_morning
                })
                RuleChoice("$label\n${clock.global(time)}", item.at == time.toEpochSecond(), !busy) {
                    adjusted = false
                    changeTime(time.toEpochSecond())
                }
            }
        }
    }
}

@Composable
internal fun ScheduleDialog(store: WorkspaceStore, workspace: Workspace) {
    val schedule = store.schedule
    val current by schedule.state.collectAsStateWithLifecycle()
    val state = current ?: return
    val features = LocalSavedFeatures.current
    val editing = state.editing
    val now = if (editing == null) ZonedDateTime.now() else currentMinute().atZone(ZoneId.systemDefault())
    val chat = (editing?.target as? DeliveryTarget.Message)?.chat
    val issue = workspace.topicIssue(chat)
    val posting = workspace.postingIssue(chat)
    val moved = chat?.key in workspace.topicMoves
    val disconnected by store.disconnected.collectAsStateWithLifecycle()
    val unavailable = state.changingDestination && (disconnected || editing == null || !features.canChangeDestination(editing) ||
        chat == null || !workspace.acceptsScheduledDestination(chat))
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
                DeliveryReview(reclaim)
            } },
            confirmButton = { TextButton({ reclaiming = null; schedule.sendNow(reclaim) }) { Text(stringResource(R.string.unschedule_open)) } },
            dismissButton = { TextButton({ reclaiming = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.cancel_delivery), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${selected.label()}\n${timeLabel(selected.at, true)}")
                DeliveryReview(selected)
            } },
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
    val pins = if (editing == null && confirmed == null && !state.busy && !state.reclaiming) {
        val view = if (state.kind == ScheduleKind.Messages) BuiltInView.Scheduled else BuiltInView.Reminders
        LocalViewPins.current?.forList(view, {
            deleting == null && reclaiming == null && schedule.state.value?.let {
                it.kind == state.kind && it.editing == null && it.confirmed == null && !it.busy && !it.reclaiming
            } == true
        }, schedule::close)
    } else null
    AlertDialog(onDismissRequest = schedule::back, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(title), Modifier.weight(1f), style = type.titleLarge)
            if (pins != null) ListPinButton(pins, store, workspace)
            if (editing == null && confirmed == null && !state.busy && state.problem == null)
                Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), schedule::refresh)
        } },
        text = { Column(if (confirmed != null) Modifier.verticalScroll(rememberScrollState()) else Modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (pins != null) {
                ViewPinProblem(pins)
                ViewPinShortcuts(pins)
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.noteIgnored) Text(stringResource(R.string.note_ignored), style = type.bodyMedium, color = palette.error)
            state.notice?.let { notice ->
                Text(stringResource(when (notice) {
                    ScheduleNotice.Changed -> R.string.schedule_changed
                    ScheduleNotice.Blocked -> R.string.schedule_blocked
                    ScheduleNotice.Unconfirmed -> R.string.schedule_unconfirmed
                    ScheduleNotice.Parked -> R.string.schedule_parked
                }), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium, color = palette.error)
            }
            val warning = when {
                state.conflict == ScheduleConflict.Changed -> R.string.schedule_destination_changed
                state.conflict == ScheduleConflict.Unconfirmed -> R.string.schedule_destination_unconfirmed
                unavailable || state.problem == Problem.QuoteUnavailable -> R.string.schedule_destination_unavailable
                else -> null
            }
            if (warning != null) Text(stringResource(warning), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = type.bodyMedium, color = palette.error)
            else if (state.unavailable == null) state.problem?.let { ProblemText(it) }
            if (issue != null) Text(issue.label(workspace.topicRules), color = palette.error, style = type.bodySmall)
            (posting ?: state.posting)?.let { PostingNotice(it) }
            if (moved) Text(stringResource(R.string.moved_schedule), color = palette.error, style = type.bodySmall)
            when {
                confirmed != null -> {
                    Text("${confirmed.label()}\n${LocalClock.current.exact(confirmed.at)}")
                    if (confirmed.kind == ScheduleKind.Messages) {
                        ActionButton(stringResource(R.string.undo_schedule), enabled = !state.busy, secondary = true) {
                            schedule.undo(confirmed)
                        }
                    }
                }
                editing != null -> DeliveryEditor(editing, state.busy, store, workspace, now,
                    canChoose = state.conflict == null && !disconnected, edit = schedule::edit)
                else -> Deliveries(state, schedule::refresh, schedule::edit, schedule::original, { reclaiming = it }) { deleting = it }
            }
        } }, confirmButton = {
            when {
                editing != null -> TextButton(schedule::save, enabled = state.conflict == null && !unavailable &&
                    features.canSchedule(editing) && issue == null && posting == null && !moved && !state.busy && editing.at > now.toEpochSecond() &&
                    (editing.kind == ScheduleKind.Reminders || editing.content.isNotBlank())) {
                    Text(stringResource(if (editing.id == null) R.string.schedule else R.string.save))
                }
                confirmed != null && features.available(state.kind) -> TextButton({ schedule.open(state.kind) }, enabled = !state.busy) {
                    Text(stringResource(state.kind.label))
                }
                state.problem != null && state.unavailable == null -> TextButton(schedule::refresh) { Text(stringResource(R.string.refresh)) }
                else -> Unit
            }
        }, dismissButton = { TextButton(schedule::back, enabled = !state.reclaiming && (editing == null || !state.busy)) {
            Text(stringResource(if (editing == null) R.string.close else R.string.cancel))
        } })
}

@Composable
private fun DeliveryReview(item: Delivery, compact: Boolean = false) {
    // A rendered reminder can include a quote whose author and visibility are unknown.
    val chat = (item.target as? DeliveryTarget.Message)?.chat
    if (compact) MarkdownSummary(item.content, item.rendered, widgets = chat != null, images = chat != null, destination = chat)
    else MarkdownReview(item.content, item.rendered, widgets = chat != null, images = chat != null, destination = chat)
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
                Box(Modifier.padding(vertical = 10.dp)) {
                    DeliveryReview(item, compact = true)
                }
                if (item.kind == ScheduleKind.Messages) {
                    TextButton({ sendNow(item) }, enabled = !state.busy) { Text(stringResource(R.string.send_now)) }
                } else {
                    if (state.unavailable == item.id) {
                        Text(stringResource(R.string.original_unavailable), style = type.bodyMedium, color = palette.error)
                        state.problem?.let { ProblemText(it) }
                    }
                    TextButton({ original(item) }, enabled = !state.busy) { Text(stringResource(R.string.open_original)) }
                }
            }
            HorizontalDivider(color = palette.outlineVariant)
        }
    }
}
