package chat.rill.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.time.Instant

/** A read-only presentation of Zulip's rendered Markdown. No scripts or external resources are loaded. */
sealed interface Block {
    data class Paragraph(val spans: List<Run>, val heading: Int = 0) : Block
    data class Quote(val body: List<Block>) : Block
    data class Item(val marker: String, val body: List<Block>) : Block
    data class Code(val language: String, val text: String, val spans: List<CodeSpan> = emptyList(),
                    val deferDiagram: Boolean = false) : Block {
        val mermaid get() = language.equals("mermaid", ignoreCase = true)
        val showDiagram get() = mermaid && !deferDiagram && spans.none { it.match }
    }
    data class Spoiler(val header: String, val body: List<Block>) : Block
    data class Table(val rows: List<List<Cell>>, val alignments: List<TableAlignment> = emptyList()) : Block
    data class LinkPreview(val href: String, val title: String, val description: String, val video: Boolean,
                           val thumbnail: String = "") : Block
    data class ImagePreview(val image: InlineImage) : Block
    data object Rule : Block
}

enum class TableAlignment { Default, Left, Center, Right }
data class Cell(val header: Boolean, val spans: List<Run>)
data class Run(
    val text: String = "", val bold: Boolean = false, val italic: Boolean = false,
    val strike: Boolean = false, val code: Boolean = false, val highlight: Boolean = false,
    val href: String? = null, val mention: Long? = null, val time: Instant? = null, val group: Long? = null,
    val image: InlineImage? = null, val emojiSource: String? = null, val unicode: Emoji? = null,
    val math: MathExpression? = null,
)

data class InlineImage(val original: String, val src: String, val ratio: Float?, val pending: Boolean = false,
                       val animated: Boolean = false, val videoFrame: Boolean = false, val knownStill: Boolean = false)

internal const val MESSAGE_IMAGE_LIMIT = 300

private fun Element.image(original: String): InlineImage {
    val dimensions = attr("data-original-dimensions")
    val width = dimensions.substringBefore('x').toIntOrNull() ?: 0
    val height = dimensions.substringAfter('x', "").toIntOrNull() ?: 0
    return InlineImage(original, attr("src"), if (width > 0 && height > 0) width.toFloat() / height else null,
        pending = hasClass("image-loading-placeholder"), animated = attr("data-animated") == "true",
        knownStill = attr("data-animated") == "false")
}

