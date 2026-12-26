package chat.zurill.android.workspace

import android.content.Context
import android.view.View
import android.webkit.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.roundToInt

@Composable
internal fun SvgUploadPreview(file: Attachment) {
    val downloads = LocalDownloads.current
    key(downloads, file) {
        val cache = downloads.svgPreviews
        var image by remember { mutableStateOf<SvgPreview?>(null) }
        var ratio by remember { mutableFloatStateOf(cache.cached(file.url)?.ratio?.coerceIn(1f, 3f) ?: 1.6f) }
        var failed by remember { mutableStateOf(false) }
        Row(Modifier.widthIn(max = previewWidth(ratio) + 48.dp).fillMaxWidth()) {
            if (failed) {
                TextButton({ downloads.open(file) }, Modifier.weight(1f)) { Text(stringResource(R.string.save_file)) }
            } else SvgPicture(file.name, image, Modifier.weight(1f).aspectRatio(ratio), failed = { failed = true }, load = {
                val loaded = cache.image(file.url)
                if (loaded == null) failed = true else {
                    ratio = loaded.ratio.coerceIn(1f, 3f)
                    image = loaded
                }
            }, release = { image = null }) { close ->
                TextButton({ close(); downloads.open(file) }) { Text(stringResource(R.string.save_file)) }
                ShareAttachment(downloads, file)
            }
            ShareAttachment(downloads, file)
        }
    }
}

/** Local readers supply a validated drawing directly, without a workspace or download actions. */
@Composable
internal fun SvgPicture(name: String, image: SvgPreview?, modifier: Modifier, failed: () -> Unit,
                        open: (() -> Unit)? = null, load: (suspend () -> Unit)? = null,
                        release: (() -> Unit)? = null,
                        actions: @Composable (() -> Unit) -> Unit = {}) {
    var visible by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val autoplay = LocalAutoplayImages.current
    var playing by remember(autoplay) { mutableStateOf(autoplay) }
    val active = visible && !expanded && foreground()
    if ((visible || expanded) && release != null) DisposableEffect(Unit) { onDispose { release() } }
    val label = stringResource(R.string.open_image, name)
    Box(modifier.clip(control).background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
        .onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }, contentAlignment = Alignment.Center) {
        if (active && image != null) SvgImage(image, playing, Modifier.matchParentSize(), failed)
        if (active && image == null && load != null) {
            LaunchedEffect(Unit) { load() }
            CircularProgressIndicator(Modifier.size(24.dp))
        }
        Box(Modifier.matchParentSize().semantics { contentDescription = label }
            .clickable(enabled = image != null, onClick = open ?: { expanded = true }))
        if (image?.animation != null) Surface(Modifier.align(Alignment.TopEnd).padding(6.dp), shape = control,
            color = palette.surfaceContainerHigh) { SvgPlayback(playing) { playing = !playing } }
    }
    if (expanded && image != null) SvgViewer(name, image, playing, toggle = { playing = !playing },
        close = { expanded = false }, failed = { expanded = false; failed() }, actions = actions)
}

@Composable
private fun foreground() = LocalWindowInfo.current.isWindowFocused &&
    LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED

@Composable
private fun SvgPlayback(playing: Boolean, toggle: () -> Unit) {
    Tool(if (playing) R.drawable.ms_stop else R.drawable.ms_play_arrow,
        stringResource(if (playing) R.string.stop_animation else R.string.play_animation), toggle)
}

@Composable
private fun SvgViewer(name: String, image: SvgPreview, playing: Boolean, toggle: () -> Unit,
                      close: () -> Unit, failed: () -> Unit, actions: @Composable (() -> Unit) -> Unit) = DisableSelection {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                    Text(name, Modifier.weight(1f), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    actions(close)
                }
                HorizontalDivider(color = palette.outlineVariant)
                var size by remember { mutableStateOf(IntSize.Zero) }
                val viewport = remember(size) { SvgViewport(image.ratio, size) }
                Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().onSizeChanged { size = it }) {
                    if (foreground()) SvgImage(image, playing, Modifier.matchParentSize().graphicsLayer {
                        scaleX = viewport.zoom; scaleY = viewport.zoom
                        translationX = viewport.offset.x; translationY = viewport.offset.y
                    }, failed)
                    Box(Modifier.matchParentSize().semantics { contentDescription = name }
                        .pointerInput(viewport) { detectTapGestures(onDoubleTap = {
                            viewport.transform(if (viewport.zoom == 1f) 3f else 0f, it)
                        }) }.pointerInput(viewport) { detectTransformGestures { focus, pan, scale, _ ->
                            viewport.transform(scale, focus, pan)
                        } })
                }
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    if (image.animation != null) SvgPlayback(playing, toggle)
                    TextButton({ viewport.transform(.5f) }, enabled = viewport.zoom > 1f) { Text(stringResource(R.string.zoom_out)) }
                    TextButton({ viewport.transform(0f) }, enabled = viewport.zoom > 1f) { Text(stringResource(R.string.reset_zoom)) }
                    TextButton({ viewport.transform(2f) }, enabled = viewport.zoom < 8f) { Text(stringResource(R.string.zoom_in)) }
                }
            }
        }
    }
}

