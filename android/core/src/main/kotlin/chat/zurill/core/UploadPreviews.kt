package chat.zurill.core

// The organization's display name can differ from its verified HTTPS authority.
val ChatClient.uploadHost get() = webOrigin.removePrefix("https://")

/** Use only the original link for file identity. An img src can name a spinner, a proxy,
 * or an unrelated file. It can supply a thumbnail only after matching the upload. */
fun previewUpload(href: String, organization: String): Attachment? {
    if (href.length > 4096) return null
    val file = uploadLink(href, organization) ?: return null
    if (file.url.length > 4096) return null
    return file.takeIf { it.isImage || it.isVideo || it.name.endsWith(".svg", ignoreCase = true) }
}

/** A presentation copy for live rows. Keep the server's text, gallery, print and
 * offline representations independent of automatic original-image loading. */
fun MessageBody.liveBlocks(organization: String): List<Block> =
    if (allowUploadPreviews) UploadPreviews(organization).section(blocks) else blocks

/** Only this filtered copy may opt a review into original downloads. A null result
 * means render the original text with all media disabled, including embedded images. */
fun MessageBody.uploadReviewBlocks(organization: String): List<Block>? =
    if (allowUploadPreviews) UploadPreviews(organization, uploadsOnly = true).section(blocks) else null

/** Local, untrusted text gets a separate list of explicit choices. Never expose a
 * spoiler's files or pass any source, link, thumbnail or label to a download client. */
fun MessageBody.reviewUploadChoices(organization: String): List<Attachment> =
    uploadReviewBlocks(organization)?.visibleLinks {}.orEmpty().asSequence()
        .mapNotNull { previewUpload(it, organization) }.filterNot { it.isVideo }
        .distinctBy { it.url }.take(MESSAGE_IMAGE_LIMIT).toList()

private class UploadPreviews(val organization: String, val uploadsOnly: Boolean = false) {
    private val shown = mutableSetOf<String>()
    private var remaining = MESSAGE_IMAGE_LIMIT

    // Reviews opt in to uploaded images only. Video stills and playback belong to live rows.
    private fun upload(href: String) = previewUpload(href, organization)?.takeUnless { uploadsOnly && it.isVideo }

    // A spoiler owns its own metadata. Its previews stay inside the expandable body,
    // but even if every spoiler is open the entire row has a single image budget.
    fun section(blocks: List<Block>): List<Block> {
        val metadata = mutableMapOf<String, InlineImage>()
        blocks.visibleLinks { image ->
            if (image.src.isBlank()) return@visibleLinks
            val file = upload(image.original) ?: return@visibleLinks
            if (file.isVideo) {
                if (Thumbnail.video(image, organization) != null) metadata[file.url] = image
                return@visibleLinks
            }
            val previous = metadata[file.url]
            if (previous == null || Thumbnail.from(image, organization) != null ||
                image.pending && Thumbnail.from(previous, organization) == null) metadata[file.url] = image
        }

        fun preview(run: Run): InlineImage? {
            if (remaining == 0) return null
            val file = run.href?.let(::upload)
            if (file == null) return linked(run.image)
            if (!shown.add(file.url)) return null
            remaining--
            return metadata[file.url] ?: InlineImage(file.url, "", null)
        }

        var spoilers = false
        fun visit(items: List<Block>): List<Block> = buildList {
            for (block in items) when (block) {
                is Block.Paragraph -> {
                    // Insert previews before the next hard break, even in a long single
                    // paragraph. Preserve formatting and search highlights across runs.
                    var start = 0
                    var line = 0
                    val spans = block.spans.toMutableList()
                    val images = mutableListOf<InlineImage>()
                    for (end in 0..spans.size) {
                        if (end < spans.size && spans[end].text != "\n") continue
                        val raw = standalone(spans.subList(line, end))
                        for (i in line until end) {
                            val span = spans[i]
                            val link = if (raw != null && span.text.isNotBlank()) span.copy(href = raw) else span
                            if (raw == null || images.isEmpty()) preview(link)?.let(images::add)
                            spans[i] = if (link.image == null) link else link.copy(image = null)
                        }
                        if (images.isNotEmpty() || end == spans.size) {
                            if (end > start) add(block.copy(spans = spans.subList(start, end).toList()))
                            for (image in images) add(Block.ImagePreview(image))
                            images.clear()
                            start = end + 1
                        }
                        line = end + 1
                    }
                }
                is Block.ImagePreview -> {
                    // A named upload's thumbnail has already been paired with its text.
                    if (previewUpload(block.image.original, organization) == null && linked(block.image) != null) add(block)
                }
                is Block.LinkPreview -> {
                    if (block.thumbnail.isBlank()) add(block)
                    else if (uploadsOnly || remaining == 0) add(block.copy(thumbnail = ""))
                    else { remaining--; add(block) }
                }
                is Block.Table -> {
                    add(block)
                    for (row in block.rows) for (cell in row) for (run in cell.spans)
                        preview(run)?.let { add(Block.ImagePreview(it)) }
                }
                is Block.Item -> add(block.copy(body = visit(block.body)))
                is Block.Quote -> add(block.copy(body = visit(block.body)))
                is Block.Spoiler -> { spoilers = true; add(block) }
                else -> add(block)
            }
        }
        val visible = visit(blocks)
        // A closed spoiler must not crowd out a later visible link to the same file.
        return if (spoilers) fillSpoilers(visible) else visible
    }

    private fun fillSpoilers(blocks: List<Block>): List<Block> = blocks.map { block ->
        when (block) {
            is Block.Spoiler -> block.copy(body = section(block.body))
            is Block.Item -> block.copy(body = fillSpoilers(block.body))
            is Block.Quote -> block.copy(body = fillSpoilers(block.body))
            else -> block
        }
    }

    private fun linked(image: InlineImage?): InlineImage? {
        if (uploadsOnly || remaining == 0 || image == null || image.src.isBlank()) return null
        if (LinkedMedia.from(image, organization) == null && LinkedGif.from(image, organization) == null) return null
        remaining--
        return image
    }

    private fun standalone(line: List<Run>): String? {
        if (line.isEmpty() || line.any { it.href != null || it.code || it.mention != null || it.image != null }) return null
        val text = line.joinToString("") { it.text }.trim()
        if (text.any { it.isWhitespace() } || upload(text) == null) return null
        return text
    }
}
