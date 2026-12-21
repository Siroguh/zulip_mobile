package chat.rill.core

import kotlinx.coroutines.*

internal suspend fun List<ChannelInfo>.orderedChannels(exclude: Set<Long> = emptySet()): List<ChannelInfo> {
    fun sort() = filterNot { it.channel.id in exclude }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.channel.name })
    return if (size < 512) sort() else withContext(Dispatchers.Default) { sort() }
}

/** Names, plain text and previously rendered descriptions are ready for the first frame.
 * Defer the remaining HTML parses without searching the raw Markdown or hidden text. */
class ChannelSearch(private val channels: List<ChannelInfo>, query: String) {
    private val term = query.trim()
    private var pending = false
    val rows = if (term.isEmpty()) channels else channels.filter { info ->
        info.channel.name.contains(term, true) || when (val text = info.cachedDescription) {
            null -> { pending = true; false }
            else -> text.contains(term, true)
        }
    }
    val searching get() = pending

    suspend fun complete(): List<ChannelInfo> {
        if (!searching) return rows
        return withContext(Dispatchers.Default) {
            channels.filter {
                ensureActive()
                it.matches(term)
            }
        }
    }
}
