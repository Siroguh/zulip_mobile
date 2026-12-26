package chat.zurill.core

import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SvgPreviewTest {
    private val still = """<svg width="120px" height="60"><rect width="120" height="60" fill="#fc0"/></svg>"""
    private fun decode(image: SvgResource) = image.open().bufferedReader().use { it.readText() }
    private fun translate(values: String) =
        """<animateTransform attributeName="transform" type="translate" dur="24s" repeatCount="indefinite" values="$values"/>"""

    private fun drawing(content: String) = "<svg><rect width='12' height='8'>$content</rect></svg>".encodeToByteArray()
    private fun points(values: String) =
        """<animate attributeName="points" dur="16s" repeatCount="indefinite" values="$values"/>"""

    private fun rejects(content: String) {
        val bytes = "<svg><rect/>$content</svg>".encodeToByteArray()
        assertTrue(bytes.size < svgByteLimit)
        assertTrue(runCatching { svgPreview(bytes) }.isFailure)
    }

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

    @Test fun `play retains two long translations and a growing rectangle while stop restores the drawing`() {
        val first = (0..960).joinToString(";") { "${100 + it % 700}.25 240.50" }
        val second = (0..960).joinToString(";") { "210.75,-${10 + it % 90}.25" }
        val source = """<svg viewBox="0 0 800 400">
            <g>${translate(first)}<circle r="6"/></g>
            <circle r="8">${translate(second)}</circle>
            <rect width="0" height="4">
              <animate attributeName="width" values="0;800" dur="24s" repeatCount="indefinite"/>
              <animate attributeName="height" values="4;8.5;4" dur="24s"/>
            </rect>
        </svg>"""
        val image = svgPreview(source.encodeToByteArray())
        val moving = decode(requireNotNull(image.animation))
        for (values in listOf(first, second, "0;800", "4;8.5;4")) assertTrue("values=\"$values\"" in moving)
        val fixed = decode(image.still)
        assertTrue("<rect width=\"0\" height=\"4\"" in fixed)
        assertFalse("animate" in fixed || "values=" in fixed)
        assertNull(svgPreview(fixed.encodeToByteArray()).animation)
    }

    @Test fun `translation limits count positions per trajectory and across the drawing`() {
        val pairs = "10 2;".repeat(819_199) + "-100000.0 , +.5"
        val singleAxis = "0;".repeat(819_199) + "1"
        val both = translate(pairs) + translate(singleAxis)
        val image = svgPreview(drawing(both))
        val moving = decode(requireNotNull(image.animation))
        assertTrue(pairs in moving && singleAxis in moving)
        assertFalse("animate" in decode(image.still))
        for (content in listOf(translate("$pairs;5 6"), both + translate("0"))) {
            val bytes = drawing(content)
            assertTrue(bytes.size < svgByteLimit)
            assertTrue(runCatching { svgPreview(bytes) }.isFailure)
        }
        val oversized = drawing(translate(pairs).repeat(2))
        assertTrue(oversized.size > svgByteLimit)
        assertTrue(runCatching { svgPreview(oversized) }.isFailure)
    }

    @Test fun `extended values require numeric translations and leave other animation limits intact`() {
        val prefix = "1 2;".repeat(1000)
        for (tail in listOf("", "1,", "1,,2", "1 2 3", "1.2.3", "-.", "NaN", "1e999", "100000.1 0", "0 -100001", "url(#x)")) {
            assertTrue(tail, runCatching { svgPreview(drawing(translate(prefix + tail))) }.isFailure)
        }
        val many = "0;".repeat(3_200) + "1"
        val long = "0;" + " ".repeat(51_200) + "1"
        for (values in listOf(many, long)) {
            val rotation = translate(values).replace("translate", "rotate")
            val opacity = "<animate attributeName='opacity' type='translate' values='$values' dur='24s'/>"
            val width = "<animate attributeName='width' values='$values' dur='24s'/>"
            for (content in listOf(rotation, opacity, width)) {
                assertTrue(runCatching { svgPreview(drawing(content)) }.isFailure)
            }
        }
    }

    @Test fun `animated dimensions accept only bounded nonnegative rectangle values`() {
        for (target in listOf("width", "height")) {
            fun animation(attrs: String) = "<animate attributeName='$target' dur='24s' $attrs/>"
            val valid = animation("values='0;32768'")
            assertNotNull(svgPreview(drawing(valid)).animation)
            val root = still.replace("</svg>", "$valid</svg>")
            assertTrue(runCatching { svgPreview(root.encodeToByteArray()) }.isFailure)
            for (attrs in listOf("values='-1;2'", "values='0;32768.01'", "values='0;1 2'", "values='0;auto'",
                "values='0;url(#x)'", "values='0;;1'", "to='100000'", "values='0;1' by='2'", "values='0;1' additive='sum'")) {
                assertTrue(attrs, runCatching { svgPreview(drawing(animation(attrs))) }.isFailure)
            }
        }
    }

    @Test fun `large drawing plays sampled curves and translations and preserves local groups when stopped`() {
        val positions = (0..160).joinToString(";") { "$it.5 -8" }
        val frames = (0..120).joinToString(";") { frame ->
            (0 until 160).joinToString(" ") { "${100 + it}.5,-${10 + (it + frame) % 80}.5" }
        }
        // 1,834 synthetic elements with 309,760 animated point coordinates.
        val source = buildString {
            append("""<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"
                aria-labelledby="title" aria-describedby="desc" role="img" focusable="false">
                <title id="title">Waves</title><desc id="desc">Motion</desc>
                <defs><g id="marker"><circle r="1"/><path d="M0 0 L2 2"/><ellipse rx="3" ry="2"/></g></defs>""")
            repeat(8) {
                append("<g>${translate(positions)}<use xlink:href='#marker'/></g>")
                append("<polyline points='${frames.substringBefore(';')}'>${points(frames)}</polyline>")
            }
            append("<circle>${translate(positions)}</circle>")
            repeat(1784) { append("<circle cx='$it' r='1'/>") }
            append("</svg>")
        }.padEnd(1_981_561)
        assertEquals(1_981_561, source.length)
        val preview = svgPreview(source.encodeToByteArray())
        val moving = decode(requireNotNull(preview.animation))
        assertEquals(9, Regex("<animateTransform ").findAll(moving).count())
        assertEquals(8, Regex("<animate ").findAll(moving).count())
        assertTrue("values=\"$frames\"" in moving)
        val fixed = decode(preview.still)
        assertEquals(8, Regex("<use href=\"#marker\"").findAll(fixed).count())
        assertTrue("<polyline points=" in fixed && "<g id=\"marker\"" in fixed)
        assertFalse("animate" in fixed || "aria-" in fixed || "xlink" in fixed)
        assertNull(svgPreview(fixed.encodeToByteArray()).animation)
    }

    @Test fun `point animations need complete numeric pairs with the same size on each frame`() {
        val valid = points("0,1 2,3 4,5; 1,2 -3.2,4 5,6")
        assertNotNull(svgPreview(drawing("<polygon>$valid</polygon>")).animation)
        rejects("<rect>$valid</rect>")
        rejects("<polyline>${valid.replace("values=", "by='5' values=")}</polyline>")
        for (bad in listOf("1,2;1,2 3,4", "1,2 3;4,5 6", "0,0;;1,1", "1,,2", "1,2,", "1,NaN", "1,-100001",
            "1,2;url(#x)", "1,2;".repeat(3200) + "1,2", "1,2 ".repeat(4097))) {
            rejects("<polyline>${points(bad)}</polyline>")
        }
        val frame = "1,2 ".repeat(4096)
        val full = "<polyline>${points("$frame;".repeat(199) + frame)}</polyline>"
        assertNotNull(svgPreview(drawing(full)).animation)
        rejects(full + "<polygon>$valid</polygon>")
    }

    @Test fun `use requires a unique flat local group and bounded expansion`() {
        val use = "<use href='#a'/>"
        val group = "<g id='a'><path d='M1 1'/></g>"
        assertTrue("<use href=\"#a\"" in decode(svgPreview(drawing(use + group)).still))
        for (target in listOf("", "<path id='a'/>", group + group, group + "<line id='a'/>", "<g id='a'>$use</g>",
            "<g id='a'><use href='#b'/></g><g id='b'>$use</g>", "<g id='a'><g><circle/></g></g>",
            "<g id='a'><circle>${translate("1 2;3 4")}</circle></g>", "<g id='a'><rect/></g>")) rejects(use + target)
        for (attrs in listOf("href='https://outside.invalid/#a'", "href='data:image/svg+xml,x'", "href='#a' xlink:href='#a'",
            "href='#a' xml:base='https://outside.invalid'", "href='#a' onload='start()'", "href='#a' style='fill:red'")) {
            rejects("$group<use $attrs/>")
        }
        rejects("<g id='a'>${"<circle/>".repeat(400)}</g>" + use.repeat(100))
        rejects("<g id='a'><path d='M0 0 ${"L1 2 ".repeat(14_000)}'/></g>" + use.repeat(100))
    }

    @Test fun `large static and animated drawings respect element attribute depth and output limits`() {
        val motion = "<animate attributeName='opacity' dur='1s' values='${"0;".repeat(3199)}1'/>"
        val source = drawing("<text>雪</text>" + motion + "<animate attributeName='opacity' dur='1s'/>".repeat(799) +
            "<circle/>".repeat(37_596) + "<text>🌊</text>")
        val preview = svgPreview(source)
        val fixed = decode(preview.still)
        assertTrue("雪" in fixed && "🌊" in fixed && "animate" !in fixed)
        assertEquals(fixed, decode(preview.still))
        assertTrue("animate" in decode(requireNotNull(preview.animation)))
        val attrs = (1..64).joinToString(" ") { "aria-a$it='extra'" }
        val deep = "<g>".repeat(93) + "<path $attrs/>" + "</g>".repeat(93)
        assertNull(svgPreview(drawing(deep)).animation)
        rejects("<circle $attrs r='2'/>")
        rejects("<path d='${"0".repeat(1_638_401)}'/>")
        rejects("<text><![CDATA[${"&".repeat(svgByteLimit / 5)}]]></text>")
    }

    @Test fun `workspace cache evicts least recent large drawings before six entries`() = runTest {
        val cache = SmallImages(this, capacity = 6) { path ->
            SvgPreview(ByteArray(if (path == "large") svgByteLimit else 3 * 1024 * 1024), emptyList(), 1f)
        }
        cache.image("first")
        cache.image("second")
        assertNotNull(cache.cached("first"))
        cache.image("large")
        assertNull(cache.cached("second"))
        assertNotNull(cache.cached("first"))
        assertNotNull(cache.cached("large"))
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
            "<animate attributeName='opacity' dur='1s'/>".repeat(801), "<circle/>".repeat(38_399), "<g>".repeat(96) + "</g>".repeat(96),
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
