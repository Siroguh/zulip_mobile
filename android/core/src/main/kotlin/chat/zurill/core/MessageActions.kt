package chat.zurill.core

data class Emoji(val name: String, val code: String = "", val type: String = "unicode_emoji") {
    val key get() = type to code.ifEmpty { name }
    val label: String get() {
        if (type != "unicode_emoji" || code.isEmpty()) return ":$name:"
        return runCatching { code.split('-').joinToString("") { String(Character.toChars(it.toInt(16))) } }
            .getOrElse { ":$name:" }
    }
}

data class Reaction(val emoji: Emoji, val userId: Long)

// A by-name request may receive its Unicode code for the first time in the live event.
internal fun Emoji.sameReaction(other: Emoji) = type == other.type &&
    (if (code.isEmpty() || other.code.isEmpty()) name == other.name else code == other.code)

/** Each opening has its own identity, even when two accounts have the same message ID. */
class ReactionTarget internal constructor(message: Message, state: Workspace) {
    val id = message.id
    private val conversation = message.conversation.key
    private val visit = state.visit
    private val version = state.permissionVersion
    private val muted = message.sender.id in state.mutedUsers

    internal fun available(state: Workspace): Boolean {
        if (state.screen !is Screen.Thread && state.screen !is Screen.Timeline && state.screen !is Screen.Results) return false
        val row = state.transcriptMessage(id) ?: return false
        return state.visit == visit && state.permissionVersion == version && row.conversation.key == conversation &&
            (row.sender.id in state.mutedUsers) == muted && state.mutesLoaded &&
            state.problem != Problem.Forbidden && state.problem != Problem.Credentials && state.problem != Problem.MissingChannel
    }
}

data class ReactionPicker(val target: ReactionTarget, val pending: Set<Emoji> = emptySet(), val failed: Emoji? = null)

data class Revision(val author: Long?, val timestamp: Long, val topic: String, val source: String?,
                    val previousChannel: Long? = null, val channel: Long? = null)

sealed interface MessageChange {
    data class Star(val enabled: Boolean) : MessageChange
    data class Collapse(val enabled: Boolean) : MessageChange
    data class HidePreviews(val enabled: Boolean) : MessageChange
    data class Interact(val action: WidgetAction) : MessageChange
    data object Unread : MessageChange
    data class React(val emoji: Emoji, val add: Boolean) : MessageChange
    data class Edit(val original: String, val replacement: String) : MessageChange
    data object Delete : MessageChange
}

enum class Detail { Source, Edit, History, Readers, Reactions, Quote, Voters, RenameWidget, AddItem }

enum class Reply { Conversation, Sender, Mention }

sealed interface MessageInfo {
    data class Source(val text: String, val destination: String) : MessageInfo {
        override fun toString() = "Source(redacted)"
    }
    data class History(val revisions: List<Revision>) : MessageInfo
    data class Readers(val ids: Set<Long> = emptySet(), val problem: Problem? = null) : MessageInfo
    data class Widget(val original: MessageWidget) : MessageInfo
}

interface MessageClient {
    suspend fun source(id: Long): String
    suspend fun revisions(id: Long): List<Revision>
    suspend fun readers(id: Long): Set<Long>
    suspend fun report(id: Long, reason: String, description: String)
    suspend fun change(id: Long, change: MessageChange)
}

data class Inspection(val id: Long, val detail: Detail, val info: MessageInfo? = null, val item: String? = null,
                      val edit: Selection? = if (detail == Detail.Edit && info is MessageInfo.Source) Selection(info.text, info.text.length) else null)

/** Receipts are an explicit snapshot. Poll votes instead follow the current
 * option, even while the dialog is open. Filter before looking up names. */
data class MessageParticipants(val ids: Set<Long>, val option: String? = null)

fun Inspection.participants(message: Message?, muted: Set<Long>): MessageParticipants? {
    if (message == null || message.id != id) return null
    return when (detail) {
        Detail.Readers -> {
            val readers = info as? MessageInfo.Readers ?: return null
            MessageParticipants(readers.ids - message.sender.id - muted)
        }
        Detail.Voters -> {
            val choice = message.widget?.takeIf { it.poll && !message.collapsed }?.items?.find { it.key == item } ?: return null
            MessageParticipants(choice.voters - muted, choice.label)
        }
        else -> null
    }
}

/** An edit belongs to the reviewed message, even when the screen contains many conversations. */
fun Workspace.editTarget(me: Long, now: Long = messageRules.now()): Message? {
    val view = inspection?.takeIf { it.detail == Detail.Edit } ?: return null
    val source = view.info as? MessageInfo.Source ?: return null
    return transcriptMessage(view.id)?.takeIf {
        it.conversation.key == source.destination && !it.conversation.mutedDirect(mutedUsers) &&
            messageRules.editable(it, me, now)
    }
}

/** A rendered selection contains literal characters, including inactive mention syntax and code. */
internal fun String.literalExcerpt() = buildString {
    for (char in this@literalExcerpt) {
        if (char in "\\`*_[]{}<>~@#|") append('\\')
        append(char)
    }
}

internal fun Message.quoted(source: String, me: Person): String {
    val quote = Selection(source, 0, source.length).format(Format.Quote).text
    return "${sender.mention().markdown(silent = true)} [wrote](${fragment(me)}):\n$quote\n"
}