class MessageBody(html: String, hidePreviews: Boolean = false, actionAuthor: Person? = null, hideImages: Boolean = false) {
    // Search highlights can split a plain upload path across several text nodes.
    internal val allowUploadPreviews = !hideImages && !hidePreviews &&
        (html.mayContainUpload() || "highlight" in html || '&' in html)
    val blocks: List<Block>
    val action: Boolean
    val hasLinkPreviews: Boolean
    init {
        val root = Jsoup.parseBodyFragment(html).body()
        // Give legacy upload images the same visibility rules and limit as modern inline images.
        if (allowUploadPreviews) for (image in root.select("img:not(.emoji):not(.inline-image)")) {
            val link = image.closest("a[href]")?.attr("href") ?: image.attr("src")
            if (link.mayContainUpload()) image.addClass("inline-image")
        }
        // Channel descriptions keep links to files, but don't display inline image previews.
        if (hideImages) {
            for (image in root.select("img.inline-image")) {
                val url = image.attr("data-original-src").ifBlank { image.attr("src") }
                val label = image.attr("alt").ifBlank { url.substringAfterLast('/') }
                if (image.closest("a") == null) image.replaceWith(Element("a").attr("href", url).text(label))
                else image.removeClass("inline-image")
            }
            root.select(".message_inline_image img, .message_inline_ref img, .message_inline_video video").remove()
        }
        // Never load embed CSS, iframe markup or third-party thumbnails. Retain the original link.
        val previews = root.select(".message_embed, .embed-video, .youtube-video")
        hasLinkPreviews = previews.isNotEmpty()
        if (hidePreviews && hasLinkPreviews) {
            val originals = root.select("a[href]").filter { it.parents().none { p -> p in previews } }
                .mapTo(mutableSetOf()) { it.attr("href") }
            for (preview in previews) {
                // Some video embeds replace the original paragraph entirely.
                val link = preview.selectFirst("a[href]")?.attr("href")
                if (link != null && originals.add(link)) {
                    preview.before(Element("p").appendChild(Element("a").attr("href", link).text(link)))
                }
                preview.remove()
            }
        }
        // Bound preview metadata per message. The UI loads only the visible subset;
        // keep all originals accessible through their links and the gallery.
        root.select(".message_inline_image img, .message_inline_ref img, .message_inline_video video, img.inline-image")
            .drop(MESSAGE_IMAGE_LIMIT).forEach {
                if (it.hasClass("inline-image") && it.attr("data-original-src").isBlank()) it.attr("data-original-src", it.attr("src"))
                it.removeAttr("src")
                it.removeAttr("poster")
            }
        root.select("img.emoji").drop(32).forEach { it.removeClass("emoji") }
        root.select(".katex").drop(256).forEach { it.attr("data-rill-plain", "") }
        root.select("[data-code-language=mermaid]").drop(100).forEach { it.attr("data-rill-defer", "") }
        val parsed = blocks(root, 0)
        val first = parsed.firstOrNull() as? Block.Paragraph
        val replacement = if (first != null && actionAuthor != null) first.action(actionAuthor) else null
        action = replacement != null
        blocks = if (replacement == null) parsed else listOf(replacement) + parsed.drop(1)
    }
    private val summaryRuns = lazy { blocks.summaryRuns() }
    val previewRuns by summaryRuns
    // Keep display markers out of search text and its excerpt offsets.
    val compactRuns by lazy {
        if (blocks.all { it is Block.Paragraph }) previewRuns else blocks.summaryRuns(showStructure = true)
    }
    val preview by lazy { previewRuns.joinToString("") { it.text } }
    internal val cachedPreview get() = if (summaryRuns.isInitialized()) preview else null
}

/** Only explicit links are returned. Visible images can supply thumbnail metadata
 * for a matching link. Never traverse the contents of a spoiler. */
internal fun MessageBody.visibleLinks(image: (InlineImage) -> Unit = {}) = blocks.visibleLinks(image)

internal fun List<Block>.visibleLinks(image: (InlineImage) -> Unit): Set<String> = buildSet {
    fun collect(spans: List<Run>) {
        for (span in spans) {
            span.href?.let { add(it) }
            span.image?.let(image)
        }
    }
    fun visit(blocks: List<Block>) {
        for (block in blocks) when (block) {
            is Block.Paragraph -> collect(block.spans)
            is Block.Quote -> visit(block.body)
            is Block.Item -> visit(block.body)
            is Block.Table -> block.rows.forEach { row -> row.forEach { collect(it.spans) } }
            is Block.ImagePreview -> image(block.image)
            else -> Unit
        }
    }
    visit(this@visibleLinks)
}

// Search highlights can split the command across text runs. Only replace the
// first literal prefix, never later paragraphs, quoted examples or code.
private fun Block.Paragraph.action(author: Person): Block.Paragraph? {
    if (heading != 0) return null
    val prefix = "/me "
    var offset = 0
    for ((index, span) in spans.withIndex()) {
        if (span.code || span.href != null || span.mention != null) return null
        val length = minOf(prefix.length - offset, span.text.length)
        if (!prefix.regionMatches(offset, span.text, 0, length)) return null
        offset += length
        if (offset == prefix.length) return copy(spans = buildList {
            add(Run(author.name, bold = true, mention = author.id))
            add(Run(" "))
            if (span.text.length > length) add(span.copy(text = span.text.drop(length)))
            addAll(spans.drop(index + 1))
        })
    }
    return null
}

