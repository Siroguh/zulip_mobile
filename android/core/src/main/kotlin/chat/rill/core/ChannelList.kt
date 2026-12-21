package chat.rill.core

data class ChannelFilter(val query: String = "", val foldedFolders: Set<Long> = emptySet())

class FolderSection<T>(val folder: ChannelFolder?, val rows: List<T>)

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

    fun matching(query: String): ChannelRows {
        val text = query.trim()
        if (text.isEmpty()) return all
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
