package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class LinkedMediaTest {
    private val organization = "office.example.org:8443"
    private val image = "https://media.example.org/spacing.png?size=2&v=1"
    private val prefix = "/external_content/" + "a".repeat(40) + "/"
    private fun proxy(url: String) = prefix + url.encodeToByteArray().toHexString()

    @Test fun `only exact same-origin Camo paths for the linked image are usable`() {
        val path = proxy(image)
        fun media(src: String) = LinkedMedia.from(InlineImage(image, src, null), organization)
        assertEquals(path, media(path)?.path)
        assertEquals(path, media("https://$organization$path")?.path)
        for (src in listOf(image, "", "//$organization$path", "http://$organization$path", "https://office.example.org$path",
                "https://other.example.org$path", "https://user@$organization$path", "https://$organization@other.example.org$path",
                "https://$organization/../$path", "$path?key=x", "$path#hash", "$path/", path.dropLast(1), path + "00",
                proxy(image + "2"), path.replace("/external_content/", "/external_content/%2e%2e/"),
                path.replace("aaa", "zz"), "/user_uploads/1/spacing.png")) assertNull(src, media(src))
        assertNull(LinkedMedia.from(InlineImage(image, path, null, pending = true), organization))
        val html = """<div class="message_inline_image"><a href="${image.replace("&", "&amp;")}"><img src="$path"></a></div>"""
        val span = (MessageBody(html).blocks.single() as Block.Paragraph).spans.single()
        assertEquals(image, span.href)
        assertEquals(LinkedMedia.Kind.Image, LinkedMedia.from(span.image!!, organization)?.kind)
        assertNull(Thumbnail.from(span.image!!, organization))
    }

    @Test fun `only video cards allow a separate thumbnail URL and hidden cards leave their original links`() {
        val href = "https://video.example.org/watch/123"
        val path = proxy("https://cdn.example.org/thumbnail.jpg")
        val html = """<div class="youtube-video message_inline_image"><a href="$href" data-id="123"><img src="$path"></a></div>"""
        val card = MessageBody(html).blocks.single() as Block.LinkPreview
        val thumbnail = requireNotNull(LinkedMedia.from(card, organization))
        assertEquals(LinkedMedia.Kind.VideoThumbnail, thumbnail.kind)
        assertEquals(href, thumbnail.href)
        assertEquals(path, thumbnail.path)
        assertNull(LinkedMedia.from(card.copy(video = false), organization))
        assertNull(LinkedMedia.from(card.copy(thumbnail = "https://cdn.example.org/thumbnail.jpg"), organization))
        assertNull(LinkedMedia.from(card.copy(thumbnail = prefix + "ff"), organization))
        for (bad in listOf("//host/img", "http:opaque", "data:image/png;base64,abc", "https://user:pass@host/img",
                "file:///img", "https://host:99999/i", "https://host/%00", "https://host/" + "x".repeat(2048))) {
            assertNull(LinkedMedia.from(card.copy(href = bad), organization))
            assertNull(LinkedMedia.from(card.copy(thumbnail = proxy(bad)), organization))
        }
        val hidden = MessageBody(html, hidePreviews = true)
        assertEquals(href, (hidden.blocks.single() as Block.Paragraph).spans.single().href)
        assertNull(LinkedMedia.from(MessageBody(html, hideImages = true).blocks.single() as Block.LinkPreview, organization))
    }

    @Test fun `video sources share the image budget and stay inside their spoiler`() {
        val href = "https://media.example.org/clip.mp4"
        val video = """<div class="message_inline_image message_inline_video"><a href="$href"><video preload="metadata" src="${proxy(href)}"></video></a></div>"""
        val body = MessageBody("""<div class="spoiler-block"><div class="spoiler-header">Details</div>
            <div class="spoiler-content" aria-hidden="true">$video</div></div>""")
        assertEquals("Details", body.preview)
        assertTrue(body.visibleLinks().isEmpty())
        val paragraph = (body.blocks.single() as Block.Spoiler).body.single() as Block.Paragraph
        val frame = LinkedMedia.from(paragraph.spans.single().image!!, organization)
        assertEquals(LinkedMedia.Kind.VideoFrame, frame?.kind)
        val mix = MessageBody(video.repeat(MESSAGE_IMAGE_LIMIT) + """<div class="message_inline_image"><a href="$image"><img src="${proxy(image)}"></a></div>""")
        val spans = mix.blocks.map { (it as Block.Paragraph).spans.single() }
        assertEquals(MESSAGE_IMAGE_LIMIT, spans.count { it.image?.let { row -> LinkedMedia.from(row, organization) } != null })
        assertEquals(image, spans.last().href)
        assertTrue(mix.images(organization).isEmpty())
    }

    @Test fun `live policy and visibility gate requests even when muted text is revealed`() {
        val person = Person(2, "Lee")
        val chat = Conversation.Thread(Channel(20, "design"), "Layout")
        val message = Message(10, person, chat, 1, "", false)
        val state = Workspace(mutesLoaded = true)
        assertTrue(state.canPreviewLinkedMedia(message))
        assertFalse(Workspace().canPreviewLinkedMedia(message))
        assertFalse(state.copy(previews = Change.Previews(false)).canPreviewLinkedMedia(message))
        assertFalse(state.canPreviewLinkedMedia(message.copy(collapsed = true)))
        assertFalse(state.canPreviewLinkedMedia(message.copy(previewsHidden = true)))
        assertFalse(state.copy(mutedUsers = setOf(person.id)).canPreviewLinkedMedia(message))
        val dm = Conversation.Direct.of(listOf(person, Person(3, "Sam")), Person(1, "Alex"))
        assertFalse(state.copy(mutedUsers = setOf(3L)).canPreviewLinkedMedia(message.copy(conversation = dm)))
        val muted = state.copy(subscriptions = mapOf(20L to Subscription(chat.channel, ChannelOptions(muted = true))))
        assertFalse(muted.canPreviewLinkedMedia(message))
        fun setting(value: TopicVisibility) = TopicSettings().apply(listOf(chat.setting(value)))
        assertTrue(muted.copy(topicSettings = setting(TopicVisibility.Followed)).canPreviewLinkedMedia(message))
        assertFalse(state.copy(topicSettings = setting(TopicVisibility.Muted)).canPreviewLinkedMedia(message))
    }
}
