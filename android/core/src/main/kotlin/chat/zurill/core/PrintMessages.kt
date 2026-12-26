package chat.zurill.core

import kotlinx.coroutines.*

/** Plain text for offline reading and printing. Never follow a link or reveal a spoiler. */
internal fun Message.visibleText() = if (widget != null) preview else body.blocks.visibleText()

private fun List<Block>.visibleText(): String = asSequence().mapNotNull { block ->
    when (block) {
        is Block.Paragraph -> block.spans.joinToString("") { it.text }
        is Block.Item -> block.marker + " " + block.body.visibleText()
        is Block.Quote -> block.body.visibleText().prependIndent("> ")
        is Block.Code -> block.text.removeSuffix("\n")
        is Block.Spoiler -> block.header.ifBlank { "…" }
        is Block.Table -> block.rows.joinToString("\n") { row -> row.joinToString(" | ") { cell -> cell.spans.joinToString("") { it.text } } }
        Block.Rule -> "———"
        is Block.ImagePreview, is Block.LinkPreview -> null
    }
}.joinToString("\n").trimEnd('\n')

class PrintMessage internal constructor(val destination: String, val sender: String, val timestamp: Long, val text: String,
                                        val blocks: List<Block>, val images: List<Int>)

sealed interface PrintSelection {
    data object Empty : PrintSelection
    data object TooLarge : PrintSelection
    class Ready(val messages: List<PrintMessage>, val thumbnails: List<Thumbnail>, val limited: Boolean) : PrintSelection
}

private fun MessageWidget.printBlocks(): List<Block> = buildList {
    if (title.isNotBlank()) add(Block.Paragraph(listOf(Run(title, bold = true))))
    for (item in items) {
        val marker = if (poll) "${item.votes} · " else if (item.completed) "☑ " else "☐ "
        val label = item.label + if (item.description.isBlank()) "" else " — ${item.description}"
        add(Block.Paragraph(listOf(Run(marker, bold = true), Run(label, strike = !poll && item.completed))))
    }
}

/** Only loaded transcript rows belong in a print job. Keep the system print service
 * independent of the workspace, its credentials and any later arrivals or drafts. */
suspend fun Workspace.printSelection(emptyTopic: String, mutedUser: String, organization: String = "",
                                     pendingFormat: String? = null): PrintSelection = withContext(Dispatchers.Default) {
    val source = screen
    if (!mutesLoaded || loading || changing != null || problem != null ||
        !(source is Screen.Thread || source is Screen.Timeline || source is Screen.Results && !source.inbox))
        return@withContext PrintSelection.Empty
    val rows = mutableListOf<PrintMessage>()
    val thumbnails = mutableListOf<Thumbnail>()
    var limited = false
    var remaining = 256 * 1024
    var formatting = 256 * 1024
    for (message in transcriptMessages()) {
        ensureActive()
        val chat = message.conversation
        if (message.id <= 0 || message.collapsed || message.sender.id in mutedUsers || chat.mutedDirect(mutedUsers) ||
            chat.key in topicMoves || source is Screen.Thread && source.chat.key != chat.key) continue
        val widget = message.widget?.printBlocks()
        val text = widget?.visibleText() ?: message.visibleText()
        if (text.isBlank()) continue
        val destination = when (chat) {
            is Conversation.Thread -> "#${chat.channel.name} › ${chat.topic.ifEmpty { emptyTopic }}"
            is Conversation.Direct -> chat.people.joinToString { if (it.id in mutedUsers) mutedUser else it.name }
        }
        remaining -= destination.length + message.sender.name.length + text.length + 64
        if (remaining < 0) return@withContext PrintSelection.TooLarge
        val images = mutableSetOf<Int>()
        val blocks = widget ?: message.visibleBlocks { image ->
            if (!previews.images || organization.isBlank()) return@visibleBlocks
            val thumbnail = Thumbnail.from(image, organization, pendingFormat) ?: return@visibleBlocks
            val slot = thumbnails.indexOfFirst { it.file.url == thumbnail.file.url }
            when {
                slot >= 0 -> images.add(slot)
                thumbnails.size == 8 -> limited = true
                else -> { images.add(thumbnails.size); thumbnails.add(thumbnail) }
            }
        }
        formatting -= blocks.presentationCost()
        if (formatting < 0) return@withContext PrintSelection.TooLarge
        rows.add(PrintMessage(destination, message.sender.name, message.timestamp, text, blocks, images.toList()))
    }
    if (rows.isEmpty()) PrintSelection.Empty else PrintSelection.Ready(rows, thumbnails, limited)
}
