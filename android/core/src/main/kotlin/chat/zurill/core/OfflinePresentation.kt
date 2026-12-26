package chat.zurill.core

/** Persist visible layout, never server HTML, spoiler contents, remote media or link targets. */
internal fun Message.offlineBlocks(): List<Block> = visibleBlocks()

/** Image references can be collected separately for an explicit print preview.
 * They never enter the saved blocks or the document passed to Android. */
internal fun Message.visibleBlocks(image: (InlineImage) -> Unit = {}): List<Block> {
    if (widget != null) return emptyList()
    fun spans(items: List<Run>) = items.map {
        it.image?.let(image)
        it.copy(href = null, image = null, emojiSource = null, mention = null, group = null)
    }
    fun visible(items: List<Block>): List<Block> = items.mapNotNull { block ->
        when (block) {
            is Block.LinkPreview -> null
            is Block.ImagePreview -> { image(block.image); null }
            is Block.Spoiler -> Block.Paragraph(listOf(Run(block.header.ifBlank { "…" }, italic = true)))
            is Block.Paragraph -> block.copy(spans = spans(block.spans))
            is Block.Item -> block.copy(body = visible(block.body))
            is Block.Quote -> block.copy(body = visible(block.body))
            is Block.Table -> block.copy(rows = block.rows.map { row -> row.map { it.copy(spans = spans(it.spans)) } })
            is Block.Code, Block.Rule -> block
        }
    }
    val blocks = visible(body.blocks)
    val paragraph = blocks.singleOrNull() as? Block.Paragraph
    val plain = paragraph?.spans?.singleOrNull()
    if (paragraph?.heading == 0 && plain != null && plain == Run(plain.text)) return emptyList()
    return blocks
}

internal fun MessageWidget.offlineSnapshot() = copy(items = items.mapIndexed { index, item ->
    item.copy(key = index.toString(), voters = emptySet(), savedVotes = item.votes)
})

// Text already counts toward the copy budget. Bound formatting metadata as well, including
// empty table cells, complex math and large numbers of styles on short labels.
internal fun OfflineRow.presentationCost(): Int = blocks.presentationCost() + (widget?.items?.sumOf { 12 + it.description.length } ?: 0)

internal fun List<Block>.presentationCost(): Int {
    fun math(node: MathNode?): Int = when (node) {
        null -> 0
        is MathNode.Glyph -> 8 + node.text.length
        is MathNode.Space -> 8
        is MathNode.Row -> 4 + node.items.sumOf(::math)
        is MathNode.Fraction -> 4 + math(node.top) + math(node.bottom)
        is MathNode.Radical -> 4 + math(node.body) + math(node.index)
        is MathNode.Scripts -> 4 + math(node.base) + math(node.sub) + math(node.sup)
        is MathNode.Aligned -> 4 + node.rows.sumOf { it.sumOf(::math) } + node.labels.sumOf { 4 + it.length }
        is MathNode.Matrix -> 4 + node.rows.sumOf { it.sumOf(::math) }
    }
    fun spans(runs: List<Run>) = runs.sumOf { 8 + math(it.math?.layout) + it.unicode?.name.orEmpty().length + it.unicode?.code.orEmpty().length }
    fun cost(items: List<Block>): Int = items.sumOf { block ->
        4 + when (block) {
            is Block.Paragraph -> spans(block.spans)
            is Block.Quote -> cost(block.body)
            is Block.Item -> cost(block.body)
            is Block.Code -> block.language.length + block.spans.size * 12
            is Block.Table -> block.alignments.size * 10 + block.rows.sumOf { row -> 4 + row.sumOf { 4 + spans(it.spans) } }
            else -> 0
        }
    }
    return cost(this)
}
