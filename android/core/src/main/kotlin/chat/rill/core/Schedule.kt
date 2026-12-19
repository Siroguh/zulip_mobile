package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class ScheduleKind { Messages, Reminders }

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
) {
    val kind get() = when (target) {
        is DeliveryTarget.Message -> ScheduleKind.Messages
        is DeliveryTarget.Reminder -> ScheduleKind.Reminders
    }
}

data class ScheduleReceipt(val id: Long, val noteIgnored: Boolean = false)

interface ScheduleClient {
    suspend fun pending(kind: ScheduleKind): List<Delivery>
    suspend fun schedule(delivery: Delivery): ScheduleReceipt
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
)

class Schedule(
    private val client: ScheduleClient,
    private val scope: CoroutineScope,
    private val features: () -> SavedFeatures,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val canSend: (Conversation) -> Boolean = { true },
    private val submitted: (Conversation, String) -> Unit,
) {
    private val mutable = MutableStateFlow<ScheduleState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    fun close() {
        request?.cancel()
        stale = false
        mutable.value = null
    }

    fun open(kind: ScheduleKind) {
        if (!features().available(kind)) return
        close()
        mutable.value = ScheduleState(kind)
        invalidate()
    }

    internal fun invalidate() {
        val state = mutable.value ?: return
        if (state.editing == null && state.confirmed == null && !features().available(state.kind)) return close()
        stale = true
        refreshIfReady()
    }

    private fun refreshIfReady() {
        val state = mutable.value ?: return
        if (stale && !state.busy && state.editing == null && state.confirmed == null) {
            stale = false
            run { it.copy(items = client.pending(it.kind).sortedBy(Delivery::at)) }
        }
    }

    fun create(target: DeliveryTarget, content: String = "") {
        val delivery = Delivery(target, content, (now() / 60 + 60) * 60)
        if (!features().editable(delivery)) return
        close()
        mutable.value = ScheduleState(delivery.kind, editing = delivery)
    }

    fun edit(item: Delivery) {
        val state = mutable.value ?: return
        val original = state.editing ?: state.items.find { it.id == item.id } ?: return
        if (original.target != item.target || original.id != item.id || item.kind != state.kind) return
        if (!features().editable(item)) return
        if (!state.busy) mutable.value = state.copy(editing = item, problem = null)
    }

    fun back() {
        val state = mutable.value ?: return
        if (state.busy && state.editing != null) return
        if (state.editing?.id != null) mutable.value = state.copy(editing = null, problem = null) else close()
        refreshIfReady()
    }

    fun save() {
        val item = mutable.value?.editing ?: return
        if (!features().canSchedule(item)) return
        if (item.at <= now() || item.target is DeliveryTarget.Message && (item.content.isBlank() || !canSend(item.target.chat))) return
        run { state ->
            val receipt = client.schedule(item)
            val saved = item.copy(id = receipt.id, failed = false, content = if (receipt.noteIgnored) "" else item.content)
            currentCoroutineContext().ensureActive()
            if (item.id == null) {
                if (item.target is DeliveryTarget.Message) submitted(item.target.chat, item.content)
                state.copy(editing = null, confirmed = saved, noteIgnored = receipt.noteIgnored)
            } else state.copy(editing = null, items = state.items.map { if (it.id == saved.id) saved else it }.sortedBy(Delivery::at))
        }
    }

    fun remove(item: Delivery) = run { state ->
        if (!features().available(item.kind) || item !in state.items) return@run state
        client.unschedule(item.kind, requireNotNull(item.id))
        state.copy(items = state.items.filterNot { it.id == item.id })
    }

    private fun run(block: suspend (ScheduleState) -> ScheduleState) {
        val state = mutable.value?.takeUnless { it.busy }?.copy(problem = null) ?: return
        mutable.value = state.copy(busy = true)
        request = scope.launch {
            try {
                val next = block(state)
                ensureActive()
                mutable.value = next
                refreshIfReady()
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
