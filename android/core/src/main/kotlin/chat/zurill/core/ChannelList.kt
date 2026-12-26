package chat.zurill.core

data class ChannelFilter(val query: String = "", val foldedFolders: Set<Long> = emptySet(),
                         val revealedInactive: Set<Long> = emptySet()) {
    fun toggleInactive(section: Long) = copy(revealedInactive =
        if (section in revealedInactive) revealedInactive - section else revealedInactive + section)
}

class FolderSection<T>(val folder: ChannelFolder?, val rows: List<T>, val inactive: List<T> = emptyList()) {
    val size get() = rows.size + inactive.size
    // Keep the flat list independent from the unfiled section when grouping changes.
    fun inactiveKey(grouped: Boolean) = folder?.id ?: if (grouped) 0L else -1L
}

/** Use the complete unread index, including muted topics that have no visible counter. */
fun Workspace.inactiveChannelIds(preferences: PreferenceState): Set<Long> {
    if (preferences.featureLevel < 323 || unreads == null || unreads.incomplete) return emptySet()
    when (preferences.values[Preference.InactiveChannels]) {
        Setting.Policy.Always -> Unit
        Setting.Policy.Automatic -> if (subscriptions.size < 20) return emptySet()
        else -> return emptySet()
    }
    return buildSet {
        for ((id, row) in subscriptions) {
            if (row.recentlyActive == false && !row.options.pinned && id !in reactivatedChannels) add(id)
        }
        if (isNotEmpty()) for (row in unreads.rows) {
            if (row.chat is Conversation.Thread) remove(row.chat.channel.id)
        }
    }
}

/** Preserve the order of both the server's active folders and the rows within each one. */
fun <T> List<T>.inFolders(active: List<ChannelFolder>, folderOf: (T) -> Long?): List<FolderSection<T>> {
    if (isEmpty()) return emptyList()
    if (active.isEmpty()) return listOf(FolderSection(null, this))
    val ids = active.mapTo(mutableSetOf()) { it.id }
    val groups = groupBy { folderOf(it)?.takeIf(ids::contains) }
    return buildList {
        for (folder in active) groups[folder.id]?.let { add(FolderSection(folder, it)) }
        groups[null]?.let { add(FolderSection(null, it)) }
    }
}

class ChannelRows(val pinned: List<Subscription>, val sections: List<FolderSection<Subscription>>) {
    val empty get() = pinned.isEmpty() && sections.isEmpty()
}

/** Pins and flat lists still match folder names even though they have no folder heading. */
class ChannelList(ordered: List<Subscription>, active: List<ChannelFolder>, grouped: Boolean) {
    private val all: ChannelRows
    private val folders = active

    init {
        val (pins, rest) = ordered.partition { it.options.pinned }
        all = ChannelRows(pins, rest.inFolders(if (grouped) active else emptyList()) { it.folder })
    }

    fun matching(query: String, inactive: Set<Long> = emptySet()): ChannelRows {
        val text = query.trim()
        if (text.isEmpty()) {
            if (inactive.isEmpty()) return all
            return ChannelRows(all.pinned, all.sections.map { section ->
                val (hidden, visible) = section.rows.partition { it.channel.id in inactive }
                FolderSection(section.folder, visible, hidden)
            })
        }
        val matches = mutableSetOf<Long>()
        for (folder in folders) if (folder.name.contains(text, ignoreCase = true)) matches.add(folder.id)
        fun keep(row: Subscription) = row.folder in matches || row.channel.name.contains(text, ignoreCase = true)
        return ChannelRows(all.pinned.filter(::keep), all.sections.mapNotNull { group ->
            if (group.folder?.id in matches) group else {
                val rows = group.rows.filter(::keep)
                if (rows.isEmpty()) null else FolderSection(group.folder, rows)
            }
        })
    }
}
