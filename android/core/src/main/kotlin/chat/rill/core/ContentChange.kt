package chat.rill.core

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
        val rows = state.messages.mapNotNull(::apply)
        return state.copy(messages = rows, more = state.more && rows.isNotEmpty(), newer = state.newer && rows.isNotEmpty())
    }
}