private val whitespace = Regex("\\s+")
// Reuse the same spoiler-safe summary for list text and local filters. Retain
// code boundaries and emoji identities so a theme change cannot alter code.
fun List<Block>.summaryRuns(showStructure: Boolean = false): List<Run> = buildList {
    var space = false
    fun collect(spans: List<Run>, bold: Boolean = false) {
        for (span in spans) {
            val text = span.text.replace(whitespace, " ")
            if (text.isEmpty()) continue
            if (text == " ") { space = true; continue }
            if (isNotEmpty() && (space || text.startsWith(' '))) add(Run(" "))
            val trimmed = text.trim(' ')
            add(if (trimmed == span.text && !bold) span else span.copy(text = trimmed, bold = bold || span.bold))
            space = text.endsWith(' ')
        }
        space = true
    }
    fun visit(items: List<Block>, quoted: Boolean = false) {
        for (block in items) when (block) {
            is Block.Paragraph -> {
                if (showStructure && quoted) collect(listOf(Run("│")))
                collect(block.spans, bold = block.heading > 0)
            }
            is Block.Quote -> visit(block.body, quoted = true)
            is Block.Item -> {
                if (showStructure) collect(listOf(Run(block.marker)))
                visit(block.body, quoted)
            }
            is Block.Code -> collect(listOf(Run(block.text, code = true)))
            is Block.Spoiler -> collect(listOf(Run(block.header.ifBlank { "…" })))
            is Block.Table -> for (row in block.rows) row.forEachIndexed { index, cell ->
                if (showStructure && index > 0) collect(listOf(Run("│")))
                collect(cell.spans, bold = cell.header)
            }
            Block.Rule -> if (showStructure) collect(listOf(Run("———")))
            is Block.LinkPreview, is Block.ImagePreview -> Unit
        }
    }
    visit(this@summaryRuns)
}

/** Limit work before emoji expansion and text layout. Keep the original runs for filtering and full reviews. */
fun List<Run>.forSummaryLines(lines: Int): List<Run> {
    var left = 160 * lines
    for ((index, run) in withIndex()) {
        val atomic = run.math != null || run.unicode != null || run.time != null
        val size = if (atomic) 1 else run.text.length
        if (size > left) return buildList {
            addAll(this@forSummaryLines.subList(0, index))
            if (left > 0 && run.text[left].isLowSurrogate()) left--
            if (left > 0) add(run.copy(text = run.text.take(left)))
            add(Run("…"))
        }
        left -= size
    }
    return this
}

private fun Element.hidden() = hasClass("spoiler-content") || attr("aria-hidden") == "true" || hasAttr("hidden")
private fun Element.visibleIn(parent: Element) = !hidden() && parents().takeWhile { it != parent }.none { it.hidden() }

