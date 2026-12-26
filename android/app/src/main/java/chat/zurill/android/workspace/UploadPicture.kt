package chat.zurill.android.workspace

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.Attachment
import chat.zurill.core.PreviewTransfer
import chat.zurill.core.Thumbnail
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.*

internal val LocalAutoplayImages = compositionLocalOf { false }

/** Only animated images need their encoded bytes after decoding the first frame.
 * Each visible player owns its drawable; two views never share playback or callbacks. */
internal class UploadImage(bitmap: ImageBitmap, val animation: ByteBuffer?) : CachedImage(bitmap) {
    override val bytes get() = super.bytes + (animation?.remaining() ?: 0)
}

internal suspend fun decodeUpload(bytes: ByteArray, maxSide: Int): UploadImage {
    var animated = false
    val still = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = maxSide) { animated = true }
    return UploadImage(still, if (animated) ByteBuffer.wrap(bytes) else null)
}

internal suspend fun decodeUpload(directory: File, write: PreviewTransfer, original: MediaOriginal? = null): UploadImage =
    withPreviewFile(directory, write) { file ->
        // Give codecs that need contiguous input (notably WebP) a direct memory
        // view of the file, so even the first frame needs no full encoded copy.
        val encoded = file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
        val source = ImageDecoder.createSource(encoded.duplicate())
        val side = if (original == null) INLINE_IMAGE_SIDE else FULL_IMAGE_SIDE
        var animated = false
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            animated = info.isAnimated
            val (width, height) = previewDimensions(info.size.width, info.size.height, side, animated)
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            decoder.setTargetSize(width, height)
        }.asImageBitmap()
        currentCoroutineContext().ensureActive()
        // Android continues reading an animation during playback. Share the file-backed
        // bytes between independent players, without retaining an open stream per row.
        val frames = encoded.takeIf { animated }
        if (original != null) withContext(Dispatchers.Main.immediate) {
            ensureActive()
            original.replacePlayback(ParcelFileDescriptor.dup(file.fd))
        }
        UploadImage(bitmap, frames)
    }

@Composable
internal fun BoxScope.UploadPicture(picture: UploadImage, label: String, modifier: Modifier, variant: Thumbnail? = null,
                                    compact: Boolean = false, original: Attachment? = null, onDemand: Boolean = false) {
    if (picture.animation == null && variant == null && original == null) return Image(picture.bitmap, label, modifier)
    val cache = LocalThumbnails.current
    var still by remember(cache, picture, original) {
        mutableStateOf(picture.animation == null && original != null && cache.upload(original.url)?.let { it.animation == null } == true)
    }
    if (still) return Image(picture.bitmap, label, modifier)
    // A WebP extension alone doesn't tell us whether the original moves. Never
    // probe it on scroll, even when automatic playback is enabled.
    val autoplay = !onDemand && LocalAutoplayImages.current
    var playing by remember(picture, autoplay) { mutableStateOf(autoplay) }
    var failed by remember(picture, variant, original) { mutableStateOf(false) }
    val active = LocalWindowInfo.current.isWindowFocused &&
        LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    val motion = playing && active && !failed
    var drawable by remember(picture, variant, original, motion) { mutableStateOf<AnimatedImageDrawable?>(null) }
    if (motion) LaunchedEffect(picture, variant, original) {
        try {
            // Zulip can return a still by default, even for an animated upload.
            val frames = if (picture.animation != null) picture else {
                cache.picture(original ?: requireNotNull(variant).file, variant, fallback = original != null, playback = true)
            }
            val bytes = frames.animation
            if (bytes == null) {
                still = true
                return@LaunchedEffect
            }
            drawable = withContext(Dispatchers.IO) {
                val source = ImageDecoder.createSource(bytes.duplicate())
                ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    // The first frame already passed the dimension limits and downsampling.
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                    decoder.setTargetSize(frames.bitmap.width, frames.bitmap.height)
                } as AnimatedImageDrawable
            }
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    val player = drawable
    if (player == null) Image(picture.bitmap, label, modifier)
    else key(player) {
        AndroidView(factory = { context -> ImageView(context).apply {
            contentDescription = label
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(player)
            player.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            player.start()
        } }, modifier = modifier, onRelease = {
            player.stop()
            it.setImageDrawable(null)
        })
    }
    val action = Modifier.align(Alignment.TopEnd).padding(6.dp)
    if (motion && player == null) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.BottomCenter))
    val description = stringResource(when {
        failed -> R.string.animation_error
        playing -> R.string.stop_animation
        else -> R.string.play_animation
    })
    fun toggle() { if (failed) failed = false else playing = !playing }
    if (compact && !failed) Surface(action, shape = control, color = palette.surfaceContainerHigh) {
        Tool(if (playing) R.drawable.ms_stop else R.drawable.ms_play_arrow, description, ::toggle)
    } else Button(::toggle, action.heightIn(min = 48.dp), shape = control,
        colors = ButtonDefaults.buttonColors(palette.surfaceContainerHigh, palette.onSurface)) {
        Text(description, style = type.labelLarge)
    }
}
