package chat.rill.android.workspace

import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.ensureActive

internal open class CachedImage(val bitmap: ImageBitmap) {
    open val bytes get() = bitmap.width * bitmap.height * 4
}

internal class ThumbnailCache(downloads: Downloads? = null) {
    private val cache = object : LruCache<String, CachedImage>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedImage) = value.bytes + key.length * 2
    }
    fun get(key: String) = cache.get(key)?.bitmap
    fun upload(key: String) = cache.get(key) as? UploadImage
    // Read-only views have a cache for local drawings but no download client.
    private val rasters = downloads?.inlineImages<UploadImage>(::upload, ::put) { bytes, _ -> decodeUpload(bytes, 720) }
    suspend fun picture(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean, playback: Boolean = false) =
        checkNotNull(rasters).image(file, thumbnail, fallback) { !playback || it.animation != null }
    fun preview(file: Attachment): ImageBitmap? {
        upload(file.url)?.let { return it.bitmap }
        val directory = "/user_uploads/thumbnail/${file.url.removePrefix("/user_uploads/")}"
        return cache.snapshot().entries.lastOrNull { (path, image) ->
            image is UploadImage && path.substringBeforeLast('/') == directory
        }?.value?.bitmap
    }
    fun diagram(key: String) = cache.get(key) as? Drawing
    fun equation(key: String) = cache.get(key) as? Typeset
    fun put(key: String, bitmap: ImageBitmap) = put(key, CachedImage(bitmap))
    fun put(key: String, image: CachedImage) { cache.put(key, image) }
}

internal val LocalThumbnails = staticCompositionLocalOf<ThumbnailCache> { error("No workspace") }
internal val LocalPreviewSize = compositionLocalOf { PreviewSize.Normal }
// Only eligible live rows can load proxy media. Reviews opt into uploads separately.
internal val LocalLinkedMedia = compositionLocalOf<Boolean?> { null }
internal val LocalUploadReview = compositionLocalOf { false }

@Composable
internal fun previewWidth(ratio: Float) = (144.dp * LocalPreviewSize.current.percent / 100 * ratio).coerceAtMost(560.dp)

@Composable
internal fun rememberThumbnail(thumbnail: Thumbnail): Pair<UploadImage?, Boolean> =
    rememberPicture(thumbnail.file, thumbnail, fallback = false)

@Composable
private fun rememberPicture(file: Attachment, thumbnail: Thumbnail?, fallback: Boolean): Pair<UploadImage?, Boolean> {
    val cache = LocalThumbnails.current
    val path = thumbnail?.path ?: file.url
    var picture by remember(cache, path, fallback) {
        mutableStateOf(cache.upload(path) ?: if (fallback) cache.upload(file.url) else null)
    }
    var failed by remember(cache, path, thumbnail?.pending, fallback) { mutableStateOf(false) }
    val visible = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(cache, path, thumbnail?.pending, fallback, visible) {
        if (!visible || failed || picture != null) return@LaunchedEffect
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
    val (picture, failed) = rememberPicture(file, thumbnail, fallback)
    val open = stringResource(R.string.open_image, file.name)
    val ratio = (image.ratio ?: picture?.bitmap?.let { it.width.toFloat() / it.height } ?: 1.6f).coerceIn(1f, 3f)
    Row(Modifier.widthIn(max = previewWidth(ratio) + 48.dp).fillMaxWidth()) {
        Box(Modifier.weight(1f).aspectRatio(ratio).clip(control)
            .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
            .clickable(onClickLabel = open) { downloads.open(file) }, contentAlignment = Alignment.Center) {
            val ready = picture
            when {
                ready != null -> UploadPicture(ready, file.name, Modifier.fillMaxSize(), variant, compact = true,
                    original = motion, onDemand = unmarkedWebP && ready.animation == null)
                failed -> Text(open, Modifier.padding(12.dp), style = type.labelLarge, color = palette.secondary)
                else -> CircularProgressIndicator(Modifier.size(24.dp))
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
    var picture by remember(cache, url) { mutableStateOf(cache.upload(url)) }
    var loading by remember(cache, image.path) { mutableStateOf(false) }
    var failed by remember(cache, image.path) { mutableStateOf(false) }
    if (loading) LaunchedEffect(cache, image.path) {
        try {
            val decoded = downloads.linkedGif(image) { decodeUpload(it, 720) }
            ensureActive()
            cache.put(url, decoded)
            picture = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true
        } finally { loading = false }
    }
    val ready = picture
    if (ready != null) {
        val ratio = (ready.bitmap.width.toFloat() / ready.bitmap.height).coerceIn(1f, 3f)
        Box(Modifier.widthIn(max = previewWidth(ratio)).fillMaxWidth().aspectRatio(ratio)
            .clip(control).background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)) {
            UploadPicture(ready, stringResource(R.string.gif_provider, provider.label), Modifier.fillMaxSize(), compact = true)
        }
    } else if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    else TextButton({ loading = true }) {
        val source = if (image.proxied) stringResource(R.string.gif_proxy) else provider.label
        Text(stringResource(if (failed) R.string.gif_retry else R.string.gif_load, source))
    }
}