private fun blocks(parent: Element, depth: Int): List<Block> = buildList {
    if (depth > 16) return@buildList
    val pending = mutableListOf<Run>()
    val namedLinks by lazy {
        parent.select("a[href]").filter { anchor ->
            anchor.text().isNotBlank() && anchor.visibleIn(parent)
        }.mapTo(mutableSetOf()) { it.attr("href").rootedUploadPath() }
    }
    fun flush() {
        if (pending.any { it.text.isNotBlank() }) add(Block.Paragraph(pending.toList()))
        pending.clear()
    }
    for (node in parent.childNodes()) {
        if (node !is Element || !node.isBlock) {
            if (node !is TextNode || pending.isNotEmpty() || !node.isBlank) inline(node, Run(), pending, 0)
            continue
        }
        flush()
        val tag = node.normalName()
        when {
            node.hidden() -> Unit
            node.hasClass("spoiler-block") -> {
                val header = node.children().firstOrNull { it.hasClass("spoiler-header") }
                val content = node.children().firstOrNull { it.hasClass("spoiler-content") }
                add(Block.Spoiler(header?.let { blocks(it, depth + 1).summaryRuns().joinToString("") { run -> run.text } }.orEmpty(),
                    content?.let { blocks(it, depth + 1) }.orEmpty()))
            }
            node.hasClass("codehilite") || tag == "pre" -> {
                val code = node.codeBlock()
                add(if (node.hasAttr("data-rill-defer")) code.copy(deferDiagram = true) else code)
            }
            tag == "p" || tag in setOf("h1", "h2", "h3", "h4", "h5", "h6") -> {
                val spans = spans(node)
                if (spans.isNotEmpty()) add(Block.Paragraph(spans, tag.drop(1).toIntOrNull() ?: 0))
            }
            tag == "hr" -> add(Block.Rule)
            tag == "blockquote" -> add(Block.Quote(blocks(node, depth + 1)))
            tag == "ol" || tag == "ul" -> {
                var index = node.attr("start").toIntOrNull() ?: 1
                for (item in node.children().filter { it.normalName() == "li" && !it.hidden() }) {
                    val marker = if (tag == "ol") "${index++}." else "•"
                    add(Block.Item(marker, blocks(item, depth + 1)))
                }
            }
            tag == "table" -> node.table()?.let { add(it) }
            node.hasClass("message_embed") || node.hasClass("embed-video") || node.hasClass("youtube-video") -> {
                val anchor = node.selectFirst("a[href]") ?: continue
                if (!anchor.visibleIn(node)) continue
                val title = node.selectFirst(".message_embed_title")?.text() ?: anchor.attr("title")
                val description = node.selectFirst(".message_embed_description")?.text().orEmpty()
                val video = !node.hasClass("message_embed")
                val thumbnail = if (video && node.hasClass("message_inline_image"))
                    anchor.children().singleOrNull { it.normalName() == "img" && !it.hidden() }?.attr("src") else null
                add(Block.LinkPreview(anchor.attr("href"), title, description, video, thumbnail.orEmpty()))
            }
            node.hasClass("message_inline_image") || node.hasClass("message_inline_ref") -> {
                // Zulip removes the paragraph when a bare media URL is the entire message.
                val anchor = node.selectFirst("a[href]")
                if (anchor == null) {
                    // Legacy renderings can put the original image directly in the wrapper.
                    val original = node.children().singleOrNull { it.normalName() == "img" } ?: continue
                    inline(original, Run(), pending, 0)
                    continue
                }
                if (!anchor.visibleIn(node) || anchor.children().singleOrNull()?.hidden() == true) continue
                val href = anchor.attr("href")
                val image = if (node.hasClass("message_inline_video")) {
                    val video = anchor.children().singleOrNull { it.normalName() == "video" && !it.hidden() }
                    video?.uploadPoster(href) ?: video?.attr("src")?.takeIf { "/external_content/" in it }
                        ?.let { InlineImage(href, it, null, videoFrame = true) }
                } else anchor.children().singleOrNull { it.normalName() == "img" && !it.hidden() }?.image(href)
                if (href.rootedUploadPath() !in namedLinks) {
                    val label = node.selectFirst("img[alt]")?.attr("alt").orEmpty().ifBlank { href.substringAfterLast('/').ifBlank { href } }
                    add(Block.Paragraph(listOf(Run(label, href = href, image = image))))
                } else if (image != null) add(Block.ImagePreview(image))
            }
            else -> addAll(blocks(node, depth + 1))
        }
    }
    flush()
}

private fun Element.table(): Block.Table? {
    val alignments = mutableListOf<TableAlignment>()
    val rows = mutableListOf<List<Cell>>()
    // Only visit this table's rows. A descendant table may be inside a hidden cell or spoiler.
    fun row(element: Element) {
        if (element.normalName() != "tr" || element.hidden()) return
        val cells = mutableListOf<Cell>()
        for (cell in element.children()) {
            val header = cell.normalName() == "th"
            if (!header && cell.normalName() != "td") continue
            val column = cells.size
            if (column == alignments.size) alignments.add(TableAlignment.Default)
            if (cell.hidden()) {
                cells.add(Cell(header, emptyList()))
                continue
            }
            // Zulip repeats the same declaration on th and td. Accept the first explicit one.
            if (alignments[column] == TableAlignment.Default) alignments[column] = cell.tableAlignment()
            cells.add(Cell(header, spans(cell)))
        }
        if (cells.isNotEmpty()) rows.add(cells)
    }
    for (group in children()) when (group.normalName()) {
        "tr" -> row(group)
        "thead", "tbody", "tfoot" -> if (!group.hidden()) group.children().forEach(::row)
    }
    if (rows.isEmpty()) return null
    return Block.Table(rows, alignments.takeIf { it.any { a -> a != TableAlignment.Default } }.orEmpty())
}

