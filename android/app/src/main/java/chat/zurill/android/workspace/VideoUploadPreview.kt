package chat.zurill.android.workspace

import android.graphics.ImageDecoder
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive

// Only the connected transcript and its lookup results can request a video still.
internal val LocalVideoPreviews = compositionLocalOf<VideoPreviews<ImageBitmap>?> { null }

internal suspend fun decodeVideoStill(bytes: ByteArray, thumbnail: Boolean): ImageBitmap =
    if (thumbnail) decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 1080)
    else videoFrame(bytes).bitmap

@Composable
internal fun VideoUploadPreview(file: Attachment, image: InlineImage, organization: String) {
    val downloads = LocalDownloads.current
    val videos = LocalVideoPreviews.current ?: return
    val thumbnail = remember(image, organization) { Thumbnail.video(image, organization) }
    val viewport = remember(videos, file) { PreviewViewport() }
    val visible = viewport.visible
    val ratio = viewport.ratio ?: 16 / 9f
    val play = stringResource(R.string.play_video)
    var failed by remember(videos, file, thumbnail) { mutableStateOf(false) }
    Row(Modifier.widthIn(max = previewWidth(ratio) + 48.dp).fillMaxWidth()) {
        Box(Modifier.weight(1f).heightIn(min = 48.dp).aspectRatio(ratio).then(viewport.modifier).clip(control)
            .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
            .clickable(enabled = visible, role = Role.Button, onClickLabel = play) { downloads.playVideo(file) },
            contentAlignment = Alignment.Center) {
            if (!visible) return@Box
            var frame by remember(videos, file, thumbnail) { mutableStateOf<ImageBitmap?>(null) }
            if (!failed) LaunchedEffect(videos, file, thumbnail) {
                try {
                    val bitmap = videos.frame(file, thumbnail)
                    ensureActive()
                    viewport.measured(bitmap)
                    frame = bitmap
                } catch (_: Exception) {
                    ensureActive()
                    failed = true
                }
            }
            val still = frame
            if (still != null) Image(still, null, Modifier.fillMaxSize())
            Surface(Modifier.align(if (still == null) Alignment.Center else Alignment.BottomStart).padding(8.dp),
                shape = control, color = palette.primary, contentColor = palette.onPrimary) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Symbol(R.drawable.ms_play_arrow)
                    Text(play, Modifier.padding(start = 4.dp), style = type.labelLarge)
                }
            }
        }
        ShareAttachment(downloads, file)
    }
}
