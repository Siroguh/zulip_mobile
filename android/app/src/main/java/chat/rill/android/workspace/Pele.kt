package chat.rill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.webkit.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.rill.android.R
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class Drawing(bitmap: ImageBitmap, private val files: DiagramFiles) : CachedImage(bitmap) {
    override val bytes get() = super.bytes + files.bytes
    fun svgImage() = files.svgImage()
    val exports = listOf(
        Export(R.string.share_svg, "diagram.svg") { out -> svgImage().use { it.copyTo(out) } },
        Export(R.string.share_png, "diagram.png") { it.write(files.png) },
    )
}

/** The private port carries two base64 fields, PNG and gzipped SVG. Validate before
 * caching; stream the full vector into the viewer and exports without inflating it in RAM. */
internal class DiagramFiles(result: String) {
    val png: ByteArray
    private val compressed: ByteArray
    val bytes get() = png.size + compressed.size
    fun svgImage() = GZIPInputStream(compressed.inputStream())

    init {
        val split = result.indexOf('\n')
        require(split in 1..8_000_000 && result.length - split - 1 in 1..5_333_336)
        png = Base64.getDecoder().decode(result.substring(0, split))
        compressed = Base64.getDecoder().decode(result.substring(split + 1))
        require(png.size <= 6_000_000 && compressed.size <= 4_000_000)
        svgImage().use { input ->
            require(input.readNBytes(5).decodeToString() == "<svg ")
            val buffer = ByteArray(8192)
            var size = 5
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                require(size <= 25_600_000)
            }
        }
    }
}

// Keep the full PNG for sharing, but bound the bitmap pinned by each visible row.
internal fun diagramPreviewSize(width: Int, height: Int): Pair<Int, Int> {
    require(width in 1..8192 && height in 1..8192 && width * height <= 6_000_000)
    val scale = minOf(1.0, 4096.0 / maxOf(width, height), sqrt(1_400_000.0 / (width * height)))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

internal data class DiagramResult(val drawing: Drawing? = null, val line: Int = 0)

/** A single off-screen renderer at a time. The page contains only bundled assets;
 * messages never become HTML, JS, URLs or browser history. No Android JS bridge. */
internal object Pele {
    const val MAX_SOURCE = 600_000
    private const val origin = "https://rill.invalid/"
    private val lock = Mutex()
    private var bundled: String? = null

    suspend fun render(context: Context, source: String, dark: Boolean, cache: ThumbnailCache) = withContext(Dispatchers.Default) {
        if (source.length > MAX_SOURCE || source.isBlank()) return@withContext DiagramResult()
        val key = "mermaid:$dark:$source"
        lock.withLock {
            cache.diagram(key)?.let { return@withLock DiagramResult(it) }
            try {
                val page = bundled ?: withContext(Dispatchers.IO) {
                    fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
                    asset("diagram.html").replace("/* BUNDLED_PELE */", asset("pele.global.js"))
                }.also { bundled = it }
                val request = JSONObject().put("source", source).put("dark", dark).toString()
                val result = withContext(Dispatchers.Main.immediate) { rasterize(context, page, request) }
                if ('\n' !in result) return@withLock DiagramResult(line = result.toIntOrNull() ?: 0)
                val files = DiagramFiles(result)
                ensureActive()
                val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(files.png))) { decoder, info, _ ->
                    require(info.mimeType == "image/png" && !info.isAnimated)
                    val (width, height) = diagramPreviewSize(info.size.width, info.size.height)
                    decoder.setTargetSize(width, height)
                }
                ensureActive()
                val drawing = Drawing(image.asImageBitmap(), files)
                cache.put(key, drawing)
                DiagramResult(drawing)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { DiagramResult() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun rasterize(context: Context, page: String, request: String): String {
        val result = CompletableDeferred<String>()
        val web = WebView(context.applicationContext)
        var channel: WebMessagePort? = null
        try {
            web.settings.apply {
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                javaScriptEnabled = true
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage) = true
            }
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    return if (request.isForMainFrame && request.url.toString() == origin) {
                        WebResourceResponse("text/html", "utf-8", page.byteInputStream())
                    } else WebResourceResponse("text/plain", "utf-8", null)
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    result.complete("0")
                    return true
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) result.complete("0")
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (url != origin || channel != null || !result.isActive) return
                    try {
                        val ports = view.createWebMessageChannel()
                        channel = ports[0]
                        ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                                result.complete(message.data.orEmpty())
                            }
                        })
                        view.postWebMessage(WebMessage(request, arrayOf(ports[1])), Uri.parse(origin))
                    } catch (_: RuntimeException) { result.complete("0") }
                }
            }
            web.loadUrl(origin)
            return withTimeoutOrNull(45_000) { result.await() } ?: "0"
        } finally {
            result.cancel()
            try { channel?.close() } finally { web.destroy() }
        }
    }
}
