package chat.zurill.android.workspace

import androidx.compose.ui.graphics.ImageBitmap
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DiagramCacheTest {
    // Cache-only tests below simulate a native rejection followed by a Pele reply.
    private suspend fun DiagramCache.load(key: DiagramKey, decode: suspend (DiagramFiles) -> Drawing,
                                          render: suspend () -> DiagramResult) =
        load(key, decode, native = { null }, render = render)

    private val first = DiagramKey("graph LR; A-->B", false)
    private val second = DiagramKey("graph LR; B-->C", false)
    private val third = DiagramKey("graph LR; C-->D", false)

    private fun files(): DiagramFiles {
        val svg = ByteArrayOutputStream()
        GZIPOutputStream(svg).use { it.write("<svg width='10'></svg>".encodeToByteArray()) }
        return DiagramFiles("AQID\n" + Base64.getEncoder().encodeToString(svg.toByteArray()))
    }

    // Only the allocation size matters to the cache. Avoid Android bitmap allocation in host tests.
    private fun bitmap(side: Int): ImageBitmap {
        val type = ImageBitmap::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.name) {
                "getWidth", "getHeight" -> side
                else -> error(method.name)
            }
        } as ImageBitmap
    }

    private fun drawing(files: DiagramFiles = files(), side: Int = 10) =
        Drawing(bitmap(side), files) { error("unexpected export") }

    private suspend fun DiagramCache.insert(key: DiagramKey, image: Drawing = drawing()): Drawing {
        assertTrue(needsRender(key))
        val result = load(key, { error("unexpected decode") }) { DiagramResult(image) }
        assertSame(image, result.drawing)
        return image
    }

    @Test fun `only a failed native attempt for a visible diagram starts Pele`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val events = mutableListOf<String>()
        val native = drawing()
        val fallback = drawing()
        suspend fun load(key: DiagramKey, preparing: Boolean = false) = cache.load(key,
            { error("unexpected decode") }, native = {
                events += "Merfolk"
                when (key) {
                    first -> native
                    second -> null
                    else -> throw IllegalArgumentException()
                }
            }, preparing = preparing) {
            events += "Pele"
            DiagramResult(fallback)
        }
        assertSame(native, load(first, preparing = true).drawing)
        assertSame(native, load(first).drawing)
        assertNull(load(second, preparing = true).drawing)
        assertNull(load(third, preparing = true).drawing)
        assertEquals(List(3) { "Merfolk" }, events)
        events.clear()
        repeat(2) { assertSame(fallback, load(second).drawing) }
        repeat(2) { assertSame(fallback, load(third).drawing) }
        assertEquals(listOf("Merfolk", "Pele", "Merfolk", "Pele"), events)
        cache.close()
    }

    @Test fun `a visible request joining native preparation can fall back but cancellation cannot`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val finish = CompletableDeferred<Drawing?>()
        val image = drawing()
        var fallbacks = 0
        suspend fun request(preparing: Boolean) = cache.load(first, { error("decode") },
            native = { finish.await() }, preparing = preparing) { fallbacks++; DiagramResult(image) }
        val ahead = async(start = CoroutineStart.UNDISPATCHED) { request(true) }
        val visible = async(start = CoroutineStart.UNDISPATCHED) { request(false) }
        finish.complete(null)
        assertSame(image, visible.await().drawing)
        assertSame(image, ahead.await().drawing)
        assertEquals(1, fallbacks)
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(second, { error("decode") }, native = { throw CancellationException() }) {
                fallbacks++; DiagramResult()
            }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(1, fallbacks)
        cache.close()
    }

    @Test fun `an abandoned native render can finish without triggering Pele off screen`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val finish = CompletableDeferred<Drawing?>()
        var fallbacks = 0
        val row = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(first, { error("decode") }, native = { finish.await() }) { fallbacks++; DiagramResult() }
        }
        row.cancelAndJoin()
        assertFalse(cache.idle)
        finish.complete(null)
        assertTrue(cache.idle)
        assertEquals(0, fallbacks)
        cache.close()
    }

    @Test fun `several large previews survive scrolling and hits update recency`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val keys = List(5) { DiagramKey("graph LR; A-->B$it", false) }
        val drawings = keys.take(4).map { cache.insert(it, drawing(side = 1024)) }
        assertSame(drawings.first(), cache.cached(keys.first()))
        cache.insert(keys.last(), drawing(side = 1024))
        assertNull(cache.cached(keys[1]))
        assertFalse(cache.needsRender(keys[1]))
        for (i in listOf(0, 2, 3)) assertSame(drawings[i], cache.cached(keys[i]))
    }

    @Test fun `compact dimensions preserve small diagrams and bound wide tall and square charts`() {
        assertEquals(320 to 160, compactDiagramSize(320, 160))
        assertEquals(480 to 1, compactDiagramSize(4096, 1))
        assertEquals(1 to 480, compactDiagramSize(1, 4096))
        val (width, height) = compactDiagramSize(900, 900)
        assertEquals(width, height)
        assertTrue(width * height in 95_000..96_000)
    }

    @Test fun `32 charts draw immediately and a returning row keeps its preview during sharp decode`() = runBlocking {
        var reductions = 0
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined, reduce = {
            reductions++
            it.reducedTo(bitmap(309))
        })
        val keys = List(32) { DiagramKey("graph LR; A-->B$it", false) }
        val files = keys.map { cache.insert(it, drawing(side = 900)).files }
        for ((index, key) in keys.withIndex()) assertSame(files[index], cache.cached(key)?.files)
        val key = keys.first()
        val reduced = cache.cached(key)!!
        assertTrue(reduced.reduced)
        assertFalse(cache.needsRender(key))
        val finish = CompletableDeferred<Unit>()
        val sharp = async(start = CoroutineStart.UNDISPATCHED) {
            cache.load(key, { finish.await(); drawing(it, 900) }) { error("unexpected render") }
        }
        assertSame(reduced, cache.cached(key))
        finish.complete(Unit)
        val restored = sharp.await().drawing!!
        assertSame(reduced.files, restored.files)
        assertFalse(restored.reduced)
        assertSame(restored, cache.cached(key))
        assertEquals(32, reductions)
        cache.close()
    }

    @Test fun `compact eviction leaves files available and tiny originals need no further decode`() = runBlocking {
        val cache = DiagramCache(bitmapLimit = 400, compactLimit = 32, dispatcher = Dispatchers.Unconfined,
            reduce = { if (it.bytes <= 16) it else it.reducedTo(bitmap(2)) })
        val original = cache.insert(first)
        val tiny = cache.insert(second, drawing(side = 2))
        assertTrue(cache.cached(first)!!.reduced)
        assertSame(tiny, cache.cached(second))
        cache.insert(third)
        assertNull(cache.cached(first))
        assertFalse(cache.needsRender(first))
        val hit = cache.load(second, { error("unnecessary decode") }) { error("unexpected render") }
        assertSame(tiny, hit.drawing)
        val restored = cache.load(first, { drawing(it) }) { error("unexpected render") }
        assertSame(original.files, restored.drawing?.files)
        cache.close()
        assertNull(cache.cached(third))
    }

    @Test fun `publishing the sharp result does not wait for reduction and disposal cancels it`() = runBlocking {
        val canceled = CompletableDeferred<Unit>()
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined, reduce = {
            try { awaitCancellation() } finally { canceled.complete(Unit) }
        })
        withTimeout(2_000) {
            val sharp = cache.insert(first)
            assertSame(sharp, cache.cached(first))
            cache.close()
            canceled.await()
        }
        assertNull(cache.cached(first))
    }

    @Test fun `compressed previews promote without waiting for a running renderer or changing exports`() = runBlocking {
        val cache = DiagramCache(bitmapLimit = 400, dispatcher = Dispatchers.Unconfined)
        val original = cache.insert(first)
        val hot = cache.insert(second)
        assertNull(cache.cached(first))
        val finish = CompletableDeferred<Unit>()
        val busy = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(third, { error("unexpected decode") }) { finish.await(); DiagramResult(drawing()) }
        }
        try {
            assertFalse(cache.needsRender(third))
            withTimeout(2_000) {
                val hit = cache.load(second, { error("unexpected decode") }) { error("unexpected render") }
                assertSame(hot, hit.drawing)
                val promoted = cache.load(first, { drawing(it) }) { error("unexpected render") }.drawing!!
                assertSame(original.files, promoted.files)
                assertSame(promoted, cache.cached(first))
                assertNull(cache.cached(second))
                val chart = DiagramKey("xychart\nbar [2,3]", true)
                val native = drawing()
                val fast = cache.load(chart, { error("unexpected decode") }, native = { native }) { error("blocked on Pele") }
                assertSame(native, fast.drawing)
                assertSame(native, cache.cached(chart))
            }
        } finally {
            finish.complete(Unit)
            busy.join()
        }
    }

    @Test fun `files and source share a byte budget and small entries have a key limit`() = runBlocking {
        val bytes = files().bytes + first.source.length * 2
        for (cache in listOf(DiagramCache(fileLimit = bytes * 2, dispatcher = Dispatchers.Unconfined),
                DiagramCache(capacity = 2, dispatcher = Dispatchers.Unconfined))) {
            val retained = cache.insert(first)
            cache.insert(second)
            assertSame(retained, cache.cached(first))
            cache.insert(third)
            assertNull(cache.cached(second))
            assertSame(retained, cache.cached(first))
            cache.insert(second)
            assertTrue(cache.needsRender(third))
        }
    }

    @Test fun `edits themes and workspaces miss independently even for matching source hashes`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val other = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val a = first.copy(source = "graph LR; Aa-->X")
        val b = first.copy(source = "graph LR; BB-->X")
        assertEquals(a.hashCode(), b.hashCode())
        val original = cache.insert(a)
        cache.insert(b)
        cache.insert(a.copy(dark = true))
        val isolated = other.insert(a)
        assertSame(original, cache.cached(a.copy()))
        assertSame(isolated, other.cached(a))
        cache.close()
        assertTrue(cache.needsRender(a))
        assertSame(isolated, other.cached(a))
    }

    @Test fun `a returning row rejoins the active render while abandoned queued work is dropped`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val finish = CompletableDeferred<DiagramResult>()
        val row = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(first, { error("unexpected decode") }) { finish.await() }
        }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(second, { error("unexpected decode") }) { error("off-screen render") }
        }
        queued.cancelAndJoin()
        row.cancelAndJoin()
        try {
            assertFalse(cache.idle)
            assertTrue(cache.needsRender(second))
            assertFalse(cache.needsRender(first))
            val returning = async(start = CoroutineStart.UNDISPATCHED) {
                cache.load(first, { error("unexpected decode") }) { error("duplicate render") }
            }
            val ready = DiagramResult(drawing())
            finish.complete(ready)
            assertSame(ready, returning.await())
            assertSame(ready.drawing, cache.cached(first))
            assertTrue(cache.idle)
        } finally { cache.close() }
    }

    @Test fun `stopping cancels active work and errors leave no cached files`() = runBlocking {
        val cache = DiagramCache(dispatcher = Dispatchers.Unconfined)
        val row = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.load(first, { error("unexpected decode") }) { awaitCancellation() }
        }
        cache.stop()
        row.join()
        assertTrue(row.isCancelled)
        val failure = cache.load(first, { error("unexpected decode") }) { DiagramResult(line = 3) }
        assertEquals(3, failure.line)
        assertNull(cache.cached(first))
        cache.insert(first)
        cache.close()
    }
}
