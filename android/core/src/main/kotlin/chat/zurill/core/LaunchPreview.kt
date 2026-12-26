package chat.zurill.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only IDs into the encrypted, expiring offline copy. A position grants no access. */
data class ReadingPlace(val tab: Tab = Tab.Recent, val channel: Long? = null, val message: Long? = null) {
    fun validIn(copy: OfflineCopy): Boolean {
        if (channel != null && (tab != Tab.Channels || copy.destinations.values.none {
            it is Conversation.Thread && it.channel.id == channel
        })) return false
        if (message == null) return true
        val row = copy.rows.find { it.id == message } ?: return false
        return when (val chat = copy.destinations[row.key]) {
            is Conversation.Direct -> tab != Tab.Channels
            is Conversation.Thread -> tab == Tab.Recent || channel == chat.channel.id
            null -> false
        }
    }

    fun back() = when {
        message != null -> copy(message = null)
        channel != null -> copy(channel = null)
        tab != Tab.Recent -> ReadingPlace()
        else -> null
    }
}

/** Read-only until the foreground queue has revalidated this account's messages. */
class LaunchPreview(val copy: OfflineCopy) {
    val conversations = OfflineSearch(copy).find("", false)
    val channels = copy.destinations.values.filterIsInstance<Conversation.Thread>().map { it.channel }
        .distinctBy { it.id }.sortedBy { it.name.lowercase() }
    private val current = MutableStateFlow(copy.place.takeIf { it.validIn(copy) } ?: ReadingPlace())
    val place = current.asStateFlow()
    internal var navigated = false
        private set

    fun show(next: ReadingPlace) {
        if (next.validIn(copy)) {
            navigated = true
            current.value = next
        }
    }

    fun threads(at: ReadingPlace) = when (at.tab) {
        Tab.Recent -> conversations
        Tab.Direct -> conversations.filter { copy.destinations[it.latest.key] is Conversation.Direct }
        Tab.Channels -> conversations.filter { (copy.destinations[it.latest.key] as? Conversation.Thread)?.channel?.id == at.channel }
    }

    internal fun resolve(fresh: OfflineCopy, now: Long): Screen? {
        val at = place.value
        if (!copy.available(now) || !fresh.available(now) || !at.validIn(fresh)) return null
        val id = at.message
        if (id != null) {
            val row = copy.rows.singleOrNull { it.id == id } ?: return null
            if (fresh.rows.singleOrNull { it.id == id }?.key != row.key) return null
            return Screen.Thread(fresh.destinations.getValue(row.key), target = id)
        }
        if (at.channel != null) return fresh.destinations.values.filterIsInstance<Conversation.Thread>()
            .firstOrNull { it.channel.id == at.channel }?.let { Screen.Topics(it.channel) }
        return Screen.Home(at.tab).takeUnless { at.tab == Tab.Recent && !navigated }
    }
}
