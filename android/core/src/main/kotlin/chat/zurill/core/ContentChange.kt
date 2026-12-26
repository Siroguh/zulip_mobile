package chat.zurill.core

/** An edit preview must not cover an intervening edit or follow a move. Keep flags,
 * timestamp and reactions from the latest row. A null replacement means deletion. */
internal class ContentChange(private val original: Message, private val html: String?, private val action: Boolean = false) {
    val id get() = original.id
    private var source: Message? = null
    private var preview: Message? = null

    fun apply(row: Message): Message? {
        if (row.id != original.id || row.conversation.key != original.conversation.key || row.sender.id != original.sender.id ||
            row.html != original.html || row.widget != original.widget) return row
        if (html == null) return null
        if (row !== source) {
            source = row
            preview = row.copy(html = html, action = action, edited = true, match = null)
        }
        return preview
    }

    fun apply(state: Workspace): Workspace {
        val rows = state.messages.replacing(id, ::apply)
        if (rows === state.messages) return state
        return state.copy(messages = rows, more = state.more && rows.isNotEmpty(), newer = state.newer && rows.isNotEmpty())
    }
}

/** Authoritative history is ordered by message ID, including on the Back stack. */
internal inline fun List<Message>.replacing(id: Long, transform: (Message) -> Message?): List<Message> {
    val index = binarySearchBy(id) { it.id }
    if (index < 0) return this
    val original = this[index]
    val replacement = transform(original)
    if (replacement === original) return this
    return toMutableList().also { if (replacement == null) it.removeAt(index) else it[index] = replacement }
}

/** Preserve the original window if none of the pending changes apply to it. */
internal inline fun List<Message>.replacingEach(transform: (Message) -> Message?): List<Message> {
    var changed: ArrayList<Message>? = null
    for ((index, row) in withIndex()) {
        val next = transform(row)
        if (changed == null) {
            if (next === row) continue
            changed = ArrayList(size)
            changed.addAll(subList(0, index))
        }
        if (next != null) changed.add(next)
    }
    return changed ?: this
}
