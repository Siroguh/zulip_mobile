package chat.zurill.core

import kotlinx.coroutines.*

/** UI dispatcher only. The workspace owns each transfer until the last reader leaves.
 * Completed pictures belong to the caller's cache, never to a second results cache. */
internal class ImageRequests<T>(private val scope: CoroutineScope) {
    private class Request<T>(val result: Deferred<Result<T>>, var readers: Int = 0)
    private val pending = mutableMapOf<String, Request<T>>()

    suspend fun load(path: String, fetch: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val request = pending.getOrPut(path) {
            Request(scope.async(start = CoroutineStart.LAZY) {
                try { Result.success(fetch()) } catch (e: Exception) {
                    ensureActive()
                    Result.failure(e)
                }
            })
        }
        request.readers++
        try {
            return request.result.await().getOrThrow()
        } finally {
            if (--request.readers == 0) {
                pending.remove(path)
                request.result.cancel()
            }
        }
    }
}

/** One workspace's raster previews. Share the actual source path so that a failed
 * thumbnail and a bare link can also join the same original download and decode. */
class InlineImages<T : Any> internal constructor(scope: CoroutineScope, private val downloads: Downloads,
        private val cached: (String) -> T?, private val store: (String, T) -> Unit,
        private val decode: suspend (PreviewTransfer, String) -> T) {
    private val requests = ImageRequests<T>(scope)

    private suspend fun load(path: String, fetch: suspend () -> T): T = requests.load(path) {
        val image = fetch()
        currentCoroutineContext().ensureActive()
        store(path, image)
        image
    }

    suspend fun image(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean = true,
                      acceptThumbnail: (T) -> Boolean = { true }): T = previewTimeout {
        // One reader's deadline includes waiting for a thumbnail and any fallback.
        // Leaving the last shared request cancels its underlying transfer.
        resolve(file, thumbnail, fallback, acceptThumbnail)
    }

    private suspend fun resolve(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean, acceptThumbnail: (T) -> Boolean): T {
        require(file.isImage && previewUpload(file.url, "") == file && (thumbnail == null || thumbnail.file == file))
        currentCoroutineContext().ensureActive()
        if (thumbnail != null) {
            val previous = cached(thumbnail.path)
            if (previous == null && fallback) cached(file.url)?.let { return it }
            try {
                val image = previous ?: load(thumbnail.path) {
                    downloads.streamThumbnail(thumbnail) { decode(it, thumbnail.path) }
                }
                if (!fallback || acceptThumbnail(image)) return image
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!fallback) throw e
                currentCoroutineContext().ensureActive()
            }
        }
        require(fallback)
        return cached(file.url) ?: load(file.url) { downloads.inlineOriginal(file) { decode(it, file.url) } }
    }
}

/** One workspace's small decoded pictures. All access is on the UI dispatcher. */
class SmallImages<T : Any> internal constructor(scope: CoroutineScope, private val capacity: Int = 64,
                                              private val load: suspend (String) -> T) {
    private val requests = ImageRequests<T?>(scope)
    private val cache = LinkedHashMap<String, T>(64, 0.75f, true)
    private val failures = linkedMapOf<String, Long>()

    fun cached(path: String) = cache[path]

    suspend fun image(path: String): T? {
        cached(path)?.let { return it }
        // Scrolling past repeated messages should not retry a broken image on each row.
        failures[path]?.let { if (System.nanoTime() - it < 60_000_000_000L) return null }
        return requests.load(path) {
            try {
                val image = load(path)
                currentCoroutineContext().ensureActive()
                cache[path] = image
                if (cache.size > capacity) cache.remove(cache.keys.first())
                // Large SVGs share a byte budget as well as the six-entry workspace limit.
                if (image is SvgPreview) {
                    while (cache.values.sumOf { (it as? SvgPreview)?.byteCount ?: 0 } > 12 * 1024 * 1024) {
                        cache.remove(cache.keys.first())
                    }
                }
                failures.remove(path)
                image
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                failures[path] = System.nanoTime()
                if (failures.size > 64) failures.remove(failures.keys.first())
                null
            }
        }
    }
}
