package chat.zurill.core

import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class UploadPreviewsTest {
    private val host = "team.example.org"
    private val path = "/user_uploads/7/da/sample/Welcome%20loop.GIF"
    private val thumb = "/user_uploads/thumbnail/7/da/sample/Welcome%20loop.GIF/840x560.webp"
    private fun images(html: String) = MessageBody(html).liveBlocks(host).filterIsInstance<Block.ImagePreview>().map { it.image }

    @Test fun `slashless targets use the same file for preview opening gallery and offline selection`() {
        val href = path.drop(1)
        val file = Attachment("Welcome loop.GIF", path)
        val chat = Conversation.Thread(Channel(20, "design"), "Motion")
        val row = Message(10, Person(2, "Sam"), chat, 1, """<p><a href="$href">Loop</a></p>""", false)
        assertEquals(file, uploadLink(row.body.visibleLinks().single(), host))
        assertEquals(file, uploadPath(href))
        assertEquals(path, images(row.html).single().original)
        assertEquals(file, row.galleryFiles(host).single().file)
        assertEquals(file, Workspace(messages = listOf(row)).gallery(host).single())
        assertEquals(path, row.offlineAttachments(host).single().path)
        assertEquals(row.copy(html = row.html.replace(href, path)).offlineAttachments(host), row.offlineAttachments(host))

        val standalone = MessageBody("<p>$href</p>").liveBlocks(host)
        val run = (standalone.first() as Block.Paragraph).spans.single()
        assertEquals(file, uploadLink(requireNotNull(run.href), host))
        assertEquals(path, (standalone.last() as Block.ImagePreview).image.original)
        assertEquals(path, images("""<p><a href="$href">https://$host/user_uploads/7/a/other.png</a></p>""").single().original)
        assertEquals(path, previewUpload(images("""<img src="$href">""").single().original, host)?.url)
        val svg = "user_uploads/7/da/art.svg"
        assertEquals("/$svg", images("""<p><a href="$svg">Drawing</a></p>""").single().original)
        for (body in listOf(MessageBody(row.html, hideImages = true), MessageBody(row.html, hidePreviews = true)))
            assertSame(body.blocks, body.liveBlocks(host))
        val spoiler = row.copy(html = """<div class="spoiler-block"><div class="spoiler-content">${row.html}</div></div>""")
        assertTrue(images(spoiler.html).isEmpty())
        assertTrue(spoiler.galleryFiles(host).isEmpty())
        assertTrue(spoiler.offlineAttachments(host).isEmpty())
    }

    @Test fun `relative thumbnail sources must match the exact upload and pair across slash variants`() {
        val href = path.drop(1)
        val src = thumb.drop(1)
        val link = """<p><a href="$href">Loop</a></p>"""
        val wrapper = """<div class="message_inline_image"><a href="$path"><img src="$src" data-animated="true"></a></div>"""
        val body = MessageBody(link + wrapper)
        assertEquals("Loop", body.preview)
        assertEquals(path, body.images(host).single().url)
        val image = body.liveBlocks(host).filterIsInstance<Block.ImagePreview>().single().image
        assertEquals(thumb, Thumbnail.from(image, host)?.path)
        assertEquals(path, Thumbnail.animation(image, host, "840x560-anim.webp")?.file?.url)
        assertEquals(thumb, Thumbnail.from(images(localMarkdown("[Loop]($href)")).single(), host)?.path)
        for (bad in listOf("./$src", "other/$src", "https://outside.example/$src", src.replace("/7/", "/8/")))
            assertNull(Thumbnail.from(image.copy(src = bad), host))
    }

    @Test fun `relative lookalikes and encoded paths never inherit access from an upload label`() {
        val href = path.drop(1)
        for (bad in listOf("./$href", "../$href", "nested/$href", "/nested/$href", "//$path", "//$host$path",
                "https://outside.example/$href", "https://$host/nested/$href", "https://$host@$host/$href",
                "%75ser_uploads/7/a.gif", "user_uploads%2f7/a.gif", "user_uploads/%37/a.gif", "user_uploads/7//a.gif",
                "user_uploads/7/../a.gif", "user_uploads/7/%2e%2e/a.gif", "user_uploads/7/%252e%252e/a.gif",
                "user_uploads/7/a%2fb.gif", "user_uploads/7/%25%32%66/a.gif", "user_uploads/7/a%5cb.gif")) {
            assertNull(bad, uploadLink(bad, host))
            assertNull(bad, uploadPath(bad))
            val html = """<p><a href="$bad">https://$host$path</a></p>"""
            assertTrue(bad, images(html).isEmpty())
            assertTrue(bad, MessageBody(html).images(host).isEmpty())
        }
        for (bad in listOf("$href?query", "$href#fragment", "https://$host$path")) assertNull(bad, uploadPath(bad))
    }

    @Test fun `standalone and named upload links stay by their own lines and retain highlight and styling`() {
        val still = "/user_uploads/7/a/still.png"
        val html = """<p><b>Before</b><br>https://$host/user_uploads/7/da/sample/<span class="highlight">Welcome</span>%20loop.GIF<br>
            Next: <a href="$still"><em>the first frame</em></a><br>After</p>"""
        val body = MessageBody(html)
        val blocks = body.liveBlocks(host)
        assertEquals(5, blocks.size)
        val first = (blocks[0] as Block.Paragraph).spans
        assertTrue(first.first().bold)
        assertEquals("https://$host$path", first.single { it.highlight }.href)
        assertEquals(path, (blocks[1] as Block.ImagePreview).image.original)
        assertTrue((blocks[2] as Block.Paragraph).spans.last().italic)
        assertEquals(still, (blocks[3] as Block.ImagePreview).image.original)
        assertEquals("After", (blocks[4] as Block.Paragraph).spans.single().text)
        assertEquals(1, body.blocks.size)
        assertEquals(path, images("<p>$path</p>").single().original)
        assertEquals(path, images("""<p>/user_<span class="highlight">uploads</span>/7/da/sample/Welcome%20loop.GIF</p>""").single().original)
        assertTrue(images("<p>Some text $path</p><p><code>$path</code></p><pre>https://$host$path</pre>").isEmpty())
    }

    @Test fun `prefer a matching thumbnail over duplicate links, old originals, spinners and unrelated metadata`() {
        val link = """<p><a href="https://$host:443$path">First</a> <a href="$path">Again</a></p>"""
        fun inline(src: String) = """<div class="message_inline_image"><a href="$path"><img data-animated="true" src="$src"></a></div>"""
        val pending = """<img class="inline-image image-loading-placeholder" data-original-src="$path" src="/spinner.svg">"""
        val mixed = link + inline(path) + pending + inline(thumb) + inline(thumb.replace("/7/", "/8/"))
        val chosen = images(mixed).single()
        assertEquals(thumb, Thumbnail.from(chosen, host)?.path)
        assertTrue(chosen.animated)
        assertTrue(images(link + pending).single().pending)
        for (markup in listOf(link, inline(path), inline(""), inline("https://other.example.org$thumb"),
                """<div class="message_inline_image"><img src="$path"></div>""",
                """<p><a href="$path"><img src="$path"></a></p>""",
                """<p><img class="inline-image" alt="Welcome" src="https://$host$path"></p>""")) {
            val image = images(markup).single()
            assertNull(Thumbnail.from(image, host))
            assertEquals(Attachment("Welcome loop.GIF", path), previewUpload(image.original, host))
        }
    }

    @Test fun `only canonical upload targets qualify and SVG stays separate from raster files`() {
        val svg = "/user_uploads/7/da/art.SVG"
        assertFalse(previewUpload(svg, host)!!.isImage)
        assertEquals(svg, images("<p>$svg</p>").single().original)
        assertEquals(svg, images("""<img class="inline-image" data-original-src="$svg" src="$svg">""").single().original)
        assertEquals(svg, images("""<div class="message_inline_image"><a href="$svg"><img src="$svg"></a></div>""").single().original)
        assertEquals(path, previewUpload("https://$host:8443$path", "$host:8443")?.url)
        for (unsafe in listOf("//${host}$path", "//$path", "https://$host:8443$path", "http://$host$path",
                "https://$host.evil.example$path", "https://user@$host$path", "https://$host@other.example$path",
                "/user_uploads/7/../unsafe.jpg", "/user_uploads/7/%2e%2e/unsafe.jpg", "/user_uploads/7/%252f/file.png",
                "/user_uploads/7/bad%5cname.gif", "/user_uploads/7/bad%00name.gif", "/user_uploads/7/a%2Fb.png",
                "/user_uploads/-1/a.png", "/user_uploads/temporary/a.svg", "$path.txt", thumb)) {
            assertNull(unsafe, previewUpload(unsafe, host))
            assertTrue(images("""<p><a href="$unsafe">https://$host$path</a></p>""").isEmpty())
        }
    }

    @Test fun `edits replace the target and hidden text and spoiler metadata cannot trigger a visible preview`() {
        val html = """<p hidden>$path</p><p aria-hidden="true"><a href="$path">Hidden</a></p>
            <div class="spoiler-block"><div class="spoiler-content" aria-hidden="true">
            <p><img class="inline-image" data-original-src="$path" src="$thumb"></p></div></div>"""
        val spoiler = MessageBody(html).liveBlocks(host).single() as Block.Spoiler
        assertEquals(thumb, spoiler.body.filterIsInstance<Block.ImagePreview>().single().image.src)
        assertTrue(images(html).isEmpty())
        val link = """<p><a href="$path">Loop</a></p>"""
        assertTrue(images(link + html).single().src.isEmpty())
        assertTrue(images(html + link).single().src.isEmpty())
        assertTrue(images("""<ul><li hidden>$link</li></ul><div class="message_inline_image"><a hidden href="$path"><img src="$path"></a></div>""").isEmpty())
        for (body in listOf(MessageBody(link, hideImages = true), MessageBody(link, hidePreviews = true)))
            assertSame(body.blocks, body.liveBlocks(host))
        val row = Message(10, Person(2, "Sam"), Conversation.Thread(Channel(20, "design"), "Motion"), 1, link, false)
        val edit = row.copy(html = link.replace("loop.GIF", "still.jpg"), edited = true)
        assertEquals(path, row.body.liveBlocks(host).filterIsInstance<Block.ImagePreview>().single().image.original)
        assertEquals(path.replace("loop.GIF", "still.jpg"), edit.body.liveBlocks(host).filterIsInstance<Block.ImagePreview>().single().image.original)
    }

    @Test fun `proxy cards, SVGs and rasters share 300 slots and keep excess files accessible`() {
        val url = "https://media.example.org/cover.jpg"
        val proxy = "/external_content/" + "a".repeat(40) + "/" + url.encodeToByteArray().toHexString()
        val card = """<div class="embed-video message_inline_image"><a href="https://video.example.org/watch"><img src="$proxy"></a></div>"""
        val links = (1..301).joinToString("") { """<a href="/user_uploads/7/a/$it.png">$it</a><br>""" }
        val blocks = MessageBody(card + "<p>/user_uploads/7/a/art.svg</p><p>$links</p>").liveBlocks(host)
        assertNotNull(LinkedMedia.from(blocks.first() as Block.LinkPreview, host))
        assertEquals(299, blocks.filterIsInstance<Block.ImagePreview>().size)
        assertEquals(302, blocks.filterIsInstance<Block.Paragraph>().flatMap { it.spans }.count { it.href != null })
    }

    private class Files : DownloadClient {
        val requested = mutableListOf<String>()
        var fetch: suspend (OutputStream, (Long, Long?) -> Unit) -> Unit = { out, _ -> out.write(42) }
        var thumb: suspend (OutputStream) -> Unit = { it.write(7) }
        override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) {
            requested += thumbnail.path
            thumb(output)
        }
        override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
            requested += path
            fetch(output, progress)
        }
        override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
    }

    private suspend fun PreviewTransfer.singleByte(): Int {
        val output = PreviewBuffer(1)
        invoke(output)
        return output.toByteArray().single().toInt()
    }

    @Test fun `visible rows share one original and decode until the last reader leaves`() = runTest {
        val files = Files()
        val file = requireNotNull(previewUpload(path, host))
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var decodes = 0
        val images = Downloads(files, this).inlineImages { write, _ -> write.singleByte(); decodes++; Any() }
        files.fetch = { output, _ -> started.complete(Unit); finish.await(); output.write(42) }
        val first = async { images.image(file, null) }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { images.image(file, null) }
        val third = async(start = CoroutineStart.UNDISPATCHED) { images.image(file, null) }
        first.cancelAndJoin()
        finish.complete(Unit)
        assertSame(second.await(), third.await())
        assertEquals(listOf(path), files.requested)
        assertEquals(1, decodes)

        // Without a caller-supplied cache a finished request must release its result.
        val next = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        files.fetch = { _, _ ->
            next.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val row = launch { images.image(file, null) }
        next.await()
        row.cancelAndJoin()
        cancelled.await()
        assertEquals(listOf(path, path), files.requested)
    }

    @Test fun `thumbnail readers share a failure and only eligible rows join the bare original`() = runTest {
        val files = Files()
        val target = requireNotNull(Thumbnail.from(InlineImage(path, thumb, null), host))
        val images = Downloads(files, this).inlineImages { write, _ -> write.singleByte(); Any() }
        val failed = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        files.thumb = { failed.await(); throw ChatFailure(Problem.Server) }
        files.fetch = { output, _ -> started.complete(Unit); finish.await(); output.write(42) }
        val row = async(start = CoroutineStart.UNDISPATCHED) { images.image(target.file, target) }
        val grid = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { images.image(target.file, target, fallback = false) }.exceptionOrNull()
        }
        failed.complete(Unit)
        started.await()
        assertTrue(grid.await() is ChatFailure)
        val bare = async(start = CoroutineStart.UNDISPATCHED) { images.image(target.file, null) }
        finish.complete(Unit)
        assertSame(row.await(), bare.await())
        assertEquals(listOf(thumb, path), files.requested)
    }

    @Test fun `identical thumbnail paths in different workspaces stay independent`() = runTest {
        val target = requireNotNull(Thumbnail.from(InlineImage(path, thumb, null), host))
        val finish = CompletableDeferred<Unit>()
        val first = Files().apply { thumb = { finish.await(); it.write(1) } }
        val second = Files()
        val left = Downloads(first, this).inlineImages { write, _ -> write.singleByte() }
        val right = Downloads(second, this).inlineImages { write, _ -> write.singleByte() }
        val row = async(start = CoroutineStart.UNDISPATCHED) { left.image(target.file, target) }
        assertEquals(7, right.image(target.file, target))
        finish.complete(Unit)
        assertEquals(1, row.await())
    }

    @Test fun `unmarked WebP offers manual playback without probing the original on display`() = runTest {
        val webp = path.replace(".GIF", ".WebP")
        val source = thumb.replace(".GIF", ".WebP")
        fun image(marker: String) = images("""<img class="inline-image" data-original-src="$webp" src="$source" $marker>""").single()
        val unknown = image("")
        val target = requireNotNull(Thumbnail.from(unknown, host))
        assertTrue(target.webPOnDemand(unknown))
        assertFalse(target.webPOnDemand(image("data-animated=\"false\"")))
        assertFalse(target.webPOnDemand(image("data-animated=\"true\"")))
        val gif = InlineImage(path, thumb, null)
        assertFalse(requireNotNull(Thumbnail.from(gif, host)).webPOnDemand(gif))
        val files = Files()
        val cache = mutableMapOf<String, Int>()
        val previews = Downloads(files, this).inlineImages(cache::get, { key, value -> cache[key] = value }) { write, _ ->
            write.singleByte()
        }
        assertEquals(7, previews.image(target.file, target))
        assertEquals(listOf(source), files.requested)
        repeat(2) { assertEquals(42, previews.image(target.file, null)) }
        assertEquals(listOf(source, webp), files.requested)
    }

    @Test fun `download and decode failures try one bounded original with a separate cache key`() = runTest {
        val files = Files()
        val target = Thumbnail.from(InlineImage(path, thumb, null), host)!!
        var reject = false
        val images = Downloads(files, this).inlineImages { write, key ->
            val byte = write.singleByte()
            if (reject && byte == 7) throw IllegalArgumentException()
            key to byte
        }
        assertEquals(thumb to 7, images.image(target.file, target))
        reject = true
        assertEquals(path to 42, images.image(target.file, target))
        files.thumb = { throw ChatFailure(Problem.Server) }
        assertEquals(path to 42, images.image(target.file, target))
        assertEquals(listOf(thumb, thumb, path, thumb, path), files.requested)
        for (file in listOf(target.file.copy(url = "https://other.example.org$path"), target.file.copy(url = "$path.txt"),
                target.file.copy(url = path.replace("/7/", "/8/")))) {
            assertTrue(runCatching { images.image(file, target) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(5, files.requested.size)
    }

    @Test fun `only live rows fall back after thumbnail processing times out`() = runTest {
        val files = Files()
        val target = Thumbnail.from(InlineImage(path, "/spinner.svg", null, pending = true), host, "840x560.webp")!!
        val images = Downloads(files, this).inlineImages { write, key -> key to write.singleByte() }
        val result = images.image(target.file, target)
        assertEquals(path to 42, result)
        assertEquals(listOf(path), files.requested)
    }

    @Test fun `original byte limit applies with and without a size and cancellation never starts a fallback`() = runTest {
        val files = Files()
        val images = Downloads(files, this).inlineImages<Unit> { write, _ -> write(OutputStream.nullOutputStream()) }
        val target = Thumbnail.from(InlineImage(path, thumb, null), host)!!
        val started = CompletableDeferred<Unit>()
        files.thumb = { started.complete(Unit); awaitCancellation() }
        val row = launch { images.image(target.file, target) }
        started.await()
        row.cancelAndJoin()
        assertEquals(listOf(thumb), files.requested)
        val chunk = ByteArray(64 * 1024)
        val limit = 200 * 1024 * 1024
        val chunks = limit / chunk.size
        for (known in listOf(true, false)) {
            var count = 0
            files.fetch = { output, progress ->
                if (known) progress(0, limit + 1L)
                repeat(chunks + 1) { output.write(chunk); count++ }
            }
            val failure = runCatching { images.image(target.file, null) }
            assertTrue(failure.exceptionOrNull() is PreviewLimitExceeded)
            assertEquals(if (known) 0 else chunks, count)
        }
        files.thumb = { output -> repeat(chunks) { output.write(chunk) } }
        images.image(target.file, target, fallback = false)
        files.thumb = { output -> repeat(chunks) { output.write(chunk) }; output.write(1) }
        assertTrue(runCatching { images.image(target.file, target, fallback = false) }.exceptionOrNull() is PreviewLimitExceeded)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a slow thumbnail and its original share one minute and cancel the remaining transfer`() = runTest {
        val files = Files()
        val target = Thumbnail.from(InlineImage(path, thumb, null), host)!!
        val images = Downloads(files, this).inlineImages { write, _ -> write.singleByte() }
        files.thumb = { delay(35_000); throw ChatFailure(Problem.Server) }
        val cancelled = CompletableDeferred<Unit>()
        files.fetch = { _, _ -> try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        val error = runCatching { images.image(target.file, target) }.exceptionOrNull()
        assertEquals(Problem.Network, (error as ChatFailure).problem)
        cancelled.await()
        assertEquals(60_000L, testScheduler.currentTime)
        assertEquals(listOf(thumb, path), files.requested)
        files.fetch = { out, _ -> delay(59_999); out.write(42) }
        assertEquals(42, images.image(target.file, null))
    }
}
