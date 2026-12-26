package chat.zurill.core

import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DownloadsTest {
    @Test fun `sender details honor visibility and only accept the current organization avatar paths`() {
        val me = Person(1, "Alex")
        val person = Person(2, "Maya")
        val chat = Conversation.Direct.of(listOf(me, person), me)
        val path = "/user_avatars/1/maya.png?v=2"
        val message = Message(10, person, chat, 1, "<p>Hello</p>", false, avatar = "https://office.example.org$path")
        val emoji = Emoji("art", "1f3a8")
        val statuses = mapOf(person.id to UserStatus("Drawing", emoji), me.id to UserStatus("Writing", emoji))
        val visible = Workspace(mutesLoaded = true)
        fun details(row: Message, state: Workspace = visible) = state.senderDetails(row, "office.example.org", statuses)
        assertEquals(SenderDetails(path, emoji), details(message))
        assertEquals(SenderDetails(path, emoji), details(message.copy(avatar = path, action = true)))
        assertEquals(SenderDetails(), details(message, Workspace()))
        assertEquals(SenderDetails(), details(message.copy(collapsed = true)))
        val muted = visible.copy(mutedUsers = setOf(person.id))
        assertEquals(SenderDetails(), details(message, muted))
        assertEquals(SenderDetails(), details(message.copy(sender = me), muted))
        val channel = message.copy(conversation = Conversation.Thread(Channel(1, "design"), "Layout"))
        assertEquals(SenderDetails(), details(channel, muted))
        for (unsafe in listOf(null, "https://office.example.org.evil.test$path", "https://other.example.org$path",
                "http://office.example.org$path", "//office.example.org$path", "$path&extra=1", "$path#other",
                "/user_avatars/1/%2e%2e/avatar.png", "/user_uploads/1/a.png", "/user_avatars/1/emoji/images/test.png")) {
            assertEquals(SenderDetails(emoji = emoji), details(message.copy(avatar = unsafe)))
        }
    }

    @Test fun `small pictures share loading and decoding per account and cancel after the last row leaves`() = runTest {
        val paths = mutableListOf<String>()
        var decodes = 0
        var cancelled = 0
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) = error("not a file")
            override suspend fun downloadAvatar(url: String, output: OutputStream) {
                paths += url
                try { delay(100) } catch (e: CancellationException) { cancelled++; throw e }
                if (url.endsWith("broken.png")) throw ChatFailure(Problem.Network)
                output.write(42)
            }
        }
        fun account() = Downloads(source, this).smallImages { bytes -> decodes++; bytes.single().toInt() }
        val pictures = account()
        val path = "/user_avatars/1/maya.png?v=1"
        val first = launch { pictures.image(path) }
        val second = async { pictures.image(path) }
        delay(10)
        first.cancelAndJoin()
        assertEquals(42, second.await())
        assertEquals(42, pictures.image(path))
        assertEquals(listOf(path), paths)
        assertEquals(1, decodes)
        assertEquals(0, cancelled)
        assertEquals(42, account().image(path))
        assertEquals(2, decodes)
        val next = path.dropLast(1) + "2"
        val offscreen = launch { pictures.image(next) }
        delay(10)
        offscreen.cancelAndJoin()
        delay(1)
        assertEquals(1, cancelled)
        assertNull(pictures.cached(next))
        assertEquals(42, pictures.image(next))
        val broken = "/user_avatars/1/broken.png"
        repeat(3) { assertNull(pictures.image(broken)) }
        assertNull(pictures.image("https://other.example.org$path"))
        val custom = "/user_avatars/1/emoji/images/still/team.png"
        repeat(2) { assertEquals(42, pictures.image(custom)) }
        assertEquals(listOf(path, path, next, next, broken, custom), paths)
    }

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
        assertEquals(1024, playbackLimitMiB)
        var known = true
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                val chunk = ByteArray(64 * 1024)
                val limit = playbackLimitMiB * 1024 * 1024
                if (known) progress(0, limit + 1L)
                repeat(limit / chunk.size) { output.write(chunk) }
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

    @Test fun `manual save keeps streaming beyond the temporary copy limit on the ordinary download client`() = runBlocking {
        val chunk = ByteArray(64 * 1024)
        val total = 1024L * 1024 * 1024 + 1
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
            override suspend fun downloadPreview(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) = error("not a preview")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                progress(0, total)
                repeat((total / chunk.size).toInt()) { output.write(chunk) }
                output.write(1)
                progress(total, total)
            }
        }
        var written = 0L
        val downloads = Downloads(source, this)
        val file = Attachment("movie.mp4", "/user_uploads/1/a/movie.mp4")
        downloads.open(file)
        downloads.save {
            object : OutputStream() {
                override fun write(b: Int) { written++ }
                override fun write(bytes: ByteArray, offset: Int, length: Int) { written += length }
            }
        }
        val result = downloads.panel.first { it?.saving == false }
        assertEquals(DownloadPanel(file, saved = true), result)
        assertEquals(total, written)
    }

    @Test fun `overview only pairs visible uploads with their own thumbnail in the current topic and account`() {
        val sender = Person(2, "Sam")
        val chat = Conversation.Thread(Channel(10, "design"), "")
        val path = "/user_uploads/1/a/photo.png"
        val thumbnail = "/user_uploads/thumbnail/1/a/photo.png/840x560.webp"
        val html = """<p><a href="https://office.example$path">photo</a>
            <a href="/user_uploads/1/a/clip.mp4">video</a><a href="/user_uploads/1/a/notes.pdf">notes</a>
            <a href="https://other.example/user_uploads/1/a/other.png">other</a></p>
            <div class="message_inline_image"><a href="https://office.example$path"><img src="$thumbnail"></a></div>
            <div class="spoiler-block"><div class="spoiler-content"><p><a href="/user_uploads/1/a/secret.jpg">hidden</a></p></div></div>"""
        val photo = Message(10, sender, chat, 1, html, false)
        val state = Workspace(screen = Screen.Thread(chat), mutesLoaded = true, mutedUsers = setOf(3))
        val page = LookupPage(Feed.Results(Search("has:attachment", chat)), messages = listOf(photo,
            photo.copy(id = 11, conversation = chat.copy(topic = "other")),
            photo.copy(id = 12, conversation = chat.copy(channel = Channel(11, "other"))),
            photo.copy(id = 13, sender = Person(3, "Muted")), photo.copy(id = 14, collapsed = true),
            photo.copy(id = 15, widget = MessageWidget(WidgetKind.Poll, "Poll"))))
        val index = GalleryIndex("office.example")
        val items = index.items(page.visible(state))
        assertEquals(listOf("photo.png", "clip.mp4"), items.map { it.file.name })
        assertEquals(thumbnail, Thumbnail.from(requireNotNull(items.first().image), "office.example")?.path)
        assertNull(items.last().image)
        assertNull(index.items(listOf(photo.copy(previewsHidden = true))).first().image)
        assertEquals(listOf("clip.mp4"), GalleryIndex("another.example").items(listOf(photo)).map { it.file.name })
        assertTrue(page.visible(state.copy(mutesLoaded = false)).isEmpty())
        assertTrue(page.visible(state.copy(topicSettings = TopicSettings().apply(listOf(chat.setting(TopicVisibility.Muted))))).isEmpty())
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

    @Test fun `full screen previews stream up to 400 MiB even when the server omits progress`() = runTest {
        val file = Attachment("image.png", "/user_uploads/1/image.png")
        val chunk = ByteArray(64 * 1024)
        val limit = 400 * 1024 * 1024
        var known = false
        var written = 0
        val client = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an attachment")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                if (known) progress(0, limit + 1L)
                repeat(limit / chunk.size) { output.write(chunk); written += chunk.size }
                output.write(1)
            }
        }
        val downloads = Downloads(client, this)
        for (declared in listOf(false, true)) {
            known = declared
            written = 0
            val failure = runCatching { downloads.preview(file, OutputStream.nullOutputStream()) }.exceptionOrNull()
            assertTrue(failure is PreviewLimitExceeded)
            assertEquals(if (known) 0 else limit, written)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `stalled preview downloads and temporary copies stop after a minute`() = runTest {
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream): Unit = awaitCancellation()
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an attachment")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) = error("not saving")
            override suspend fun downloadPreview(path: String, output: OutputStream, progress: (Long, Long?) -> Unit): Unit = awaitCancellation()
            override suspend fun linkedMedia(media: LinkedMedia): ByteArray = awaitCancellation()
            override suspend fun linkedGif(image: LinkedGif): ByteArray = awaitCancellation()
        }
        val downloads = Downloads(source, this)
        val file = Attachment("image.png", "/user_uploads/1/image.png")
        val thumb = Thumbnail.from(InlineImage(file.url, "/user_uploads/thumbnail/1/image.png/840x560.webp", null), "example.org")!!
        val gif = "https://media.tenor.com/a.gif"
        val proxy = "/external_content/" + "a".repeat(40) + "/" + gif.encodeToByteArray().toHexString()
        val image = InlineImage(gif, proxy, null)
        suspend fun timeout(block: suspend () -> Unit) {
            val start = testScheduler.currentTime
            val error = runCatching { block() }.exceptionOrNull()
            assertEquals(Problem.Network, (error as ChatFailure).problem)
            assertEquals(60_000L, testScheduler.currentTime - start)
        }
        timeout { downloads.temporaryCopy(file, OutputStream.nullOutputStream()) }
        timeout { downloads.preview(file, OutputStream.nullOutputStream()) }
        timeout { downloads.thumbnail(thumb) { it } }
        // Fill both slots. A third, queued transfer still has the same deadline.
        val readers = List(3) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                timeout { downloads.linkedMedia(LinkedMedia.from(image, "example.org")!!) {} }
            }
        }
        timeout { downloads.linkedGif(LinkedGif.from(image, "example.org")!!) {} }
        readers.joinAll()
        val start = testScheduler.currentTime
        assertNull(downloads.svgPreviews.image("/user_uploads/1/image.svg"))
        assertEquals(60_000L, testScheduler.currentTime - start)
    }
}
