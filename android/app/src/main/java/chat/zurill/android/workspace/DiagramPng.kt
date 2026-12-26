package chat.zurill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.webkit.*
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val pngOrigin = "https://diagram-png.zurill.invalid/"
private val nativePngLock = Mutex() // At most one 24 MB export bitmap, even during cancellation.

// Non-responsive Pele output puts both dimensions before the root style. Read only
// that prefix: naturalWidth and naturalHeight would round fractional SVG sizes.
private val svgDimensions = Regex("""^<svg\b[^<>]*? width="(\d+(?:\.\d+)?)" height="(\d+(?:\.\d+)?)"""")

internal fun diagramPngSize(svg: InputStream): Pair<Int, Int> {
    val match = requireNotNull(svgDimensions.find(svg.readNBytes(256).decodeToString()))
    return diagramPngSize(match.groupValues[1].toDouble(), match.groupValues[2].toDouble())
}

internal fun diagramPngSize(width: Double, height: Double): Pair<Int, Int> {
    require(width > 0 && height > 0 && width <= 409_600 && height <= 409_600)
    val factor = minOf(3.0, 8192.0 / maxOf(width, height), sqrt(6_000_000.0 / (width * height)))
    return (width * factor).toInt().coerceAtLeast(1) to (height * factor).toInt().coerceAtLeast(1)
}

internal fun diagramPngRequestAllowed(mainFrame: Boolean, method: String, url: String): Boolean =
    method == "GET" && url == (if (mainFrame) pngOrigin else "${pngOrigin}diagram.svg")

internal fun decodeDiagramPng(reply: String, width: Int, height: Int): ByteArray {
    require(reply.length in 1..8_000_000) // 6 MB after base64 decoding
    val png = Base64.getDecoder().decode(reply)
    val header = ByteBuffer.wrap(png)
    require(png.size >= 45 && header.long == 0x89504E470D0A1A0AuL.toLong())
    require(header.int == 13 && header.int == 0x49484452) // IHDR
    require(header.int == width && header.int == height)
    require(header.getLong(png.size - 8) == 0x49454E44AE426082L) // IEND and its CRC
    return png
}

/** Called on the share writer's IO dispatcher. Only the one-shot WebView needs Main. */
internal suspend fun writeDiagramPng(context: Context, files: DiagramFiles, output: OutputStream) {
    files.native?.let { diagram ->
        try {
            nativePngLock.withLock { writeNativeDiagramPng(diagram, output) }
        } catch (_: OutOfMemoryError) {
            throw IOException() // Let the share writer discard the file on low-memory devices.
        }
        return
    }
    val (width, height) = files.svgImage().use(::diagramPngSize)
    val reply = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(30_000) { rasterizeDiagramPng(context, files, "$width $height") }
    } ?: throw IOException()
    val png = decodeDiagramPng(reply, width, height)
    currentCoroutineContext().ensureActive()
    output.write(png)
}

private suspend fun writeNativeDiagramPng(diagram: MerfolkDiagram, output: OutputStream) {
    val (width, height) = diagramPngSize(diagram.width.toDouble(), diagram.height.toDouble())
    currentCoroutineContext().ensureActive()
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        diagram.paintScaled(Canvas(bitmap), width / diagram.width, height / diagram.height)
        currentCoroutineContext().ensureActive()
        val png = DiagramPngOutput(output)
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png) || png.failed) throw IOException()
        currentCoroutineContext().ensureActive()
    } finally {
        bitmap.recycle()
    }
}

/** Stream straight to the share file. Report failure after compress returns: Android's
 * native encoder can swallow exceptions raised by OutputStream callbacks. */
internal class DiagramPngOutput(private val output: OutputStream) : OutputStream() {
    private var remaining = 6_000_000
    var failed = false
        private set

    override fun write(value: Int) = write(byteArrayOf(value.toByte()))

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (failed) return
        if (length > remaining) {
            failed = true
            return
        }
        try {
            output.write(bytes, offset, length)
            remaining -= length
        } catch (_: IOException) {
            failed = true
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private suspend fun rasterizeDiagramPng(context: Context, files: DiagramFiles, size: String): String {
    val result = CompletableDeferred<String>()
    var channel: WebMessagePort? = null
    val web = WebView(context)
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
                val main = request.isForMainFrame
                if (!diagramPngRequestAllowed(main, request.method, request.url.toString()))
                    return WebResourceResponse("text/plain", "utf-8", null)
                return try {
                    val headers = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")
                    if (main) WebResourceResponse("text/html", "utf-8", 200, "OK", headers, context.assets.open("diagram-png.html"))
                    else WebResourceResponse("image/svg+xml", "utf-8", 200, "OK", headers, files.svgImage())
                } catch (_: IOException) {
                    result.complete("")
                    WebResourceResponse("text/plain", "utf-8", null)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (diagramPngRequestAllowed(request.isForMainFrame, request.method, request.url.toString())) result.complete("")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                result.complete("")
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url != pngOrigin || channel != null || !result.isActive) return
                try {
                    val ports = view.createWebMessageChannel()
                    channel = ports[0]
                    ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort, message: WebMessage) {
                            result.complete(message.data.orEmpty())
                        }
                    })
                    view.postWebMessage(WebMessage(size, arrayOf(ports[1])), Uri.parse(pngOrigin))
                } catch (_: RuntimeException) { result.complete("") }
            }
        }
        web.loadUrl(pngOrigin)
        return result.await()
    } finally {
        result.cancel()
        try { channel?.close() } finally { web.destroy() }
    }
}
