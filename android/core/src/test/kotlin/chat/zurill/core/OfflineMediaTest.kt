package chat.zurill.core

import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class OfflineMediaTest {
    private val host = "team.example.org"
    private val gif = "/user_uploads/1/a/Launch%20loop.GIF"
    private val webp = "/user_uploads/1/b/loop.webp"
    private val svg = "/user_uploads/1/c/signal.svg"
    private val chat = Conversation.Thread(Channel(20, "design"), "Motion")
    private val message = Message(10, Person(2, "Sam"), chat, 1, """<p>${gif.drop(1)}<br>
        <a href="https://$host$webp">Timing</a><br><a href="$svg">Signal</a></p>""", false)
    // Like a restored manifest, the original paths are unavailable here.
    private val files = message.offlineAttachments(host).map { it.copy(saved = OfflineBlob(UUID.randomUUID(), 3), path = null) }
    private fun copy(files: List<OfflineAttachment>) = OfflineCopy(10, files.mapIndexed { i, file ->
        OfflineRow(i + 1L, chat.key, "Motion", "Sam", 1, "Review", false, listOf(file))
    })

    @Test fun `saved Markdown places bare and named originals once and ignores labels code and external targets`() {
        val media = OfflineMedia(copy(files), MemoryFiles(), host) { 11 }
        assertEquals(listOf("Launch loop.GIF", "loop.webp", "signal.svg"), files.map { it.name })
        val blocks = media.markdown("""https://$host$gif
            |[Loop](${webp.drop(1)})
            |[Radio signal]($svg)
            |[Again]($gif)
            |[$webp](https://elsewhere.example$webp)
            |`/user_uploads/1/d/example.gif`
        """.trimMargin())
        val previews = blocks.filterIsInstance<Block.ImagePreview>()
        assertEquals(files, previews.map { media.image(it.image.original) })
        assertEquals("Loop", (blocks[2] as Block.Paragraph).spans.single().text)
        assertEquals(files.first(), media.image(gif.drop(1)))
        assertEquals(files.last(), media.image("https://$host:443$svg"))
        val many = (1..301).joinToString("\n") { "/user_uploads/1/a/$it.gif" }
        assertEquals(MESSAGE_IMAGE_LIMIT, media.markdown(many).filterIsInstance<Block.ImagePreview>().size)
    }

    @Test fun `filename alone never resolves a different upload or another account's selection`() = runTest {
        val store = MemoryFiles()
        val selected = files.first()
        store.put(selected.saved!!, byteArrayOf(1, 2, 3))
        val media = OfflineMedia(copy(files), store, host) { 11 }
        assertArrayEquals(byteArrayOf(1, 2, 3), media.read(selected))
        for (link in listOf(gif.replace("/a/", "/b/"), gif.replace("/1/", "/2/"), gif.replace("Launch", "%4Caunch"),
                "https://elsewhere.example$gif", "http://$host$gif", "//$host$gif", "file://$gif", "content://$host$gif",
                gif.replace("/a/", "/%2e%2e/"), gif.replace("/a/", "/a%2fb/"))) assertNull(link, media.image(link))
        val other = OfflineMedia(copy(files.drop(1)), MemoryFiles(), host) { 11 }
        assertNull(other.image(gif))
        assertTrue(runCatching { other.read(selected) }.isFailure)
        assertTrue(runCatching { other.read(files.last()) }.isFailure)
        for (mismatch in listOf(selected.copy(name = "different.gif"), selected.copy(saved = null), selected.copy(fingerprint = "0".repeat(64)))) {
            assertNull(OfflineMedia(copy(listOf(mismatch)), store, host) { 11 }.image(gif))
        }
    }

    @Test fun `only visible upload targets become selections and untrusted names cannot reach export`() {
        val html = """<p><code>$gif</code></p><p><a href="https://other.invalid$svg">$svg</a></p>
            <p><a href="/user_uploads/1/a/fake%E2%80%AEgif.svg">Safe</a></p>
            <div class="spoiler-block"><div class="spoiler-content">${message.html}</div></div>"""
        assertTrue(message.copy(html = html).offlineAttachments(host).isEmpty())
        assertTrue(message.copy(html = "<p>$gif</p>", previewsHidden = true).offlineAttachments(host).isEmpty())
    }

    @Test fun `expiry before or during a read and mismatched byte counts fail closed`() = runTest {
        val file = files.first()
        val store = MemoryFiles()
        val blob = requireNotNull(file.saved)
        store.put(blob, byteArrayOf(1))
        val copy = copy(files)
        val expires = copy.savedAt + OfflineCopy.lifetime
        var now = expires - 1
        val media = OfflineMedia(copy, store, host) { now }
        assertTrue(runCatching { media.read(file) }.isFailure)
        store.put(blob, byteArrayOf(1, 2, 3))
        val crossing = OfflineMedia(copy, store, host) { now++ }
        assertTrue(runCatching { crossing.read(file) }.isFailure)
        assertNull(media.image(gif))
        assertTrue(runCatching { media.read(file) }.isFailure)
    }
}
