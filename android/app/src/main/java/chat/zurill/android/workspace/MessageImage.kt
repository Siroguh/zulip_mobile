package chat.zurill.android.workspace

import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.io.File
import kotlinx.coroutines.ensureActive

internal open class CachedImage(val bitmap: ImageBitmap) {
    open val bytes get() = bitmap.width * bitmap.height * 4
}

internal class ThumbnailCache(downloads: Downloads? = null, directory: File? = null) : RememberObserver, DefaultLifecycleObserver {
    private val cache = object : LruCache<String, CachedImage>(8 * 1024 * 1024) {
        // Even a message full of tiny icons can retain at most 64 uploads here.
        override fun sizeOf(key: String, value: CachedImage) =
            (value.bytes + key.length * 2).coerceAtLeast(if (value is UploadImage) 128 * 1024 else 0)
    }
    fun get(key: String) = cache.get(key)?.bitmap
    fun upload(key: String) = cache.get(key) as? UploadImage
    val videos = downloads?.videoPreviews<ImageBitmap>(::get, ::put, ::decodeVideoStill)
    // Read-only views have a cache for local drawings but no download client.
    private val rasters = downloads?.inlineImages<UploadImage>(::upload, ::put) { write, _ ->
        decodeUpload(checkNotNull(directory), write)
    }
    suspend fun picture(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean, playback: Boolean = false) =
        checkNotNull(rasters).image(file, thumbnail, fallback) { !playback || it.animation != null }
    fun preview(file: Attachment): ImageBitmap? {
        upload(file.url)?.let { return it.bitmap }
        val directory = "/user_uploads/thumbnail/${file.url.removePrefix("/user_uploads/")}"
        return cache.snapshot().entries.lastOrNull { (path, image) ->
            image is UploadImage && path.substringBeforeLast('/') == directory
        }?.value?.bitmap
    }
    val diagrams = DiagramCache(reduce = Diagrams::compact)
    private var lifecycle: Lifecycle? = null

    // A render can outlive a row, but never the foreground workspace that requested it.
    fun observeDiagrams(owner: Lifecycle) {
        if (lifecycle === owner) return
        lifecycle?.removeObserver(this)
        lifecycle = owner
        owner.addObserver(this)
    }
    override fun onStop(owner: LifecycleOwner) = diagrams.stop()
    override fun onRemembered() = Unit
    override fun onAbandoned() = onForgotten()
    override fun onForgotten() {
        lifecycle?.removeObserver(this)
        lifecycle = null
        diagrams.close()
    }

    fun equation(key: String) = cache.get(key) as? Typeset
    fun put(key: String, bitmap: ImageBitmap) = put(key, CachedImage(bitmap))
    fun put(key: String, image: CachedImage) {
        if (image.bytes + key.length * 2 <= cache.maxSize()) cache.put(key, image)
    }
}

internal val LocalThumbnails = staticCompositionLocalOf<ThumbnailCache> { error("No workspace") }
internal val LocalPreviewSize = compositionLocalOf { PreviewSize.Normal }
// Only eligible live rows can load proxy media. Reviews opt into uploads separately.
internal val LocalLinkedMedia = compositionLocalOf<Boolean?> { null }
internal val LocalUploadReview = compositionLocalOf { false }

@Composable
internal fun previewWidth(ratio: Float) = (144.dp * LocalPreviewSize.current.percent / 100 * ratio).coerceAtMost(560.dp)

/** A composed frame can still be clipped by the transcript or an inner list. */
internal class PreviewViewport(initialRatio: Float? = null) {
    companion object {
        // A recycled row may restore its dimensions, never visibility or a decoded frame.
        val saver = Saver<PreviewViewport, Float>(save = { it.ratio }, restore = { PreviewViewport(it) })
    }
    private var onScreen by mutableStateOf(false)
    val modifier = Modifier.onGloballyPositioned { positioned(it.boundsInWindow()) }
    fun positioned(clipped: Rect) { onScreen = !clipped.isEmpty }
    fun active(focused: Boolean, state: Lifecycle.State) = onScreen && focused && state == Lifecycle.State.RESUMED

    val visible: Boolean
        @Composable get() = onScreen && active(LocalWindowInfo.current.isWindowFocused,
            LocalLifecycleOwner.current.lifecycle.currentStateAsState().value)

    var ratio by mutableStateOf(initialRatio)
        private set

    fun measured(bitmap: ImageBitmap) = measured(bitmap.width, bitmap.height)
    fun measured(width: Int, height: Int) {
        ratio = (width.toFloat() / height).coerceIn(1f, 3f)
    }
}

