package chat.zurill.core

import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

interface GifCatalog { val label: String }
enum class GifProvider(override val label: String) : GifCatalog { Tenor("Tenor"), Klipy("KLIPY"), Giphy("GIPHY") }

private val giphyMedia = Regex("""media[0-9]*\.giphy\.com""")

/** Only accept links that are safe to insert unchanged into a Markdown link. */
fun gifProvider(url: String): GifProvider? {
    if (url.length !in 1..2048 || url.any { it !in '!'..'~' || it in "()[]\\<>\"`" }) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host == null || uri.host != uri.rawAuthority || uri.fragment != null ||
        !uri.rawPath.endsWith(".gif", true) || uri.path.split('/').any { it == "." || it == ".." } ||
        uri.path.any { it == '\\' || it.isISOControl() }) return null
    return when {
        uri.host == "media.tenor.com" -> GifProvider.Tenor
        uri.host == "static.klipy.com" -> GifProvider.Klipy
        giphyMedia.matches(uri.host) -> GifProvider.Giphy
        else -> null
    }
}

data class GifItem(val title: String, val preview: String, val link: String)
data class GifPage(val items: List<GifItem>, val next: String? = null)

/** Preserve Zulip's image proxy. Never replace a failed or unfamiliar proxy with a direct request. */
class LinkedGif private constructor(val provider: GifProvider, val original: String, val path: String) {
    val proxied get() = path.startsWith('/')

    companion object {
        fun from(image: InlineImage, organization: String): LinkedGif? {
            if (image.src.isEmpty() || image.videoFrame || image.pending) return null
            val provider = gifProvider(image.original) ?: return null
            if (image.src == image.original) return LinkedGif(provider, image.original, image.original)
            val path = LinkedMedia.from(image, organization)?.path ?: return null
            return LinkedGif(provider, image.original, path)
        }
    }
}

/** A foreground registration supplies one provider and rating. Keys stay in the transport. */
interface GifSource {
    val provider: GifCatalog
    suspend fun search(query: String, language: String, cursor: String?): GifPage
    suspend fun preview(item: GifItem): ByteArray
}

data class GifPanel(val provider: GifCatalog, val target: SnippetTarget, val language: String,
                    val query: String = "", val submitted: Boolean = false, val loading: Boolean = false,
                    val items: List<GifItem> = emptyList(), val next: String? = null, val problem: Problem? = null)

class GifPicker(private val scope: CoroutineScope, private val valid: (SnippetTarget) -> Boolean) {
    private var source: GifSource? = null
    private val provider = MutableStateFlow<GifCatalog?>(null)
    val available = provider.asStateFlow()
    private val mutable = MutableStateFlow<GifPanel?>(null)
    val panel = mutable.asStateFlow()
    private val images = Semaphore(3)
    private var request: Job? = null

    /** Share the current provider, but never a search or its insertion target. */
    internal fun forEditor(valid: (SnippetTarget) -> Boolean) = GifPicker(scope, valid).also {
        it.source = source
        it.provider.value = provider.value
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Registered !in changes && Change.Disconnected !in changes && Change.GifSettings !in changes &&
            Change.AccessDenied !in changes) return
        close()
        source = changes.filterIsInstance<Change.Gifs>().singleOrNull()?.source
        provider.value = source?.provider
    }

    fun open(target: SnippetTarget, language: String) {
        val provider = source?.provider ?: return
        if (!valid(target)) return
        close()
        mutable.value = GifPanel(provider, target, language)
    }

    fun query(text: String) {
        val current = mutable.value ?: return
        if (text == current.query || text.length > 200) return
        request?.cancel()
        mutable.value = GifPanel(current.provider, current.target, current.language, text)
    }

    // Explicit submit keeps partial search text on the device.
    fun search(more: Boolean = false) {
        val current = mutable.value ?: return
        val client = source ?: return
        if (current.loading || !valid(current.target)) return
        val cursor = if (more) current.next ?: return else null
        val previous = if (more) current.items else emptyList()
        val busy = current.copy(loading = true, submitted = true, next = cursor, items = previous, problem = null)
        mutable.value = busy
        request = scope.launch {
            val result = try {
                val page = client.search(current.query.trim(), current.language, cursor)
                val items = (previous + page.items).distinctBy { it.link }.take(300)
                val next = page.next?.takeIf { it != cursor && items.size > previous.size && items.size < 300 }
                busy.copy(loading = false, items = items, next = next)
            } catch (failure: ChatFailure) { busy.copy(loading = false, problem = failure.problem) }
            ensureActive()
            if (mutable.value === busy) mutable.value = result
        }
    }

    suspend fun <T> preview(item: GifItem, decode: suspend (ByteArray) -> T): T = images.withPermit {
        val client = source ?: throw ChatFailure(Problem.Forbidden)
        if (mutable.value?.items?.none { it === item } != false) throw ChatFailure(Problem.Forbidden)
        decode(client.preview(item))
    }

    fun choose(item: GifItem, target: SnippetTarget): Selection? {
        val current = mutable.value ?: return null
        if (current.target != target || !valid(target) || current.items.none { it === item }) return null
        val value = target.selection.insertBlock("[](${item.link})")
        val cursor = value.text.indexOf("[](", target.selection.end) + 1
        close()
        return Selection(value.text, cursor)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
