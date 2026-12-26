package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class ReviewUploadsTest {
    private val host = "team.example.org:8443"
    private val gif = "/user_uploads/7/abc/Welcome%20loop.GIF"
    private val art = "/user_uploads/7/def/diagram.svg"
    private val webp = "/user_uploads/7/abc/motion.webp"
    private fun local(text: String) = MessageBody(localMarkdown(text, imagePreviews = false))

    @Test fun `local review preserves exact targets and labels and groups slash variants by upload`() {
        val absolute = "https://$host$webp?v=1&mode=play#first"
        val source = "![Launch](${gif.drop(1)})\n[Again]($gif)\n![Motion]($absolute \"Animation\")\nSee ${art.drop(1)}"
        for (images in listOf(false, true)) {
            val body = MessageBody(localMarkdown(source, imagePreviews = images))
            assertEquals("Launch Again Motion See ${art.drop(1)}", body.preview)
            val runs = body.previewRuns.filter { it.href != null }
            assertEquals(listOf(gif.drop(1), gif, absolute, art.drop(1)), runs.map { it.href })
            val blocks = requireNotNull(body.uploadReviewBlocks(host))
            val files = blocks.filterIsInstance<Block.ImagePreview>().map { previewUpload(it.image.original, host)?.url }
            assertEquals(listOf(gif, webp, art), files)
            assertEquals(files, body.reviewUploadChoices(host).map { it.url })
            assertEquals(runs.map { it.href }, blocks.summaryRuns().mapNotNull { it.href })
        }
    }

    @Test fun `server reviews pair only matching upload thumbnails and never enable providers or proxy media`() {
        val external = "https://media.tenor.com/a/loop.gif"
        val proxy = "/external_content/" + "a".repeat(40) + "/" + external.encodeToByteArray().toHexString()
        val thumb = "/user_uploads/thumbnail/${gif.removePrefix("/user_uploads/")}/840x560.webp"
        val html = """<p><img class="inline-image" data-original-src="$external" src="$external"></p>
            <div class="embed-video message_inline_image"><a href="$external"><img src="$proxy"></a></div>
            <p><a href="https://$host$gif">Launch</a> <a href="$art">Art</a></p>
            <div class="message_inline_image"><a href="https://$host$gif"><img data-animated="true" src="$thumb"></a></div>
            <p><a href="$webp">Next</a> <a href="https://elsewhere.example.org$art">$gif</a></p>"""
        val body = MessageBody(html)
        val blocks = requireNotNull(body.uploadReviewBlocks(host))
        val images = blocks.filterIsInstance<Block.ImagePreview>().map { it.image }
        assertEquals(listOf(gif, art, webp), images.map { previewUpload(it.original, host)?.url })
        assertTrue(images.first().animated)
        assertEquals(thumb, Thumbnail.from(images.first(), host)?.path)
        assertTrue(images.drop(1).all { it.src.isEmpty() })
        assertTrue(blocks.filterIsInstance<Block.LinkPreview>().single().thumbnail.isEmpty())
        assertTrue(blocks.summaryRuns().none { it.image != null })
        assertTrue(body.blocks.filterIsInstance<Block.LinkPreview>().single().thumbnail.isNotEmpty())
        for (hidden in listOf(MessageBody(html, hideImages = true), MessageBody(html, hidePreviews = true))) {
            assertNull(hidden.uploadReviewBlocks(host))
            assertTrue(hidden.reviewUploadChoices(host).isEmpty())
        }
    }

    @Test fun `writer choices exclude hidden code forged links and other origins even when the displayed text matches`() {
        val text = """![Other](https://other.example.org$art)
            |[$webp](https://outside.example.org/a)
            |![wrong port](https://team.example.org$webp)
            |![nested](user_uploads/7/%252e%252e/bad.png)
            |`![literal]($art)`
            |```spoiler hidden
            |[Secret]($art)
            |```
            |> ![First](https://$host$gif)
            |> ${gif.drop(1)}
            |```
            |$webp
            |```
            |[file](user_uploads/7/doc.pdf)""".trimMargin()
        val body = local(text)
        assertEquals(listOf(Attachment("Welcome loop.GIF", gif)), body.reviewUploadChoices(host))
        assertTrue(body.previewRuns.none { it.image != null })
        assertTrue(local("https://$host$gif").reviewUploadChoices("elsewhere.example.org").isEmpty())
        val many = (1..301).joinToString("\n") { "![](user_uploads/7/$it.png)" }
        assertEquals((1..300).map { "$it.png" }, local(many).reviewUploadChoices(host).map { it.name })
    }

    @Test fun `a closed spoiler cannot expose a writer choice or take a visible preview slot`() {
        val hidden = "```spoiler Details\n![Drawing]($art)\n```"
        val body = local("$hidden\nhttps://$host$webp\n[$gif]($webp)")
        val blocks = requireNotNull(body.uploadReviewBlocks(host))
        val spoiler = blocks.filterIsInstance<Block.Spoiler>().single()
        assertEquals(art, spoiler.body.filterIsInstance<Block.ImagePreview>().single().image.original)
        assertEquals(webp, blocks.filterIsInstance<Block.ImagePreview>().single().image.original)
        assertEquals(listOf(webp), body.reviewUploadChoices(host).map { it.url })
        val full = local(hidden + (1..MESSAGE_IMAGE_LIMIT).joinToString("") { "\n/user_uploads/7/$it.gif" })
        val limited = requireNotNull(full.uploadReviewBlocks(host))
        assertEquals(MESSAGE_IMAGE_LIMIT, limited.filterIsInstance<Block.ImagePreview>().size)
        assertTrue(limited.filterIsInstance<Block.Spoiler>().single().body.none { it is Block.ImagePreview })
    }

    @Test fun `forward and report snapshots lose previews when the source is hidden changed or gone`() {
        val chat = Conversation.Thread(Channel(7, "design"), "Layout")
        val row = Message(10, Person(2, "Sam"), chat, 1, "<p>$gif</p>", false)
        val state = Workspace(messages = listOf(row), mutesLoaded = true)
        assertTrue(state.canPreviewReview(row.copy(unread = true)))
        assertFalse(state.copy(mutedUsers = setOf(2L)).canPreviewReview(row))
        assertFalse(state.copy(messages = emptyList()).canPreviewReview(row))
        for (change in listOf(row.copy(previewsHidden = true), row.copy(collapsed = true), row.copy(html = "<p>$art</p>"),
                row.copy(conversation = chat.copy(topic = "Review")), row.copy(match = SearchMatch("<p>$art</p>", null)))) {
            assertFalse(state.copy(messages = listOf(change)).canPreviewReview(row))
            assertFalse(state.canPreviewReview(change))
        }
    }

    @Test fun `draft eligibility follows the current destination and account even without a sender`() {
        val state = Workspace(mutesLoaded = true)
        val chat = Conversation.Thread(Channel(7, "design"), "Layout")
        val dm = Conversation.Direct.of(listOf(Person(2, "Sam"), Person(3, "Lee")), Person(1, "Alex"))
        assertTrue(state.canPreviewUploads(null))
        assertFalse(Workspace().canPreviewUploads(null))
        assertFalse(state.copy(previews = Change.Previews(false)).canPreviewUploads(chat))
        assertFalse(state.copy(mutedUsers = setOf(3L)).canPreviewUploads(dm))
        val muted = state.copy(subscriptions = mapOf(7L to Subscription(chat.channel, ChannelOptions(muted = true))))
        assertFalse(muted.canPreviewUploads(chat))
        val followed = TopicSettings().apply(listOf(chat.setting(TopicVisibility.Followed)))
        assertTrue(muted.copy(topicSettings = followed).canPreviewUploads(chat))
    }
}
