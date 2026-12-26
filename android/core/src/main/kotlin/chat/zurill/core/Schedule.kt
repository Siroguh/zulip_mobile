package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

enum class ScheduleKind { Messages, Reminders }

enum class SchedulePreset { ThisMorning, ThisAfternoon, TomorrowMorning, TomorrowAfternoon, MondayMorning }

/** Match Zulip's suggested times and five-minute margin. Custom deliveries can be sooner. */
fun scheduleSuggestions(now: ZonedDateTime): Map<SchedulePreset, ZonedDateTime> = buildMap {
    val today = now.toLocalDate()
    val tomorrow = today.plusDays(1)
    val cutoff = now.plusMinutes(5)
    fun suggest(preset: SchedulePreset, date: LocalDate, hour: Int) {
        val local = date.atTime(hour, 0)
        // Never silently move a preset into another hour or day across a clock change.
        val offset = now.zone.rules.getValidOffsets(local).singleOrNull() ?: return
        val time = ZonedDateTime.ofStrict(local, offset, now.zone)
        if (time.isAfter(cutoff)) put(preset, time)
    }
    suggest(SchedulePreset.ThisMorning, today, 9)
    suggest(SchedulePreset.ThisAfternoon, today, 16)
    suggest(SchedulePreset.TomorrowMorning, tomorrow, 9)
    suggest(SchedulePreset.TomorrowAfternoon, tomorrow, 16)
    if (today.dayOfWeek == DayOfWeek.FRIDAY || today.dayOfWeek == DayOfWeek.SATURDAY) {
        suggest(SchedulePreset.MondayMorning, today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)), 9)
    }
}

sealed interface DeliveryTarget {
    data class Message(val chat: Conversation) : DeliveryTarget
    data class Reminder(val messageId: Long) : DeliveryTarget
}

data class Delivery(
    val target: DeliveryTarget,
    val content: String,
    val at: Long,
    val id: Long? = null,
    val failed: Boolean = false,
    val rendered: String? = null,
) {
    val summary by lazy { rendered?.let { MessageBody(it, hidePreviews = true).preview } ?: content }
    val kind get() = when (target) {
        is DeliveryTarget.Message -> ScheduleKind.Messages
        is DeliveryTarget.Reminder -> ScheduleKind.Reminders
    }
}

/** Only metadata belongs in transcripts. A reminder body can contain a full quoted message. */
data class ReminderMark(val id: Long, val messageId: Long, val at: Long, val failed: Boolean = false)

fun Delivery.reminderMark(): ReminderMark? {
    val message = (target as? DeliveryTarget.Reminder)?.messageId ?: return null
    return ReminderMark(id ?: return null, message, at, failed)
}

data class ScheduleReceipt(val id: Long, val noteIgnored: Boolean = false)

interface ScheduleClient {
    suspend fun pending(kind: ScheduleKind): List<Delivery>
    suspend fun schedule(delivery: Delivery): ScheduleReceipt
    suspend fun changeDestination(original: Delivery, edited: Delivery): Unit = throw ChatFailure(Problem.Forbidden)
    suspend fun unschedule(kind: ScheduleKind, id: Long)
}

data class ScheduleState(
    val kind: ScheduleKind,
    val items: List<Delivery> = emptyList(),
    val editing: Delivery? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
    val confirmed: Delivery? = null,
    val noteIgnored: Boolean = false,
    val focus: Long? = null,
    val unavailable: Long? = null,
    val reclaiming: Boolean = false,
    val notice: ScheduleNotice? = null,
    val posting: PostingIssue? = null,
    val conflict: ScheduleConflict? = null,
) {
    internal val original get() = editing?.id?.let { id -> items.singleOrNull { it.id == id } }
    val changingDestination get() = original?.sameDestination((editing?.target as? DeliveryTarget.Message)?.chat) == false
}

