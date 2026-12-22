package chat.rill.core

import kotlinx.coroutines.*

/** One workspace's small decoded pictures. All access is on the UI dispatcher. */
class SmallImages<T : Any> internal constructor(private val scope: CoroutineScope, private val load: suspend (String) -> T) {
    private class Request<T>(val result: Deferred<T?>, var readers: Int = 0)
    private val pending = mutableMapOf<String, Request<T>>()
    private val cache = LinkedHashMap<String, T>(64, 0.75f, true)
    private val failures = linkedMapOf<String, Long>()

    fun cached(path: String) = cache[path]

    suspend fun image(path: String): T? {
        cached(path)?.let { return it }
        // Scrolling past repeated messages should not retry a broken image on each row.
        failures[path]?.let { if (System.nanoTime() - it < 60_000_000_000L) return null }
        val request = pending.getOrPut(path) {
            Request(scope.async(start = CoroutineStart.LAZY) {
                try {
                    val image = load(path)
                    ensureActive()
                    cache[path] = image
                    if (cache.size > 64) cache.remove(cache.keys.first())
                    failures.remove(path)
                    image
                } catch (_: Exception) {
                    ensureActive()
                    failures[path] = System.nanoTime()
                    if (failures.size > 64) failures.remove(failures.keys.first())
                    null
                }
            })
        }
        request.readers++
        try {
            return request.result.await()
        } finally {
            if (--request.readers == 0) {
                pending.remove(path)
                request.result.cancel()
            }
        }
    }
}
