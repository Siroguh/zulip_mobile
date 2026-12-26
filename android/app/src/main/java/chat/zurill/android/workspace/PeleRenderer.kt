package chat.zurill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread lifecycle only. A foreground session can end without ever
 * needing the fallback. No account data or workspace reference is retained. */
internal object DiagramSession {
    private var foreground: Lazy<PeleEngine>? = null

    fun start(workspace: Boolean) {
        stop()
        foreground = lazy(LazyThreadSafetyMode.NONE) { PeleEngine(reuse = workspace) }
    }

    fun stop() {
        val previous = foreground ?: return
        foreground = null
        if (previous.isInitialized()) previous.value.close()
    }

    fun fallback() = foreground?.value ?: throw CancellationException()
}

/** A workspace may reuse one isolated page. Spectator and startup readers use it once. */
internal class PeleEngine(private val reuse: Boolean, private val timeoutMillis: Long = 45_000) {
    interface Page {
        suspend fun exchange(request: String): String
        /** Also cancel any outstanding exchange. */
        fun close()
    }

    private val lock = Mutex()
    private var closed = false
    private var current: Page? = null

    fun close() {
        closed = true
        current?.let(::discard)
    }

    fun discard(page: Page) {
        if (page !== current) return
        current = null
        page.close()
    }

    suspend fun exchange(request: String, create: () -> Page): String = lock.withLock {
        if (closed) throw CancellationException()
        val page = current ?: create().also { current = it }
        var keep = false
        try {
            val response = withTimeoutOrNull(timeoutMillis) { page.exchange(request) } ?: "0"
            if (closed) throw CancellationException()
            keep = reuse && response.isNotEmpty() && response != "0"
            response
        } finally {
            // Cancellation can leave a worker computing or a reply in flight.
            if (!keep) discard(page)
        }
    }
}

/** Only the bundled document is routable. No JS bridge, message URLs or page history. */
internal object PeleRenderer {
    private const val origin = "https://zurill.invalid/"

    suspend fun rasterize(context: Context, page: String, request: String): String {
        val engine = DiagramSession.fallback()
        return engine.exchange(request) { Browser(context, page, engine) }
    }

    private class Browser(context: Context, private val page: String, private val engine: PeleEngine) :
        WebViewClient(), PeleEngine.Page {
        private val web = WebView(context.applicationContext)
        private val loaded = CompletableDeferred<Boolean>()
        private var pending: CompletableDeferred<String>? = null

        @SuppressLint("SetJavaScriptEnabled")
        private fun load() {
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
            web.webViewClient = this
            web.loadUrl(origin)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            return if (request.isForMainFrame && request.url.toString() == origin) {
                WebResourceResponse("text/html", "utf-8", page.byteInputStream())
            } else WebResourceResponse("text/plain", "utf-8", null)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (url == origin) loaded.complete(true)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) failed()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            failed()
            return true
        }

        private fun failed() {
            loaded.complete(false)
            pending?.complete("0")
            engine.discard(this) // Also drop a dead renderer while idle.
        }

        override suspend fun exchange(request: String): String {
            if (!loaded.isCompleted) load()
            if (!loaded.await()) return "0"
            val result = CompletableDeferred<String>()
            val ports = web.createWebMessageChannel()
            var transferred = false
            pending = result
            try {
                ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        // Capture only this request's deferred. A late reply cannot reach the next job.
                        result.complete(message.data.orEmpty())
                    }
                })
                web.postWebMessage(WebMessage(request, arrayOf(ports[1])), Uri.parse(origin))
                transferred = true
                return result.await()
            } finally {
                pending = null
                result.cancel()
                if (!transferred) runCatching { ports[1].close() }
                // The renderer may already be gone. Don't replace lifecycle cancellation
                // with a port exception that the row would treat as a diagram error.
                runCatching { ports[0].close() }
            }
        }

        override fun close() {
            loaded.cancel()
            pending?.cancel()
            web.destroy()
        }
    }
}
