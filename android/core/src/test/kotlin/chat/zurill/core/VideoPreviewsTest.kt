package chat.zurill.core

import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VideoPreviewsTest {
    private val host = "team.example.org"
    private val path = "/user_uploads/7/ab/demo/clip.mp4"
    private val file = Attachment("clip.mp4", path)
    private val thumb = "/user_uploads/thumbnail/7/ab/demo/clip.mp4/840x560.webp"
    private val chat = Conversation.Thread(Channel(20, "design"), "Motion")
    private val bot = Message(10, Person(7, "Video bot"), chat, 1, "<p>https://$host$path</p>", false)
    private fun previews(html: String) = MessageBody(html).liveBlocks(host).filterIsInstance<Block.ImagePreview>()

    @Test fun `standalone HTTPS uploads from bots and people keep their links and get one preview without metadata`() {
        val state = Workspace(mutesLoaded = true)
        for (row in listOf(bot, bot.copy(sender = Person(3, "Sam")))) {
            assertTrue(state.canPreviewLinkedMedia(row))
            val blocks = row.body.liveBlocks(host)
            val link = (blocks.first() as Block.Paragraph).spans.single()
            assertEquals("https://$host$path", link.href)
            assertEquals(file, uploadLink(requireNotNull(link.href), host))
            assertEquals(InlineImage(path, "", null), (blocks.last() as Block.ImagePreview).image)
            assertTrue(row.body.images(host).isEmpty())
        }
        val split = """<p>https://$host/user_uploads/7/ab/demo/<span class="highlight">clip</span>.mp4</p>"""
        val named = """<p>See <a href="${path.drop(1)}"><em>Walkthrough</em></a> <a href="$path">again</a></p>"""
        val video = """<div class="message_inline_image message_inline_video"><a href="$path"><video src="$path"></video></a></div>"""
        for (html in listOf(split, named, video, named + video + split, "<p>${path.drop(1)}</p>", "<p>$path</p>"))
            assertEquals(path, previews(html).single().image.original)
        for (ext in listOf("MP4", "m4v", "webm", "mov", "mkv", "3gp")) {
            val target = path.replace("mp4", ext)
            assertEquals(target, previews("""<a href="https://$host:443$target?download=1">Clip</a>""").single().image.original)
        }
    }

    @Test fun `video previews require an eligible live message and a visible validated target`() {
        val state = Workspace(mutesLoaded = true)
        assertFalse(state.copy(mutedUsers = setOf(bot.sender.id)).canPreviewLinkedMedia(bot))
        assertFalse(state.copy(previews = Change.Previews(false)).canPreviewLinkedMedia(bot))
        assertFalse(state.canPreviewLinkedMedia(bot.copy(collapsed = true)))
        assertFalse(state.canPreviewLinkedMedia(bot.copy(previewsHidden = true)))
        for (bad in listOf("http://$host$path", "https://elsewhere.example$path", "https://$host:8443$path",
                "https://user@$host$path", "//$host$path", "./${path.drop(1)}", path.replace("demo", "%2e%2e"),
                path.replace("demo", "a%2fb"), "$path.txt", path.replace("mp4", "mp3"))) {
            assertTrue(bad, previews("""<a href="$bad">https://$host$path</a>""").isEmpty())
            assertTrue(bad, previews("<p>$bad</p>").isEmpty())
        }
        assertTrue(previews("<p hidden>$path</p><p><code>$path</code></p><pre>$path</pre>").isEmpty())
        val named = """<p><a href="$path">Clip</a></p>"""
        val spoiler = """<div class="spoiler-block"><div class="spoiler-content">$named</div></div>"""
        assertTrue(previews(spoiler).isEmpty())
        assertEquals(1, previews(spoiler + named).size)
        val review = MessageBody(named + bot.html)
        assertTrue(requireNotNull(review.uploadReviewBlocks(host)).none { it is Block.ImagePreview })
        assertTrue(review.reviewUploadChoices(host).isEmpty())
        val images = (1..MESSAGE_IMAGE_LIMIT).joinToString("") { "<p>/user_uploads/7/ab/$it.png</p>" }
        assertTrue(previews(images + named).none { it.image.original == path })
    }

    @Test fun `only an exact thumbnail of the linked video can supply the still`() {
        fun wrapper(source: String) = """<div class="message_inline_image"><a href="$path"><img src="$source"></a></div>"""
        val other = thumb.replace("clip.mp4", "other.mp4")
        val poster = """<div class="message_inline_image message_inline_video"><a href="$path"><video poster="$thumb" src="$path"></video></a></div>"""
        for (html in listOf(poster, wrapper(thumb.drop(1)), bot.html + wrapper("https://$host$thumb") + wrapper(other))) {
            val image = previews(html).single().image
            assertEquals(thumb, Thumbnail.video(image, host)?.path)
            assertNull(Thumbnail.from(image, host)) // Raster-only consumers such as printing stay separate.
        }
        for (bad in listOf(other, "https://other.example$thumb", path, "$thumb?x", "$thumb.mp4"))
            assertTrue(previews(wrapper(bad)).single().image.src.isEmpty())
    }

    @Test fun `saving a video offline does not enable video previews in saved Markdown`() {
        val saved = bot.offlineAttachments(host).single().copy(saved = OfflineBlob(UUID.randomUUID(), 1), path = null)
        val row = OfflineRow(10, chat.key, "Motion", bot.sender.name, 1, "Clip", false, listOf(saved))
        val offline = OfflineMedia(OfflineCopy(10, listOf(row)), MemoryFiles(), host) { 11 }
        assertNull(offline.image(path))
        assertTrue(offline.markdown("[Clip]($path)").none { it is Block.ImagePreview })
    }

    private class Files : DownloadClient {
        val requests = mutableListOf<String>()
        var fetch: suspend (OutputStream, (Long, Long?) -> Unit) -> Unit = { out, _ -> out.write(42) }
        override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) {
            requests += thumbnail.path
            output.write(7)
        }
        override suspend fun downloadPreview(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
            requests += path
            fetch(output, progress)
        }
        override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) = error("unexpected save")
        override suspend fun downloadAvatar(url: String, output: OutputStream) = error("unexpected avatar")
    }

    @Test fun `thumbnail success skips video and a failed thumbnail falls back to one shared scoped prefix`() = runTest {
        val target = requireNotNull(Thumbnail.video(InlineImage(path, thumb, null), host))
        val files = Files()
        val downloads = Downloads(files, this)
        val cache = mutableMapOf<String, Int>()
        var fail = false
        val frames = downloads.videoPreviews(cache::get, { key, value -> cache[key] = value }) { bytes, thumbnail ->
            if (thumbnail && fail) error("unreadable thumbnail")
            bytes.single().toInt()
        }
        assertEquals(7, frames.frame(file, target))
        assertEquals(listOf(thumb), files.requests)
        cache.clear()
        fail = true
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        files.fetch = { output, _ -> started.complete(Unit); finish.await(); output.write(42) }
        val first = async { frames.frame(file, target) }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { frames.frame(file, null) }
        first.cancelAndJoin()
        finish.complete(Unit)
        assertEquals(42, second.await())
        assertEquals(42, frames.frame(file, null))
        assertEquals(mapOf(path to 42), cache)
        for (invalid in listOf(file.copy(url = "https://other.example$path"), file.copy(url = path.replace("/7/", "/8/"))))
            assertTrue(runCatching { frames.frame(invalid, target) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf(thumb, thumb, path), files.requests)
    }

    @Test fun `automatic video reads stop at two MiB even for large chunked transfers without progress`() = runTest {
        val files = Files()
        val frames = Downloads(files, this).videoPreviews<Int>({ null }, { _, _ -> }) { bytes, thumbnail ->
            assertFalse(thumbnail)
            assertEquals(12, bytes.first().toInt())
            assertEquals(34, bytes.last().toInt())
            bytes.size
        }
        for (known in listOf(true, false)) {
            files.fetch = { output, progress ->
                if (known) progress(0, 100_000_000L)
                output.write(12)
                output.write(ByteArray(2 * 1024 * 1024) { 34 })
                fail("transfer continued beyond the requested prefix")
            }
            assertEquals(2 * 1024 * 1024, frames.frame(file, null))
        }
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        files.fetch = { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        val row = launch { frames.frame(file, null) }
        started.await()
        row.cancelAndJoin()
        stopped.await()
    }

    @Test fun `an identical upload path in a different workspace cannot join a pending video request`() = runTest {
        val started = CompletableDeferred<Unit>()
        val first = Files().apply { fetch = { _, _ -> started.complete(Unit); awaitCancellation() } }
        val second = Files()
        fun frames(files: Files) = Downloads(files, this).videoPreviews<Int>({ null }, { _, _ -> }) { data, _ -> data.single().toInt() }
        val left = launch { frames(first).frame(file, null) }
        started.await()
        assertEquals(42, frames(second).frame(file, null))
        left.cancelAndJoin()
        assertEquals(listOf(path), first.requests)
        assertEquals(listOf(path), second.requests)
    }

    @Test fun `only explicit inline play starts playback and its request cannot follow gallery navigation`() = runTest {
        val files = Files()
        val downloads = Downloads(files, this)
        val other = Attachment("other.mp4", "/user_uploads/7/ab/other.mp4")
        downloads.playVideo(file)
        assertEquals(DownloadPanel(file, playVideo = true), downloads.panel.value)
        downloads.playbackStarted(file)
        assertEquals(DownloadPanel(file), downloads.panel.value)
        downloads.close()
        downloads.playVideo(file)
        downloads.switchMedia(other)
        assertEquals(DownloadPanel(other), downloads.panel.value)
        downloads.close()
        downloads.open(file)
        assertEquals(DownloadPanel(file), downloads.panel.value)
        assertTrue(files.requests.isEmpty())
    }
}
