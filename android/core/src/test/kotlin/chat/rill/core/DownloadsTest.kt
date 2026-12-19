package chat.rill.core

import java.io.OutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DownloadsTest {
    @Test fun `gallery deduplicates visible upload links and excludes hidden media`() {
        val sender = Person(2, "Maya")
        val chat = Conversation.Thread(Channel(1, "design"), "Layout")
        fun image(name: String) = """<p><a href="/user_uploads/1/a/$name">photo</a></p>"""
        val message = Message(1, sender, chat, 1, image("first.PNG") + image("first.PNG") +
            """<div class="spoiler-block"><div class="spoiler-content">${image("secret.jpg")}</div></div>""" +
            "<blockquote>${image("next.webp")}</blockquote>" + image("notes.txt"), false)
        val state = Workspace(messages = listOf(message, message.copy(id = 2, collapsed = true, html = image("hidden.jpg")),
            message.copy(id = 3, sender = Person(3, "Sam"), html = image("muted.png"))), mutedUsers = setOf(3))
        assertEquals(listOf("first.PNG", "next.webp"), state.gallery("example.org").map { it.name })
    }

    @Test fun `an unknown-size preview stops at the limit even when the server omits progress`() = runTest {
        var written = 0
        val client = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an attachment")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                val chunk = ByteArray(1024 * 1024)
                repeat(12) { output.write(chunk); written++ }
            }
        }
        val downloads = Downloads(client, this)
        val failure = runCatching { downloads.preview(Attachment("image.png", "/user_uploads/1/image.png")) }.exceptionOrNull()
        assertTrue(failure is PreviewLimitExceeded)
        assertEquals(8, written)
    }
}
