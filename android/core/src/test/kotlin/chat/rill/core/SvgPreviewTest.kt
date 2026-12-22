package chat.rill.core

import java.io.OutputStream
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SvgPreviewTest {
    private val still = """<svg width="120px" height="60"><rect width="120" height="60" fill="#fc0"/></svg>"""
    private fun decode(image: String) = Base64.getDecoder().decode(image).decodeToString()

    @Test fun `static drawings remain inert images even when text looks like markup`() {
        val source = still.replace("</svg>", "<text><![CDATA[</img><script>]]> &amp; text</text></svg>")
        val image = svgPreview(source.encodeToByteArray())
        assertNull(image.animation)
        assertEquals(2f, image.ratio, 0f)
        val xml = decode(image.still)
        assertTrue("xmlns=\"http://www.w3.org/2000/svg\"" in xml)
        assertTrue("&lt;/img&gt;&lt;script&gt; &amp; text" in xml)
        assertFalse("<script>" in xml)
    }

    @Test fun `play retains gradients rotation pulses and local motion paths while stop removes all motion`() {
        val source = """<?xml version="1.0"?>
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 300 100">
              <defs><radialGradient id="glow"><stop offset="0" stop-color="orange"/></radialGradient></defs>
              <path id="line" d="M10 10 L80 50" stroke="url(#glow)"/>
              <g><animateTransform attributeName="transform" type="rotate" from="0 50 50" to="360 50 50" dur="3s" repeatCount="indefinite"/>
                <circle r="6"><animate attributeName="opacity" values="0;1;0" begin="-0.5s" dur="1500ms"/>
                  <animateMotion dur="2s"><mpath xlink:href="#line"/></animateMotion></circle>
                <circle r="4"><animateMotion path="M10 30 Q80 100 200 30" rotate="auto" dur="2s"/></circle>
              </g>
            </svg>"""
        val image = svgPreview(source.encodeToByteArray())
        assertEquals(3f, image.ratio, 0f)
        val moving = decode(requireNotNull(image.animation))
        for (element in listOf("animateTransform", "animateMotion", "mpath href=\"#line\"", "animate attributeName=\"opacity\"")) {
            assertTrue("<$element" in moving)
        }
        val fixed = decode(image.still)
        assertTrue("url(#glow)" in fixed && "<circle" in fixed)
        assertFalse("animate" in fixed || "mpath" in fixed)
        assertNull(svgPreview(fixed.encodeToByteArray()).animation)
    }

    @Test fun `reject active content external resources unsafe targets and expensive drawings`() {
        val unsafe = listOf(
            "<script/>", "<foreignObject/>", "<image href='data:image/png;base64,AA=='/>", "<use href='#loop'/>",
            "<a href='https://outside.invalid/'/>", "<style>@import 'outside.css';</style>", "<path onload='start()'/>",
            "<circle fill='url(https://outside.invalid/p)'/>", "<path stroke='u&#114;l(path)'/>", "<g xml:base='file:///tmp/'/>",
            "<g style='fill:url(external)'/>", "<svg/>", "<filter/>", "<set attributeName='href' to='#a'/>",
            "<animate attributeName='href' dur='3s' to='target'/>", "<animate attributeName='fill' dur='3s' values='red;url(image)'/>",
            "<animateMotion dur='2s'><mpath href='https://outside.invalid/x#path'/></animateMotion>",
            "<animateMotion dur='2s'><mpath href='#missing'/></animateMotion>",
            "<animate attributeName='opacity' begin='click' dur='1s'/>", "<animate attributeName='opacity' dur='1ms'/>",
            "<animate attributeName='opacity' dur='1s'/>".repeat(17), "<circle/>".repeat(769), "<g>".repeat(24) + "</g>".repeat(24),
        ).map { still.replace("</svg>", "$it</svg>") } + listOf(
            "<!DOCTYPE svg SYSTEM 'https://outside.invalid/file'>$still", "<?xml-stylesheet href='file:///external'?>$still",
            "<html>$still</html>", still.replace("120px", "999999"), still.dropLast(1), " ".repeat(svgByteLimit) + still,
        )
        for ((index, source) in unsafe.withIndex()) {
            assertTrue("case $index", runCatching { svgPreview(source.encodeToByteArray()) }.isFailure)
        }
    }

    @Test fun `only canonical upload paths transfer with bounded bytes shared readers and cancellation`() = runTest {
        val paths = mutableListOf<String>()
        val cancelled = CompletableDeferred<Unit>()
        var exceededLimit = false
        val source = object : DownloadClient {
            override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = error("not a thumbnail")
            override suspend fun downloadAvatar(url: String, output: OutputStream) = error("not an avatar")
            override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
                paths += path
                when (path.substringAfterLast('/')) {
                    "cancel.svg" -> try { awaitCancellation() } finally { cancelled.complete(Unit) }
                    "known.svg" -> {
                        progress(0, svgByteLimit + 1L)
                        exceededLimit = true
                    }
                    "unknown.svg" -> {
                        output.write(ByteArray(svgByteLimit) { 32 })
                        output.write(32)
                        exceededLimit = true
                    }
                }
                delay(50)
                output.write(still.encodeToByteArray())
            }
        }
        val cache = Downloads(source, this).svgPreviews
        val dir = "/user_uploads/1/a/"
        val path = dir + "icon.SVG"
        for (invalid in listOf("https://outside.invalid$path", "//$path", dir + "%2e%2e/icon.svg", dir + "icon.png", "$path?key=x")) {
            assertNull(cache.image(invalid))
        }
        assertTrue(paths.isEmpty())
        val first = launch { cache.image(path) }
        val second = async { cache.image(path) }
        delay(1)
        first.cancelAndJoin()
        assertSame(requireNotNull(second.await()), cache.image(path))
        assertEquals(listOf(path), paths)
        assertNotNull(Downloads(source, this).svgPreviews.image(path.drop(1)))
        assertEquals(listOf(path, path), paths)
        val last = launch { cache.image(dir + "cancel.svg") }
        delay(1)
        last.cancelAndJoin()
        cancelled.await()
        assertNull(cache.cached(dir + "cancel.svg"))
        for (name in listOf("known.svg", "unknown.svg")) assertNull(cache.image(dir + name))
        assertFalse(exceededLimit)
    }
}