@Composable
internal fun rememberPicture(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean, visible: Boolean): Pair<UploadImage?, Boolean> {
    val cache = LocalThumbnails.current
    val path = thumbnail?.path ?: file.url
    var failed by remember(cache, path, thumbnail?.pending, fallback) { mutableStateOf(false) }
    if (!visible) return null to failed
    var picture by remember(cache, path, fallback) {
        mutableStateOf(cache.upload(path) ?: if (fallback) cache.upload(file.url) else null)
    }
    LaunchedEffect(cache, path, thumbnail?.pending, fallback) {
        if (failed || picture != null) return@LaunchedEffect
        try {
            val decoded = cache.picture(file, thumbnail, fallback)
            ensureActive()
            picture = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    return picture to failed
}

@Composable
internal fun MessageImage(image: InlineImage, organization: String) {
    if (LocalReadOnly.current) return
    val live = LocalLinkedMedia.current
    val uploadsOnly = LocalUploadReview.current
    if (live == false && !uploadsOnly) return
    val gif = if (uploadsOnly) null else remember(image, organization) { LinkedGif.from(image, organization) }
    if (gif != null) {
        if (!gif.proxied || live == true) GifPicture(gif)
        return
    }
    val file = remember(image.original, organization) { previewUpload(image.original, organization) }
    if (file == null) {
        if (uploadsOnly || live != true) return
        val media = remember(image, organization) { LinkedMedia.from(image, organization) }
        if (media != null) LinkedPicture(media)
        return
    }
    if (file.isVideo) {
        if (live == true && !uploadsOnly) VideoUploadPreview(file, image, organization)
        return
    }
    UploadPreview(file, image, organization, fallback = uploadsOnly || live == true)
}

/** Called only after validating an upload against the current workspace. */
@Composable
internal fun UploadPreview(file: Attachment, image: InlineImage, organization: String, fallback: Boolean) {
    if (LocalReadOnly.current) return
    if (file.name.endsWith(".svg", ignoreCase = true)) {
        if (fallback) SvgUploadPreview(file)
        return
    }
    val downloads = LocalDownloads.current
    // History can arrive before registration publishes the organization's formats.
    val format = if (image.pending) downloads.pendingThumbnailFormat.collectAsStateWithLifecycle().value else null
    val thumbnail = remember(image, organization, format) { Thumbnail.from(image, organization, format) }
    if (thumbnail == null && !fallback) return
    val animated = if (image.animated) downloads.animatedThumbnailFormat.collectAsStateWithLifecycle().value else null
    val variant = remember(image, organization, animated) { Thumbnail.animation(image, organization, animated) }
    val unmarkedWebP = thumbnail?.webPOnDemand(image) == true
    val motion = file.takeIf { fallback && thumbnail != null && !image.knownStill &&
        (image.animated || file.name.endsWith(".gif", true) || unmarkedWebP) }
    val viewport = rememberSaveable(downloads, file, saver = PreviewViewport.saver) { PreviewViewport() }
    val visible = viewport.visible
    val (picture, failed) = rememberPicture(file, thumbnail, fallback, visible)
    if (picture != null && image.ratio == null) SideEffect { viewport.measured(picture.bitmap) }
    val open = stringResource(R.string.open_image, file.name)
    val ratio = (image.ratio ?: viewport.ratio ?: 1.6f).coerceIn(1f, 3f)
    Row(Modifier.widthIn(max = previewWidth(ratio) + 48.dp).fillMaxWidth()) {
        Box(Modifier.weight(1f).aspectRatio(ratio).then(viewport.modifier).clip(control)
            .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
            .clickable(onClickLabel = open) { downloads.open(file) }, contentAlignment = Alignment.Center) {
            val ready = picture
            when {
                ready != null -> UploadPicture(ready, file.name, Modifier.fillMaxSize(), variant, compact = true,
                    original = motion, onDemand = unmarkedWebP && ready.animation == null)
                failed -> Text(open, Modifier.padding(12.dp), style = type.labelLarge, color = palette.secondary)
                else -> if (visible) CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
        ShareAttachment(downloads, file)
    }
}

/** A sender can paste a tracking URL. Only contact the named provider on an explicit tap. */
@Composable
private fun GifPicture(image: LinkedGif) {
    val url = image.original
    val provider = image.provider
    val downloads = LocalDownloads.current
    val cache = LocalThumbnails.current
    val viewport = rememberSaveable(cache, image.path, saver = PreviewViewport.saver) { PreviewViewport() }
    val visible = viewport.visible
    var picture by remember(cache, url, visible) { mutableStateOf(if (visible) cache.upload(url) else null) }
    var loading by remember(cache, image.path, visible) { mutableStateOf(false) }
    var failed by remember(cache, image.path) { mutableStateOf(false) }
    if (loading) LaunchedEffect(cache, image.path) {
        try {
            val decoded = downloads.linkedGif(image) { decodeUpload(it, 1080) }
            ensureActive()
            cache.put(url, decoded)
            picture = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true
        } finally { loading = false }
    }
    val ready = picture
    if (ready != null) SideEffect { viewport.measured(ready.bitmap) }
    val ratio = viewport.ratio
    val frame = if (ratio == null) Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp) else
        Modifier.widthIn(max = previewWidth(ratio)).fillMaxWidth().aspectRatio(ratio)
    Box(frame.then(viewport.modifier), contentAlignment = Alignment.Center) {
        if (!visible) return@Box
        if (ready != null && ratio != null) {
            Box(Modifier.fillMaxSize().clip(control).background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)) {
                UploadPicture(ready, stringResource(R.string.gif_provider, provider.label), Modifier.fillMaxSize(), compact = true)
            }
        } else if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        else TextButton({ loading = true }) {
            val source = if (image.proxied) stringResource(R.string.gif_proxy) else provider.label
            Text(stringResource(if (failed) R.string.gif_retry else R.string.gif_load, source))
        }
    }
}
