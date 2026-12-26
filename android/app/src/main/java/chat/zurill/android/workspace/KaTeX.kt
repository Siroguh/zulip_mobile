package chat.zurill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.view.View.MeasureSpec
import android.webkit.*
import androidx.compose.ui.graphics.asImageBitmap
import chat.zurill.android.R
import chat.zurill.core.MathExpression
import java.util.Base64
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** One monochrome mask, in ems, for any theme, text size, viewport and PNG export. */
internal class Typeset(private val mask: Bitmap, val width: Float, val height: Float) : CachedImage(mask.asImageBitmap()) {
    override val bytes get() = mask.allocationByteCount

    fun draw(canvas: Canvas, color: Int, w: Float, h: Float) {
        canvas.drawBitmap(mask, null, RectF(0f, 0f, w, h), Paint(Paint.FILTER_BITMAP_FLAG).also { it.color = color })
    }

    fun png(color: Int, background: Int) = Export(R.string.share_png, "equation.png") { out ->
        val image = Bitmap.createBitmap(mask.width, mask.height, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(background)
            draw(Canvas(image), color, image.width.toFloat(), image.height.toFloat())
            check(image.compress(Bitmap.CompressFormat.PNG, 100, out))
        } finally { image.recycle() }
    }
}

// Keep upstream CSS intact on disk. Substitute only its bundled WOFF2
// faces, removing the network-capable WOFF/TTF fallback lists as well.
internal class EquationPage(read: (String) -> ByteArray) {
    companion object { const val ORIGIN = "https://zurill.invalid/" }
    enum class Resource { DOCUMENT, FONT, BLOCK }

    private val fonts = mutableSetOf<String>()
    val html: ByteArray

    init {
        val font = Regex("""src:url\((fonts/KaTeX_[\w-]+\.woff2)\)[^}]+""")
        val css = font.replace(read("katex/katex.min.css").decodeToString()) {
            val data = read("katex/${it.groupValues[1]}")
            val url = "data:font/woff2;base64,${Base64.getEncoder().encodeToString(data)}"
            fonts.add(url)
            "src:url($url) format(\"woff2\")"
        }
        html = read("equation.html").decodeToString().replace("/* BUNDLED_CSS */", css)
            .replace("/* BUNDLED_KATEX */", read("katex/katex.min.js").decodeToString()).encodeToByteArray()
    }

    fun resource(mainFrame: Boolean, url: String) = when {
        mainFrame && url == ORIGIN -> Resource.DOCUMENT
        !mainFrame && url in fonts -> Resource.FONT
        else -> Resource.BLOCK
    }
}

/** Only the fixed, bundled document ever loads. TeX travels separately as data;
 * no file access, network, Android JS interface or persistent page state. */
internal object KaTeX {
    private const val viewportWidth = 2048
    private const val viewportHeight = 1024
    private val lock = Mutex()
    private var bundled: EquationPage? = null

    private fun key(math: MathExpression) = "katex:${math.display}:${math.source}"
    fun cached(math: MathExpression, cache: ThumbnailCache) = cache.equation(key(math))

    private suspend fun page(context: Context): EquationPage = bundled ?: withContext(Dispatchers.IO) {
        EquationPage { path -> context.assets.open(path).use { it.readBytes() } }
    }.also { bundled = it }

    suspend fun render(context: Context, math: MathExpression, cache: ThumbnailCache): Typeset? {
        if (!withContext(Dispatchers.Default) { math.canUseKaTeX() }) return null
        val key = key(math)
        return lock.withLock {
            cache.equation(key)?.let { return@withLock it }
            try {
                val page = page(context)
                val request = JSONObject().put("source", math.source).put("display", math.display).toString()
                val image = withContext(Dispatchers.Main.immediate) {
                    withTimeoutOrNull(5000) { rasterize(context, page, request) }
                }
                if (image != null) cache.put(key, image)
                image
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun rasterize(context: Context, page: EquationPage, request: String): Typeset? {
        val result = CompletableDeferred<String>()
        val web = WebView(context.applicationContext)
        var channel: WebMessagePort? = null
        var gone = false
        try {
            web.settings.apply {
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                javaScriptEnabled = true
                textZoom = 100
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage) = true
            }
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    when (page.resource(request.isForMainFrame, request.url.toString())) {
                        EquationPage.Resource.DOCUMENT -> WebResourceResponse("text/html", "utf-8", page.html.inputStream())
                        EquationPage.Resource.FONT -> null // WebView decodes the bundled data: URL.
                        EquationPage.Resource.BLOCK -> WebResourceResponse("text/plain", "utf-8", null)
                    }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) result.complete("")
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    gone = true
                    result.complete("")
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (url != EquationPage.ORIGIN || channel != null || !result.isActive) return
                    try {
                        val ports = view.createWebMessageChannel()
                        channel = ports[0]
                        ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                                result.complete(message.data.orEmpty())
                            }
                        })
                        view.postWebMessage(WebMessage(request, arrayOf(ports[1])), Uri.parse(EquationPage.ORIGIN))
                    } catch (_: RuntimeException) { result.complete("") }
                }
            }
            web.setBackgroundColor(Color.WHITE)
            web.isHorizontalScrollBarEnabled = false
            web.isVerticalScrollBarEnabled = false
            web.setInitialScale(100)
            web.measure(MeasureSpec.makeMeasureSpec(viewportWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(viewportHeight, MeasureSpec.EXACTLY))
            web.layout(0, 0, viewportWidth, viewportHeight)
            // loadDataWithBaseURL can arrive at the interceptor as a blocked data:text/html URL.
            web.loadUrl(EquationPage.ORIGIN)
            val response = result.await().takeIf { it.length in 1..160 } ?: return null
            val box = JSONArray(response)
            val w = box.getDouble(0) * web.width
            val h = box.getDouble(1) * web.width
            val width = box.getDouble(2).toFloat()
            val height = box.getDouble(3).toFloat()
            if (w !in 1.0..viewportWidth.toDouble() || h !in 1.0..viewportHeight.toDouble() ||
                width !in .5f..256f || height !in .5f..192f) return null
            val scale = minOf(1.0, sqrt(900_000.0 / (w * h)))
            val frame = Bitmap.createBitmap(ceil(w * scale).toInt(), ceil(h * scale).toInt(), Bitmap.Config.ARGB_8888)
            try {
                // A detached WebView can report dimensions before it paints and
                // needn't schedule frame callbacks. Retry blank software draws
                // with the same bitmap, for at most half a second of delays.
                repeat(5) { attempt ->
                    delay(16L shl attempt)
                    if (gone) return null
                    frame.eraseColor(Color.WHITE)
                    val canvas = Canvas(frame)
                    canvas.scale(scale.toFloat(), scale.toFloat())
                    web.draw(canvas)
                    val mask = withContext(Dispatchers.Default) { frame.ink() }
                    if (mask != null) return Typeset(mask, width, height)
                }
                return null
            } finally { frame.recycle() }
        } finally {
            result.cancel()
            try { channel?.close() } finally { web.destroy() }
        }
    }

    private fun Bitmap.ink(): Bitmap? {
        // Convert black on white to coverage; WebView transparency varies by
        // provider. Reject clipped ink at the edge of the padded formula.
        var visible = false
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            for (x in row.indices) {
                val alpha = 255 - Color.red(row[x])
                if (alpha > 32) {
                    if (x == 0 || y == 0 || x == width - 1 || y == height - 1) return null
                    visible = true
                }
                row[x] = alpha shl 24
            }
            setPixels(row, 0, width, 0, y, width, 1)
        }
        return if (visible) extractAlpha() else null
    }
}