private fun Element.tableAlignment(): TableAlignment {
    fun parse(value: String) = when (value.trim().lowercase()) {
        "left" -> TableAlignment.Left
        "center" -> TableAlignment.Center
        "right" -> TableAlignment.Right
        else -> TableAlignment.Default
    }
    // Read only literal alignment keywords, never retain or evaluate server CSS.
    val style = attr("style")
    if (style.length in 1..256) for (declaration in style.splitToSequence(';')) {
        if (declaration.substringBefore(':').trim().equals("text-align", ignoreCase = true)) {
            return parse(declaration.substringAfter(':', ""))
        }
    }
    val align = attr("align")
    return if (align.length in 1..16) parse(align) else TableAlignment.Default
}

private fun spans(element: Element): List<Run> = buildList {
    for (child in element.childNodes()) inline(child, Run(), this, 0)
}

// Metadata only. Thumbnail.video must match it to the original upload before any request.
private fun Element.uploadPoster(href: String) = attr("poster").takeIf { href.mayContainUpload() && it.isNotBlank() }
    ?.let { InlineImage(href, it, null) }

private fun inline(node: Node, style: Run, output: MutableList<Run>, depth: Int) {
    if (depth > 32) return
    if (node is TextNode) {
        val text = if (style.code) node.wholeText else node.wholeText.replace(whitespace, " ")
        output.add(style.copy(text = if (output.lastOrNull()?.text == "\n") text.trimStart() else text))
        return
    }
    if (node !is Element || node.hidden()) return
    val tag = node.normalName()
    val next = when {
        tag == "br" -> return output.addRun(style, "\n")
        tag == "img" && node.hasClass("inline-image") -> {
            val url = style.href ?: node.attr("data-original-src").ifBlank { node.attr("src") }
            val label = node.attr("alt").ifBlank { url.substringAfterLast('/') }
            return output.addRun(style.copy(href = url, image = node.image(url)), label)
        }
        tag == "audio" || tag == "video" -> {
            val source = node.attr("data-original-url").ifBlank { node.attr("src") }
            val url = if (tag == "video") style.href ?: source else source
            val poster = if (tag == "video") node.uploadPoster(url) else null
            return output.addRun(style.copy(href = url, image = poster), node.attr("title").ifBlank { url.substringAfterLast('/') })
        }
        tag == "img" && node.hasClass("emoji") -> return output.addRun(style.copy(emojiSource = node.attr("src")), node.attr("alt"))
        tag == "img" -> return output.addRun(style, node.attr("alt"))
        node.hasClass("emoji") -> {
            val code = node.classNames().firstOrNull { it.startsWith("emoji-") }?.removePrefix("emoji-")
            val name = node.text().takeIf { it.startsWith(':') && it.endsWith(':') }?.trim(':') ?: node.attr("title")
            val emoji = code?.let { Emoji(name, it) }
            return output.addRun(style.copy(unicode = emoji), emoji?.label ?: node.text())
        }
        node.hasClass("katex") -> {
            val math = if (node.hasAttr("data-rill-plain")) null else node.mathExpression()
            val source = math?.source ?: node.selectFirst("annotation")?.wholeText() ?: node.selectFirst("math")?.text() ?: node.text()
            return output.addRun(style.copy(code = true, math = math), source)
        }
        tag == "a" -> style.copy(href = node.attr("href"))
        tag == "strong" || tag == "b" -> style.copy(bold = true)
        tag == "em" || tag == "i" -> style.copy(italic = true)
        tag == "del" || tag == "s" -> style.copy(strike = true)
        tag == "code" -> style.copy(code = true)
        tag == "time" -> style.copy(time = runCatching { Instant.parse(node.attr("datetime")) }.getOrNull())
        node.hasClass("user-mention") -> style.copy(mention = node.attr("data-user-id").toLongOrNull(), highlight = true)
        node.hasClass("topic-mention") -> style.copy(highlight = true)
        node.hasClass("user-group-mention") -> style.copy(highlight = true, group = node.attr("data-user-group-id").toLongOrNull())
        node.hasClass("highlight") -> style.copy(highlight = true)
        else -> style
    }
    for (child in node.childNodes()) inline(child, next, output, depth + 1)
}

private fun MutableList<Run>.addRun(style: Run, text: String) {
    if (text.isNotEmpty()) add(style.copy(text = text))
}
