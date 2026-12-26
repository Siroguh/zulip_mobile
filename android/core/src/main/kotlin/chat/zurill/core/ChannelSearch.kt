package chat.zurill.core

import kotlinx.coroutines.*

enum class DiscoveryOrder { Name, Activity, Subscribers }

data class DiscoveryFilter(val folder: RecentFolder? = null, val order: DiscoveryOrder = DiscoveryOrder.Name)

private val channelNameOrder = compareBy<ChannelInfo, String>(String.CASE_INSENSITIVE_ORDER) { it.channel.name }
    .thenBy { it.channel.id }

private suspend fun <T> List<ChannelInfo>.prepareDirectory(build: () -> T): T =
    if (size < 512) build() else withContext(Dispatchers.Default) { build() }

internal suspend fun List<ChannelInfo>.orderedChannels() = prepareDirectory { sortedWith(channelNameOrder) }

internal suspend fun List<ChannelInfo>.forDiscovery(joined: Set<Long>) = prepareDirectory {
    // The ordinary streams response can also include private subscriptions. A stale
    // subscription snapshot must never turn those into offers to join.
    ChannelPanel.Browse(filterNot { it.channel.private || it.channel.id in joined }.sortedWith(channelNameOrder))
}

/** Names, plain text and previously rendered descriptions are ready for the first frame.
 * Defer the remaining HTML parses without searching the raw Markdown or hidden text. */
class ChannelSearch(private val channels: List<ChannelInfo>, query: String, folders: List<ChannelFolder> = emptyList()) {
    private val term = query.trim()
    private val matchingFolders = if (term.isEmpty()) emptySet() else folders.asSequence()
        .filter { !it.archived && it.name.contains(term, true) }.map { it.id }.toSet()
    private var pending = false
    val rows = if (term.isEmpty()) channels else channels.filter { info ->
        info.folder in matchingFolders || info.channel.name.contains(term, true) || when (val text = info.cachedDescription) {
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
                it.folder in matchingFolders || it.matches(term)
            }
        }
    }
}
