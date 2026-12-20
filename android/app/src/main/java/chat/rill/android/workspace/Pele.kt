package chat.rill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import android.webkit.*
import androidx.compose.ui.graphics.ImageBitmap
import chat.rill.android.R
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class Drawing(bitmap: ImageBitmap, private val svg: ByteArray, private val png: ByteArray) : CachedImage(bitmap) {
    override val bytes get() = super.bytes + svg.size + png.size
    fun svgImage() = "data:image/svg+xml;base64," + Base64.encodeToString(svg, Base64.NO_WRAP)
    val exports = listOf(
        Export(R.string.share_svg, "diagram.svg") { it.write(svg) },
        Export(R.string.share_png, "diagram.png") { it.write(png) },
    )
}

internal data class DiagramResult(val drawing: Drawing? = null, val line: Int = 0)

/** A single off-screen renderer at a time. The page contains only bundled assets;
 * messages never become HTML, JS, URLs or browser history. No Android JS bridge. */
internal object Pele {
    const val MAX_SOURCE = 12_000
    private const val origin = "https://rill.invalid/"
    private const val png = "data:image/png;base64,"
    private val lock = Mutex()

    suspend fun render(context: Context, source: String, dark: Boolean, cache: ThumbnailCache): DiagramResult {
        if (source.isBlank() || source.length > MAX_SOURCE) return DiagramResult()
        val key = "mermaid:$dark:$source"
        return lock.withLock {
            cache.diagram(key)?.let { return@withLock DiagramResult(it) }
            try {
                val page = withContext(Dispatchers.IO) {
                    fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
                    asset("diagram.html").replace("/* BUNDLED_PELE */", asset("pele.global.js"))
                }
                val request = JSONObject().put("source", source).put("dark", dark).toString()
                val result = withContext(Dispatchers.Main.immediate) { rasterize(context, page, request) }
                if (!result.startsWith(png)) return@withLock DiagramResult(line = result.toIntOrNull() ?: 0)
                val drawing = withContext(Dispatchers.Default) {
                    val split = result.indexOf('\n')
                    require(split in png.length..3_000_000 && result.startsWith("<svg ", split + 1))
                    val bytes = Base64.decode(result.substring(png.length, split), Base64.NO_WRAP)
                    val svg = result.substring(split + 1).encodeToByteArray()
                    val image = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 3072)
                    Drawing(image, svg, bytes)
                }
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
                override fun onPageFinished(view: WebView, url: String) {
                    if (url != origin || channel != null || !result.isActive) return
                    val ports = view.createWebMessageChannel()
                    channel = ports[0]
                    ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort, message: WebMessage) {
                            result.complete(message.data.orEmpty())
                        }
                    })
                    view.postWebMessage(WebMessage(request, arrayOf(ports[1])), Uri.parse(origin))
                }
            }
            web.loadUrl(origin)
            return withTimeoutOrNull(6000) { result.await() } ?: "0"
        } finally {
            result.cancel()
            try { channel?.close() } finally { web.destroy() }
        }
    }
}