private class SvgViewport(ratio: Float, private val size: IntSize) {
    private val width = minOf(size.width.toFloat(), size.height * ratio)
    private val height = minOf(size.height.toFloat(), size.width / ratio)
    private val center = Offset(size.width / 2f, size.height / 2f)
    var zoom by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)

    fun transform(scale: Float, focus: Offset = center, pan: Offset = Offset.Zero) {
        val next = (zoom * scale).coerceIn(1f, 8f)
        val pivot = focus - center
        val moved = pivot + (offset - pivot) * (next / zoom) + pan
        val dx = ((width * next - size.width) / 2).coerceAtLeast(0f)
        val dy = ((height * next - size.height) / 2).coerceAtLeast(0f)
        offset = Offset(moved.x.coerceIn(-dx, dx), moved.y.coerceIn(-dy, dy))
        zoom = next
    }
}

private const val svgOrigin = "https://svg.zurill.invalid"
private const val css = "body{margin:0;overflow:hidden}img{display:block;object-fit:contain;pointer-events:none}"
private val styleHash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(css.encodeToByteArray()))

// Compose-hosted WebViews can resolve percentage heights to zero. Use the measured size in CSS pixels.
private fun page(imageUrl: String, size: IntSize, density: Float): String {
    fun pixels(value: Int) = (value / density).roundToInt().coerceAtLeast(1)
    return """<!doctype html><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1"><style>$css</style>
        <img alt="" width="${pixels(size.width)}" height="${pixels(size.height)}" src="$imageUrl">"""
}

@Composable
private fun SvgImage(image: SvgPreview, playing: Boolean, modifier: Modifier, failed: () -> Unit) {
    val animate = playing && image.animation != null
    var size by remember { mutableStateOf(IntSize.Zero) }
    AndroidView<View>(factory = { context ->
        try { isolatedView(context) } catch (_: RuntimeException) {
            // WebView may be disabled or temporarily unavailable during a provider update.
            failed()
            View(context)
        }
    }, modifier = modifier.onSizeChanged { size = it }, onRelease = { (it as? WebView)?.destroy() }, update = { view ->
        val drawing = animate to size
        if (view is WebView && size.width > 0 && size.height > 0 && view.tag != drawing) {
            view.tag = drawing
            val resource = if (animate) requireNotNull(image.animation) else image.still
            view.loadDrawing(resource, animate, size, failed)
        }
    })
}

private fun isolatedView(context: Context) = WebView(context).apply {
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    isSaveEnabled = false
    isFocusable = false
    isLongClickable = false
    isEnabled = false
    setBackgroundColor(android.graphics.Color.TRANSPARENT)
    settings.apply {
        javaScriptEnabled = false
        domStorageEnabled = false
        allowContentAccess = false
        allowFileAccess = false
        blockNetworkLoads = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        setGeolocationEnabled(false)
        setSupportZoom(false)
    }
    webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage) = true
    }
}

private fun WebView.loadDrawing(resource: SvgResource, animate: Boolean, size: IntSize, failed: () -> Unit) {
    val documentUrl = if (animate) "$svgOrigin/animated" else "$svgOrigin/still"
    val imageUrl = "$documentUrl.svg"
    val html = page(imageUrl, size, resources.displayMetrics.density)
    val policy = "sandbox; default-src 'none'; base-uri 'none'; form-action 'none'"
    val headers = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")
    webViewClient = object : WebViewClient() {
        private fun accepts(request: WebResourceRequest): Boolean {
            val expected = if (request.isForMainFrame) documentUrl else imageUrl
            return request.method == "GET" && request.url.toString() == expected
        }
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            if (!accepts(request)) return WebResourceResponse("text/plain", "utf-8", null)
            return if (request.isForMainFrame) {
                WebResourceResponse("text/html", "utf-8", 200, "OK",
                    headers + ("Content-Security-Policy" to "$policy; img-src $imageUrl; style-src 'sha256-$styleHash'"),
                    html.byteInputStream())
            } else {
                WebResourceResponse("image/svg+xml", "utf-8", 200, "OK",
                    headers + ("Content-Security-Policy" to policy), resource.open())
            }
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (accepts(request)) failed()
        }
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            failed()
            return true
        }
    }
    loadUrl(documentUrl)
}
