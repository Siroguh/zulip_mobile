package chat.zurill.core

enum class WidgetKind(val command: String) { Poll("/poll"), Tasks("/todo") }

data class WidgetItem(val key: String, val label: String, val description: String = "",
                       val completed: Boolean = false, val voters: Set<Long> = emptySet(), val savedVotes: Int? = null) {
    val votes get() = savedVotes ?: voters.size
}

sealed interface WidgetAction {
    data class Vote(val key: String, val add: Boolean) : WidgetAction
    data class Strike(val key: String) : WidgetAction
    data class Rename(val kind: WidgetKind, val title: String) : WidgetAction
    data class Add(val kind: WidgetKind, val index: Int, val label: String, val description: String = "",
                   val completed: Boolean = false) : WidgetAction
}

data class MessageWidget(val kind: WidgetKind, val title: String, val items: List<WidgetItem> = emptyList()) {
    val poll get() = kind == WidgetKind.Poll
    fun nextIndex(user: Long): Int? {
        val last = items.mapNotNull {
            if (poll) it.key.removePrefix("$user,").toIntOrNull() else it.key.removeSuffix(",$user").toIntOrNull()
        }.maxOrNull() ?: 0
        return (last + 1).takeIf { it <= 1000 }
    }

    fun toggle(item: WidgetItem, user: Long) = if (poll) WidgetAction.Vote(item.key, user !in item.voters)
        else WidgetAction.Strike(item.key)

    fun apply(action: WidgetAction, user: Long, author: Long): MessageWidget {
        val builder = WidgetBuilder(kind, title, items)
        builder.apply(action, user, author)
        return builder.build()
    }
}

/** Replay the initial options and ordered updates once. The two web widgets use opposite key orders. */
class WidgetBuilder(private val kind: WidgetKind, private var title: String, initial: List<WidgetItem> = emptyList()) {
    private val byKey = initial.associateByTo(linkedMapOf()) { it.key }
    private val votes = mutableMapOf<String, MutableSet<Long>>()
    private val names = initial.mapTo(mutableSetOf()) { it.label }
    private val poll = kind == WidgetKind.Poll

    fun initial(index: Int, label: String, description: String = "") = add("canned", index, label, description, false)

    private fun add(user: String, index: Int, label: String, description: String, completed: Boolean) {
        val key = if (poll) "$user,$index" else "$index,$user"
        if (index !in 0..1000 || key in byKey || label.isBlank() || !names.add(label)) return
        byKey[key] = WidgetItem(key, label, description, completed)
    }

    fun apply(action: WidgetAction, user: Long, author: Long) {
        when (action) {
            is WidgetAction.Rename -> if (action.kind == kind && user == author) title = action.title
            is WidgetAction.Add -> if (action.kind == kind) add(user.toString(), action.index, action.label, action.description, action.completed)
            is WidgetAction.Strike -> if (!poll) byKey[action.key]?.let { byKey[action.key] = it.copy(completed = !it.completed) }
            is WidgetAction.Vote -> if (poll) byKey[action.key]?.let {
                val voters = votes.getOrPut(action.key) { it.voters.toMutableSet() }
                if (action.add) voters.add(user) else voters.remove(user)
            }
        }
    }

    fun build() = MessageWidget(kind, title, byKey.values.map { item ->
        votes[item.key]?.let { item.copy(voters = it.toSet()) } ?: item
    })
}

data class DraftItem(val label: String = "", val description: String = "")

data class WidgetDraft(val kind: WidgetKind, val title: String = "", val items: List<DraftItem> = emptyList()) {
    val duplicate get() = items.map { it.label.trim() }.filter { it.isNotBlank() }.let { it.size != it.toSet().size }
    val valid get() = title.isNotBlank() && !duplicate && items.size <= 1001 && items.all {
        val label = it.label.trim()
        (label.isNotEmpty() || it.description.isBlank()) && (kind == WidgetKind.Poll || ": " !in label)
    }

    fun markdown() = buildString {
        append(kind.command).append(' ').append(title.trim())
        for (item in items) if (item.label.isNotBlank()) {
            append("\n- ").append(item.label.trim())
            if (kind == WidgetKind.Tasks && item.description.isNotBlank()) append(": ").append(item.description.trim())
        }
    }
}

/** Mirrors the server's slash-command syntax for draft previews and the offline workspace. */
fun widgetCommand(text: String): MessageWidget? {
    val kind = WidgetKind.entries.find { text.startsWith(it.command) && text.getOrNull(it.command.length)?.isWhitespace() != false }
        ?: return null
    val lines = text.drop(kind.command.length).lines()
    val builder = WidgetBuilder(kind, lines.first().trim())
    var index = 0
    for (line in lines.drop(1)) {
        val label = line.trim().let { if (it.startsWith('-') || it.startsWith('*')) it.drop(1).trimStart() else it }
        if (label.isEmpty()) continue
        if (kind == WidgetKind.Poll) builder.initial(index++, label)
        else builder.initial(index++, label.substringBefore(": ").trim(), label.substringAfter(": ", "").trim())
    }
    return builder.build()
}