class Schedule internal constructor(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val features: () -> SavedFeatures,
    private val broadcasts: BroadcastChecks,
    private val cache: WorkspaceCache,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val canSend: (Conversation) -> Boolean = { true },
    private val postingIssue: suspend (Conversation) -> PostingIssue? = { null },
    private val destinations: MessageQuotes? = null,
    private val openComposer: OpenSavedComposer? = null,
    private val reclaim: suspend (Delivery) -> ScheduleNotice?,
    private val navigate: (Conversation, ReminderMark) -> Unit,
    private val submitted: (Conversation, String) -> Unit,
) {
    private val mutable = MutableStateFlow<ScheduleState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private val marks = mutableMapOf<Long, ReminderMark>()
    private val byMessage = MutableStateFlow<Map<Long, List<ReminderMark>>>(emptyMap())
    val reminders = byMessage.asStateFlow()
    private var revision = 0L
    private var messageRevision = 0L
    var composer: SavedComposer? = null
        private set

    private fun bind(item: Delivery?) {
        composer?.close()
        val target = item?.target as? DeliveryTarget.Message
        composer = if (item == null || target == null) null else {
            fun current() = mutable.value?.takeUnless { it.busy }?.editing?.takeIf {
                it.id == item.id && it.target == target && features().editable(it)
            }
            openComposer?.invoke(target.chat, item.content, { current()?.content }) { text ->
                val state = mutable.value ?: return@invoke
                val delivery = current() ?: return@invoke
                mutable.value = state.copy(editing = delivery.copy(content = text, rendered = null), problem = null, posting = null)
            }
        }
    }

    private fun publish() {
        byMessage.value = marks.values.sortedWith(compareBy(ReminderMark::at, ReminderMark::id)).groupBy(ReminderMark::messageId)
    }

    internal fun apply(changes: Set<Change>) {
        val registered = Change.Registered in changes
        val update = changes.filterIsInstance<Change.Reminders>().singleOrNull()
        if (registered || update != null) {
            revision++
            if (registered) marks.clear()
            update?.updates?.forEach { (id, mark) -> if (mark == null) marks.remove(id) else marks[id] = mark }
            publish()
        }
        val open = mutable.value?.kind
        val destinationsChanged = changes.affectDestinations()
        if (destinationsChanged) cache.pending.clear()
        if (update != null) cache.pending.remove(ScheduleKind.Reminders)
        var refresh = destinationsChanged || update != null && open == ScheduleKind.Reminders
        for (change in changes) if (change is Change.Pending) {
            if (change.kind == ScheduleKind.Messages) messageRevision++
            cache.pending.remove(change.kind)
            if (change.kind == open) refresh = true
        }
        if (refresh) invalidate()
    }

    fun close() {
        request?.cancel()
        if (destinations?.state?.value?.scheduled != null) destinations.close()
        bind(null)
        stale = false
        mutable.value = null
    }

    fun open(kind: ScheduleKind, focus: Long? = null) {
        if (mutable.value?.reclaiming == true || !features().available(kind)) return
        close()
        val time = now()
        val items = cache.pending[kind]?.takeUnless { rows -> rows.any { !it.failed && it.at <= time } }
        mutable.value = ScheduleState(kind, items = items.orEmpty(), focus = focus)
        if (items == null) invalidate()
    }

    fun refresh() {
        val state = mutable.value ?: return
        if (!state.busy && state.editing == null && state.confirmed == null) invalidate()
    }

    private fun invalidate() {
        val state = mutable.value ?: return
        cache.pending.remove(state.kind)
        if (state.editing == null && state.confirmed == null && !features().available(state.kind)) return close()
        stale = true
        refreshIfReady()
    }

    private fun refreshIfReady() {
        val state = mutable.value ?: return
        if (stale && !state.busy && state.editing == null && state.confirmed == null) {
            stale = false
            run {
                val before = revision
                val queue = cache.queue
                val items = client.pending(it.kind).sortedBy(Delivery::at)
                currentCoroutineContext().ensureActive()
                if (!stale && queue != null && queue === cache.queue && features().level >= 179 && items.size <= 1_000 &&
                    items.sumOf { row -> row.content.length.toLong() + (row.rendered?.length ?: 0) } <= 1_000_000)
                    cache.pending[it.kind] = items
                if (it.kind == ScheduleKind.Reminders && before == revision) {
                    marks.clear()
                    items.mapNotNull(Delivery::reminderMark).associateByTo(marks, ReminderMark::id)
                    publish()
                }
                it.copy(items = items)
            }
        }
    }

    fun create(target: DeliveryTarget, content: String = "") {
        val delivery = Delivery(target, content, (now() / 60 + 60) * 60)
        if (!features().editable(delivery)) return
        close()
        bind(delivery)
        mutable.value = ScheduleState(delivery.kind, editing = delivery)
    }

    fun edit(item: Delivery) {
        val state = mutable.value ?: return
        val original = state.editing ?: state.items.find { it.id == item.id } ?: return
        if (original.target != item.target || original.id != item.id || item.kind != state.kind) return
        if (!features().editable(item)) return
        if (state.busy || destinations?.state?.value?.scheduled != null) return
        if (state.editing == null || state.editing.content != item.content) bind(item)
        mutable.value = state.copy(editing = item, problem = null, posting = null, notice = null)
    }

    fun chooseDestination() {
        val state = mutable.value ?: return
        val item = state.editing ?: return
        if (state.busy || composer?.inUse == true || state.conflict != null || state.original == null || cache.queue == null || !features().canChangeDestination(item)) return
        destinations?.chooseScheduled(item)
    }

    /** Confirming a picker only edits the open form. Save is a separate action. */
    fun useDestination(review: QuotePanel) {
        val picker = destinations ?: return
        val state = mutable.value ?: return
        val item = state.editing ?: return
        val chat = review.destination ?: return
        if (picker.state.value !== review || review.scheduled !== item || review.step != QuoteStep.Review || review.busy ||
            review.sameDestination || state.busy || state.conflict != null || !features().canChangeDestination(item) ||
            composer?.inUse == true || cache.queue == null || !picker.acceptsScheduled(chat)) return
        if (chat is Conversation.Direct && chat.people.any { it !in review.people }) return
        picker.close()
        val moved = item.copy(target = DeliveryTarget.Message(chat))
        bind(moved)
        mutable.value = state.copy(editing = moved, problem = null, posting = null)
    }

    fun back() {
        val state = mutable.value ?: return
        if (state.reclaiming || state.busy && state.editing != null) return
        if (destinations?.state?.value?.scheduled != null) return destinations.back()
        bind(null)
        if (state.editing?.id != null) mutable.value = state.copy(editing = null, problem = null, posting = null, conflict = null) else close()
        refreshIfReady()
    }

    fun save() = save(reviewed = false)

    private fun save(reviewed: Boolean) {
        val editor = mutable.value ?: return
        val item = editor.editing ?: return
        if (editor.busy || composer?.inUse == true || editor.conflict != null || !features().canSchedule(item) || destinations?.state?.value?.scheduled != null) return
        if (editor.changingDestination && (!features().canChangeDestination(item) || cache.queue == null)) return
        if (item.at <= now() || item.target is DeliveryTarget.Message && (item.content.isBlank() || !canSend(item.target.chat))) return
        if (!reviewed && item.target is DeliveryTarget.Message && broadcasts.review(item.target.chat, item.content,
                BroadcastAction.Schedule, current = { mutable.value?.editing === item && canSend(item.target.chat) }) { save(reviewed = true) }) return
        val version = broadcasts.permissionVersion
        val queue = cache.queue
        run { state ->
            if (item.target is DeliveryTarget.Message) {
                val chat = item.target.chat
                val issue = postingIssue(chat)
                currentCoroutineContext().ensureActive()
                if (reviewed && version != broadcasts.permissionVersion) return@run state.copy(posting = PostingIssue.Retry)
                if (issue != null || !canSend(chat) || !features().canSchedule(item)) return@run state.copy(posting = issue)
                if (item.id != null) checkEdit(state, item, chat, queue, version)?.let { return@run it }
            }
            if (item.at <= now()) return@run state // Posting checks may have outlasted the selected time.
            val before = revision
            cache.pending.remove(item.kind)
            val receipt = client.schedule(item)
            val saved = item.copy(id = receipt.id, failed = false, content = if (receipt.noteIgnored) "" else item.content)
            currentCoroutineContext().ensureActive()
            // A remove event may have followed the add before this response arrived.
            if (before == revision && features().available(item.kind)) saved.reminderMark()?.let {
                marks[it.id] = it
                publish()
            }
            if (item.id == null) {
                if (item.target is DeliveryTarget.Message) submitted(item.target.chat, item.content)
                state.copy(editing = null, confirmed = saved, noteIgnored = receipt.noteIgnored)
            } else state.copy(editing = null, items = state.items.map { if (it.id == saved.id) saved else it }.sortedBy(Delivery::at))
        }
    }

    /** A text or time edit must not restore a destination moved elsewhere. Only unchanged
     * destinations can continue on the ordinary schedule path after this check. */
    private suspend fun checkEdit(state: ScheduleState, item: Delivery, chat: Conversation, queue: Any?, version: Long): ScheduleState? {
        val original = state.original ?: return state.copy(conflict = ScheduleConflict.Changed)
        val moving = state.changingDestination
        if (moving) {
            if (queue == null || destinations?.acceptsScheduled(chat) != true) throw ChatFailure(Problem.QuoteUnavailable)
            destinations.validate(chat)
        }
        cache.pending.remove(item.kind)
        val started = messageRevision
        val latest = client.pending(item.kind).singleOrNull { it.id == item.id }
        currentCoroutineContext().ensureActive()
        if (!original.matches(latest)) {
            stale = true
            return state.copy(conflict = ScheduleConflict.Changed)
        }
        if (started != messageRevision || version != broadcasts.permissionVersion || queue !== cache.queue ||
            !canSend(chat) || !features().canSchedule(item)) return state.copy(posting = PostingIssue.Retry)
        if (!moving) return null
        if (!features().canChangeDestination(item) || destinations?.acceptsScheduled(chat) != true)
            throw ChatFailure(Problem.QuoteUnavailable)
        if (item.at <= now()) return state
        return client.saveDestination(state, original, item).also { if (it.conflict != null) stale = true }
    }

    fun remove(item: Delivery) = run { state ->
        if (!features().available(item.kind) || item !in state.items) return@run state
        cache.pending.remove(item.kind)
        client.unschedule(item.kind, requireNotNull(item.id))
        currentCoroutineContext().ensureActive()
        if (item.kind == ScheduleKind.Reminders && marks.remove(item.id) != null) publish()
        state.copy(items = state.items.filterNot { it.id == item.id })
    }

    fun sendNow(item: Delivery) {
        val state = mutable.value ?: return
        if (item in state.items) reclaimMessage(state, item)
    }

    fun undo(item: Delivery) {
        val state = mutable.value ?: return
        if (state.confirmed === item) reclaimMessage(state, item)
    }

    private fun reclaimMessage(state: ScheduleState, item: Delivery) {
        if (state.busy || state.editing != null || item.kind != ScheduleKind.Messages || (item.id ?: 0L) <= 0L) return
        cache.pending.remove(item.kind)
        mutable.value = state.copy(busy = true, reclaiming = true, problem = null, notice = null)
        request = scope.launch {
            val notice = try { reclaim(item) } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server, notice = null)
                return@launch
            } ?: return@launch // The composer now owns the recovered draft.
            ensureActive()
            // Retire the confirmation even if the DELETE response was lost. Review the list instead of replaying Undo.
            mutable.value = state.copy(confirmed = null, notice = notice, problem = null)
            if (state.confirmed != null || notice != ScheduleNotice.Blocked) invalidate()
        }
    }

    fun original(item: Delivery) {
        val mark = item.reminderMark() ?: return
        val state = mutable.value ?: return
        if (state.busy || item !in state.items || !features().available(item.kind)) return
        mutable.value = state.copy(busy = true, problem = null, unavailable = null)
        request = scope.launch {
            try {
                val chat = client.messageConversation(mark.messageId)
                ensureActive()
                if (marks[mark.id] != mark) {
                    mutable.value = state
                    invalidate()
                    return@launch
                }
                navigate(chat, mark)
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = state.copy(unavailable = mark.id, problem = e.problem)
                refreshIfReady()
            }
        }
    }

    private fun run(block: suspend (ScheduleState) -> ScheduleState) {
        val state = mutable.value?.takeUnless { it.busy }?.copy(problem = null, unavailable = null) ?: return
        mutable.value = state.copy(busy = true)
        request = scope.launch {
            try {
                val next = block(state)
                ensureActive()
                if (next.editing == null) bind(null)
                mutable.value = next
                refreshIfReady()
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
