package chat.rill.core

import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DownloadsTest {
    @Test fun `pending previews stop on cancellation and never fall back to original bytes on timeout`() = runTest {
        var probes = 0
        var transfers = 0
        var ready = false
        val source = object : DownloadClient {
            override suspend fun thumbnailReady(thumbnail: Thumbnail): Boolean { probes++; return ready }
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) { transfers++; output.write(42) }
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) = error("unexpected original")
        }
        val downloads = Downloads(source, this)
        val image = Thumbnail.from(InlineImage("/user_uploads/1/a/photo.png", "/spinner", null, true), "example.org", "840x560.webp")!!
        val visible = launch { downloads.thumbnail(image) { it } }
        delay(1000)
        visible.cancelAndJoin()
        assertEquals(1, probes)
        val failure = runCatching { downloads.thumbnail(image) { it } }.exceptionOrNull()
        assertTrue(failure is ChatFailure)
        assertEquals(5, probes)
        assertEquals(0, transfers)
        ready = true
        assertEquals(42, downloads.thumbnail(image) { it.single().toInt() })
        assertEquals(1, transfers)
    }

    @Test fun `gallery includes uploaded videos but audio stays separate and image search is precise`() {
        val chat = Conversation.Thread(Channel(1, "design"), "Layout")
        val html = """<p><audio src="/user_uploads/1/a/audio.MP3" title="Audio"></audio></p>
            <div class="message_inline_image message_inline_video"><a href="/user_uploads/1/a/clip.mp4"><video src="/user_uploads/1/a/clip.mp4"></video></a></div>
            <p><a href="/user_uploads/1/a/clip.mp4">Clip</a><a href="https://other.example.org/user_uploads/1/a/movie.mp4">Other</a></p>"""
        val message = Message(10, Person(2, "Sam"), chat, 1, html, false)
        val body = message.body
        assertTrue(uploadLink((body.blocks.first() as Block.Paragraph).spans.single().href!!, "example.org")!!.isAudio)
        assertTrue(body.images("example.org").isEmpty())
        assertEquals("clip.mp4", Workspace(messages = listOf(message)).gallery("example.org").single().name)
    }

    @Test fun `temporary files enforce the same byte limit for playback and sharing with or without a declared length`() = runTest {
        var known = true
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                val chunk = ByteArray(1024 * 1024)
                if (known) progress(0, playbackLimitMiB * chunk.size.toLong() + 1)
                repeat(playbackLimitMiB) { output.write(chunk) }
                output.write(1)
            }
        }
        val downloads = Downloads(source, this)
        for (name in listOf("movie.mp4", "photo.png", "report.pdf")) for (size in listOf(true, false)) {
            val file = Attachment(name, "/user_uploads/1/a/$name")
            known = size
            var written = 0
            val sink = object : OutputStream() {
                override fun write(b: Int) { written++ }
                override fun write(bytes: ByteArray, offset: Int, length: Int) { written += length }
            }
            val error = runCatching { downloads.temporaryCopy(file, sink) }.exceptionOrNull()
            assertTrue(error is PreviewLimitExceeded)
            assertEquals(if (known) 0 else playbackLimitMiB * 1024 * 1024, written)
        }
        val external = Attachment("notes.txt", "https://elsewhere.example.org/user_uploads/1/a/notes.txt")
        val error = runCatching { downloads.temporaryCopy(external, OutputStream.nullOutputStream()) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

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
        val lookup = LookupPage(Feed.Results(Search("has:image")), messages = listOf(
            message.copy(id = 4, html = image("reference.png")), state.messages.last()))
        assertEquals("reference.png", state.copy(mutesLoaded = true).gallery("example.org", lookup).single().name)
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
