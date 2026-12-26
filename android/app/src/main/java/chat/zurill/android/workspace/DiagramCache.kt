package chat.zurill.android.workspace

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

// Reuse the source string itself, even for a large block. A hash alone can't identify a drawing.
internal data class DiagramKey(val source: String, val dark: Boolean) {
    override fun toString() = "DiagramKey(dark=$dark)"
}

/** One workspace, accessed on the UI dispatcher. All three tiers use the same LRU
 * order. The shared viewer and export files are counted just once per diagram. */
internal class DiagramCache(
    private val bitmapLimit: Int = 16 * 1024 * 1024,
    private val fileLimit: Int = 16 * 1024 * 1024,
    private val capacity: Int = 128,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val compactLimit: Int = 12 * 1024 * 1024,
    private val reduce: (suspend (Drawing) -> Drawing)? = null,
) {
    private companion object {
        val layouts = Semaphore(2)
        // Only WebView misses use the single Pele renderer, including across workspaces.
        val renderer = Mutex()
    }

    private class Entry(key: DiagramKey, drawing: Drawing) {
        val files = drawing.files
        val bytes = files.bytes + key.source.length * 2
        // A prefetched row can display the preview until eviction without pinning it.
        var full by mutableStateOf<Drawing?>(drawing)
        var compact by mutableStateOf<Drawing?>(null)
        val preview get() = full ?: compact
        var reducing: Job? = null

        fun clear() {
            reducing?.cancel()
            full = null
            compact = null
        }
    }

    private class Request {
        lateinit var result: Deferred<DiagramResult>
        var readers = 0
        var visible = 0
        var started = false
    }

    private val entries = LinkedHashMap<DiagramKey, Entry>(16, .75f, true)
    private val pending = mutableMapOf<DiagramKey, Request>()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    val idle get() = pending.isEmpty() && !renderer.isLocked
    fun cached(key: DiagramKey) = if (key.source.length <= Diagrams.MAX_SOURCE) entries[key]?.preview else null
    fun needsRender(key: DiagramKey) = key !in entries && key !in pending

    private fun store(key: DiagramKey, drawing: Drawing) {
        if (drawing.files.bytes + key.source.length * 2 > fileLimit) return
        val saved = entries.getOrPut(key) { Entry(key, drawing) }
        saved.full = drawing
        var files = entries.values.sumOf { it.bytes }
        val oldest = entries.values.iterator()
        while (files > fileLimit || entries.size > capacity) {
            val entry = oldest.next()
            files -= entry.bytes
            entry.clear()
            oldest.remove()
        }
        var bitmaps = entries.values.sumOf { it.full?.bytes ?: 0 }
        for (entry in entries.values) {
            if (bitmaps <= bitmapLimit) break
            val preview = entry.full ?: continue
            bitmaps -= preview.bytes
            entry.full = null
        }
        // Publish the sharp drawing without waiting for the smaller copy. Preserve
        // that copy when re-decoding a previously evicted full bitmap.
        if (reduce != null && key in entries && saved.compact == null && saved.reducing?.isActive != true) {
            saved.reducing = scope.launch {
                val compact = try { reduce.invoke(drawing) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { return@launch }
                ensureActive()
                saved.compact = compact
                var bytes = entries.values.sumOf { it.compact?.bytes ?: 0 }
                for (entry in entries.values) {
                    if (bytes <= compactLimit) break
                    val small = entry.compact ?: continue
                    bytes -= small.bytes
                    entry.compact = null
                }
            }
        }
    }

    suspend fun load(key: DiagramKey, decode: suspend (DiagramFiles) -> Drawing,
                     native: suspend () -> Drawing?, preparing: Boolean = false,
                     render: suspend () -> DiagramResult): DiagramResult {
        currentCoroutineContext().ensureActive()
        val entry = entries[key]
        entry?.preview?.takeUnless { it.reduced }?.let { return DiagramResult(it) }
        val request = pending.getOrPut(key) {
            val work = Request()
            work.result = scope.async(start = CoroutineStart.LAZY) {
                try {
                    // Finish an active native drawing across a scroll. Discard abandoned
                    // queued work and never start the fallback on a speculative request.
                    val drawing = if (entry != null) decode(entry.files) else layouts.withPermit {
                        work.started = true
                        try { native() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        catch (_: LinkageError) { null }
                        finally { work.started = false }
                    }
                    ensureActive()
                    val result = when {
                        drawing != null -> DiagramResult(drawing)
                        work.visible == 0 -> DiagramResult()
                        else -> renderer.withLock {
                            ensureActive()
                            if (work.visible == 0) return@withLock DiagramResult()
                            work.started = true
                            render()
                        }
                    }
                    ensureActive()
                    result.drawing?.let { store(key, it) }
                    result
                } finally {
                    pending.remove(key, work)
                }
            }
            work
        }
        request.readers++
        if (!preparing) request.visible++
        try {
            return request.result.await()
        } finally {
            if (!preparing) request.visible--
            if (--request.readers == 0 && !request.started) {
                pending.remove(key, request)
                request.result.cancel()
            }
        }
    }

    fun stop() {
        pending.clear()
        scope.coroutineContext.cancelChildren()
    }

    fun close() {
        scope.cancel()
        pending.clear()
        entries.values.forEach { it.clear() }
        entries.clear()
    }
}
