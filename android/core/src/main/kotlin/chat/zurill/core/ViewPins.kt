package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.MessageDigest

/** A null topic selects the channel itself. An empty topic is its unnamed conversation. */
data class ViewPin(val channelId: Long, val topic: String? = null) {
    internal val key = if (topic == null) "channel:$channelId" else topicKey(channelId, topic)
    override fun toString() = "ViewPin(channelId=$channelId, hasTopic=${topic != null})"
}

private fun String.pinDigest() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).toHexString()

/** Keep search text and conversation names out of identifiers. Saved views open as
 * ordinary searches; a shared link can additionally constrain the exact audience. */
fun Screen.pinScope(): String = when (this) {
    is Screen.Home -> when (tab) {
        Tab.Recent -> "recent"
        Tab.Channels -> "channels"
        Tab.Direct -> "direct"
    }
    is Screen.Topics -> "topics:${channel.id}"
    is Screen.Timeline -> when {
        channel != null -> "timeline:${channel.id}"
        direct -> "timeline:direct"
        else -> "timeline:combined"
    }
    Screen.Directory -> "directory"
    is Screen.Thread -> "thread:${chat.key.pinDigest()}"
    is Screen.Results -> if (inbox) "inbox" else {
        val audience = sharedAudience?.sorted()?.joinToString(",") ?: "none"
        val chat = query.scope?.key.orEmpty()
        // The topic and query can both contain arbitrary delimiters.
        "search:" + "$audience:${chat.length}:$chat${query.text}".pinDigest()
    }
}

/** A null initial snapshot means an unreadable record. Never overwrite it with a partial list. */
class ViewPinStorage(val initial: Map<String, List<ViewPin>>?, val save: suspend (Map<String, List<ViewPin>>) -> Unit)

class ViewPinState internal constructor(internal val views: Map<String, List<ViewPin>>, val problem: Problem? = null) {
    fun pins(scope: String): List<ViewPin> = views[scope].orEmpty()
    fun contains(scope: String, pin: ViewPin): Boolean = pins(scope).any { it.key == pin.key }
}

/** UI-dispatcher actions, with one writer per workspace. Queue the user's intended
 * membership so a failed pin cannot turn a later unpin into a pin on rollback. */
class ViewPins internal constructor(private val owner: CoroutineScope, storage: ViewPinStorage? = null) {
    private class Edit(val scope: String, val pin: ViewPin, val add: Boolean) {
        fun apply(views: Map<String, List<ViewPin>>): Map<String, List<ViewPin>> {
            val others = views[scope].orEmpty().filterNot { it.key == pin.key }
            val pins = if (add) listOf(pin) + others else others
            return if (pins.isEmpty()) views - scope else views + (scope to pins)
        }
    }

    private val save = storage?.save
    private val unavailable = storage != null && storage.initial == null
    private var saved = storage?.initial.orEmpty().mapValues { (_, pins) -> pins.distinctBy { it.key } }
    private val mutable = MutableStateFlow(ViewPinState(saved, Problem.Storage.takeIf { unavailable }))
    val state = mutable.asStateFlow()
    private val pending = ArrayDeque<Edit>()
    private var writer: Job? = null

    fun toggle(scope: String, pin: ViewPin) {
        if (!owner.isActive || scope.isBlank() || pin.channelId <= 0) return
        if (unavailable) {
            mutable.value = ViewPinState(saved, Problem.Storage)
            return
        }
        val before = mutable.value
        val edit = Edit(scope, pin, !before.contains(scope, pin))
        mutable.value = ViewPinState(edit.apply(before.views))
        if (save == null) return
        pending.addLast(edit)
        if (writer?.isActive == true) return
        writer = owner.launch {
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst().apply(saved)
                try {
                    if (next != saved) save(next)
                    saved = next
                } catch (_: Exception) {
                    ensureActive()
                    val remaining = pending.fold(saved) { views, change -> change.apply(views) }
                    mutable.value = ViewPinState(remaining, Problem.Storage)
                }
            }
        }
    }

    fun dismissProblem() {
        if (mutable.value.problem != null) mutable.value = ViewPinState(mutable.value.views)
    }

    suspend fun flush() { writer?.join() }
}
