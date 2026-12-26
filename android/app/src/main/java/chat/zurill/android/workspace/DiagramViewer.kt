package chat.zurill.android.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isFinite
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import chat.zurill.android.R
import chat.zurill.android.ui.palette

private const val maxZoom = 512f
private const val viewer = "https://zurill.invalid/"

/** Keep the same point under the fingers and stop at the edge of the drawing. */
internal class DiagramViewport(naturalWidth: Float, naturalHeight: Float, private val size: IntSize) {
    private val fit = minOf(size.width / naturalWidth, size.height / naturalHeight)
    private val width = naturalWidth * fit
    private val height = naturalHeight * fit
    private val center = Offset(size.width / 2f, size.height / 2f)
    var zoom by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    val scale get() = fit * zoom
    val left get() = center.x - width * zoom / 2 + offset.x
    val top get() = center.y - height * zoom / 2 + offset.y

    fun transform(scale: Float, focus: Offset = center, pan: Offset = Offset.Zero) {
        if (!scale.isFinite() || !focus.isFinite || !pan.isFinite) return
        val next = (zoom * scale).coerceIn(1f, maxZoom)
        val pivot = focus - center
        val moved = pivot + (offset - pivot) * (next / zoom) + pan
        val dx = ((width * next - size.width) / 2).coerceAtLeast(0f)
        val dy = ((height * next - size.height) / 2).coerceAtLeast(0f)
        offset = Offset(moved.x.coerceIn(-dx, dx), moved.y.coerceIn(-dy, dy))
        zoom = next
    }
}

@Composable
internal fun ColumnScope.DiagramViewer(drawing: Drawing, label: String) = key(drawing.files) {
    val native = drawing.files.native
    var size by remember { mutableStateOf(IntSize.Zero) }
    val view = remember(size) {
        DiagramViewport(native?.width ?: drawing.bitmap.width.toFloat(), native?.height ?: drawing.bitmap.height.toFloat(), size)
    }
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { size = it }) {
        if (native != null && !failed && view.scale > 0f) Canvas(Modifier.matchParentSize()) {
            try {
                native.paintScaled(drawContext.canvas.nativeCanvas, view.scale, left = view.left, top = view.top)
            } catch (_: RuntimeException) {
                failed = true // Keep the preview if the hardware canvas cannot replay the scene.
            }
        } else if (!ready || failed) Image(drawing.bitmap, null, Modifier.matchParentSize().graphicsLayer {
            scaleX = view.zoom; scaleY = view.zoom
            translationX = view.offset.x; translationY = view.offset.y
        })
        if (native == null && !failed) AndroidView(
            factory = { context -> vectorView(context, drawing, { ready = true }, { failed = true }) },
            modifier = Modifier.matchParentSize(), onRelease = { it.destroy() },
            update = { web ->
                if (ready && size != IntSize.Zero) {
                    val frame = "${size.width} ${size.height} ${view.zoom} ${view.offset.x} ${view.offset.y}"
                    web.postWebMessage(WebMessage(frame), Uri.parse(viewer))
                }
            },
        )
        Box(Modifier.matchParentSize().semantics { contentDescription = label }
            .pointerInput(view) { detectTapGestures(onDoubleTap = { view.transform(if (view.zoom == 1f) 4f else 0f, it) }) }
            .pointerInput(view) { detectTransformGestures { focus, pan, scale, _ -> view.transform(scale, focus, pan) } })
    }
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton({ view.transform(.5f) }, enabled = view.zoom > 1f) { Text(stringResource(R.string.zoom_out)) }
        TextButton({ view.transform(0f) }, enabled = view.zoom > 1f) { Text(stringResource(R.string.reset_zoom)) }
        TextButton({ view.transform(2f) }, enabled = view.zoom < maxZoom) { Text(stringResource(R.string.zoom_in)) }
    }
}

/** Only the fixed viewer document runs. The SVG stays an inert image resource;
 * only numeric viewport coordinates are sent to the page. No Android JS bridge. */
@SuppressLint("SetJavaScriptEnabled")
private fun vectorView(context: Context, drawing: Drawing, ready: () -> Unit, failed: () -> Unit) = WebView(context).apply {
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    setBackgroundColor(android.graphics.Color.TRANSPARENT)
    settings.apply {
        blockNetworkLoads = true
        allowFileAccess = false
        allowContentAccess = false
        cacheMode = WebSettings.LOAD_NO_CACHE
        javaScriptEnabled = true
    }
    webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage) = true
    }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val url = request.url.toString()
            return when {
                request.isForMainFrame && url == viewer ->
                    WebResourceResponse("text/html", "utf-8", context.assets.open("diagram-view.html"))
                !request.isForMainFrame && url == "${viewer}diagram.svg" ->
                    WebResourceResponse("image/svg+xml", "utf-8", drawing.svgImage())
                else -> WebResourceResponse("text/plain", "utf-8", null)
            }
        }
        override fun onPageFinished(view: WebView, url: String) {
            if (url == viewer) view.evaluateJavascript("document.images[0].naturalWidth > 0") { loaded ->
                if (loaded == "true") ready() else failed()
            }
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) failed()
        }
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            failed()
            return true
        }
    }
    loadUrl(viewer)
}
