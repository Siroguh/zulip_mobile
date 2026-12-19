package chat.rill.android.workspace

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private fun ImageBitmap.crop(position: Float): IntOffset {
    val length = minOf(width, height)
    return IntOffset(((width - length) * position).roundToInt(), ((height - length) * position).roundToInt())
}

private suspend fun ImageBitmap.encode(position: Float, maxMiB: Int) = withContext(Dispatchers.Default) {
    val offset = crop(position)
    val length = minOf(width, height)
    val square = Bitmap.createBitmap(asAndroidBitmap(), offset.x, offset.y, length, length)
    val limit = maxMiB * 1048576L
    var side = minOf(length, 1024)
    val output = ByteArrayOutputStream()
    do {
        output.reset()
        val scaled = Bitmap.createScaledBitmap(square, side, side, true)
        check(scaled.compress(Bitmap.CompressFormat.PNG, 100, output))
        side /= 2
    } while (output.size() > limit && side > 0)
    check(output.size() <= limit)
    output.toByteArray()
}

@Composable
internal fun ProfilePicture(profile: Profile, state: ProfileState, profiles: Profiles, settings: Change.AvatarSettings?) {
    PictureEditor(profile.avatar, settings?.maxMiB, profiles.canChangePicture(profile, settings), state.busy, state.problem,
        profiles::previewAvatar, profiles::savePicture, profiles::back)
}

@Composable
internal fun PictureEditor(avatar: String?, maxMiB: Int?, editable: Boolean, saving: Boolean, problem: Problem?,
                           load: suspend () -> ByteArray, save: (ByteArray?) -> Unit, back: () -> Unit, bot: Person? = null) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<ImageBitmap?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var position by remember { mutableFloatStateOf(0.5f) }
    var loading by remember { mutableStateOf(false) }
    var encoding by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { preview = null; selected = uri; attempt++ }
    }
    LaunchedEffect(selected, attempt, avatar) {
        val uri = selected
        preview = null
        failed = false
        position = 0.5f
        if (uri == null && avatar == null) return@LaunchedEffect
        loading = true
        try {
            preview = if (uri == null) decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(load())))
            else {
                require(uri.scheme == "content")
                decodeImage(ImageDecoder.createSource(resolver, uri), software = true)
            }
        } catch (_: Exception) {
            ensureActive()
            failed = true
        } finally { loading = false }
    }
    val image = preview
    val busy = saving || encoding
    val title = stringResource(R.string.profile_picture)
    if (removing && editable) {
        AlertDialog(onDismissRequest = { removing = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.reset_picture), style = type.titleLarge) },
            text = { Text(stringResource(R.string.reset_picture_note)) },
            confirmButton = { TextButton({ removing = false; save(null) }) {
                Text(stringResource(R.string.reset_picture), color = palette.error)
            } }, dismissButton = { TextButton({ removing = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (bot != null) Text(stringResource(R.string.user_identity, bot.name, bot.id), style = type.titleSmall)
            if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (image != null) {
                Canvas(Modifier.size(208.dp).semantics { contentDescription = title }) {
                    val side = minOf(image.width, image.height)
                    drawImage(image, srcOffset = image.crop(position), srcSize = IntSize(side, side),
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
                }
                if (selected != null && image.width != image.height) {
                    val label = stringResource(R.string.crop_position)
                    Text(label, style = type.titleSmall)
                    Slider(position, { position = it }, Modifier.semantics { contentDescription = label }, enabled = !busy)
                }
            } else if (!loading && !failed) Text(stringResource(R.string.default_picture))
            if (failed) {
                Text(stringResource(R.string.picture_error), color = palette.error)
                TextButton({ attempt++ }, enabled = !busy) { Text(stringResource(R.string.retry)) }
            }
            problem?.let { ProblemText(it) }
            if (editable) {
                if (maxMiB != null && maxMiB > 0) {
                    ActionButton(stringResource(R.string.choose_picture), enabled = !busy, secondary = true) {
                        picker.launch(arrayOf("image/*"))
                    }
                }
                if (bot == null && avatar != null) TextButton({ removing = true }, enabled = !busy) {
                    Text(stringResource(R.string.reset_picture), color = palette.error)
                }
            }
        } }, confirmButton = {
            if (editable && selected != null && image != null && maxMiB != null && maxMiB > 0) TextButton({
                encoding = true
                scope.launch {
                    try { save(image.encode(position, maxMiB)) }
                    catch (_: Exception) { ensureActive(); failed = true }
                    finally { encoding = false }
                }
            }, enabled = !busy && !loading) { Text(stringResource(R.string.save)) }
        }, dismissButton = { TextButton(back, enabled = !busy) { Text(stringResource(R.string.back)) } })
}
