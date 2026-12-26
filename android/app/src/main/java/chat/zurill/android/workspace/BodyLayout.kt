package chat.zurill.android.workspace

import chat.zurill.core.Block

private const val EAGER_LIMIT = 32
private const val EQUATIONS_PER_ROW = 4

internal class BodyLayout(val rows: List<Block>, val paged: Boolean, val hasMath: Boolean)

// Several short lists or quotes can together be as large as a gallery. Stop
// counting at the limit and let a lone wrapper defer paging to its own body.
private fun manyRows(rows: List<Block>, inlineImages: Boolean): Boolean {
    if (rows.size > EAGER_LIMIT) return true
    if (rows.size < 2 || rows.none { it is Block.Item || it is Block.Quote }) return false
    var remaining = EAGER_LIMIT
    var equations = EAGER_LIMIT
    fun exceeds(blocks: List<Block>, nested: Boolean): Boolean {
        for (block in blocks) {
            val children = when (block) {
                is Block.Item -> block.body
                is Block.Quote -> block.body
                else -> emptyList()
            }
            if (children.isNotEmpty()) {
                if (exceeds(children, true)) return true
            } else {
                if (--remaining < 0) return true
                if (block is Block.Paragraph) for (span in block.spans) {
                    if (span.math != null && --equations < 0) return true
                    // This level's inline images already have rows below their paragraphs.
                    if (nested && inlineImages && span.image != null && --remaining < 0) return true
                }
            }
        }
        return false
    }
    return exceeds(rows, false)
}

/** Plan rows at this level only. Quotes and list items keep their own indentation,
 * and a spoiler's body isn't inspected or composed until the reader opens it. */
internal fun bodyLayout(blocks: List<Block>, readOnly: Boolean, images: Boolean): BodyLayout {
    var equations = 0
    val rows = buildList<Block> {
        for (block in blocks) when (block) {
            is Block.LinkPreview -> if (!readOnly) add(block)
            is Block.ImagePreview -> if (images) add(block)
            is Block.Paragraph -> {
                add(block)
                for (span in block.spans) {
                    if (span.math != null) equations++
                    // Live uploads already have separate rows. Legacy inline images
                    // also follow their paragraph and must be independently lazy.
                    if (!readOnly && images) span.image?.let { add(Block.ImagePreview(it)) }
                }
            }
            else -> add(block)
        }
    }
    if (equations <= EAGER_LIMIT) return BodyLayout(rows, manyRows(rows, !readOnly && images), equations > 0)

    // All 256 equations can occur in a single paragraph. Break only between
    // complete runs, keeping headings, links, highlights and source text intact.
    val sections = buildList<Block> {
        for (row in rows) {
            if (row !is Block.Paragraph) {
                add(row)
                continue
            }
            var start = 0
            var count = 0
            for ((index, span) in row.spans.withIndex()) {
                if (span.math == null) continue
                if (count == EQUATIONS_PER_ROW) {
                    add(row.copy(spans = row.spans.subList(start, index)))
                    start = index
                    count = 0
                }
                count++
            }
            add(if (start == 0) row else row.copy(spans = row.spans.subList(start, row.spans.size)))
        }
    }
    return BodyLayout(sections, paged = true, hasMath = true)
}
