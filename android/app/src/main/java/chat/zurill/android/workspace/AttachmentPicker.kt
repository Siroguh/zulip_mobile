package chat.zurill.android.workspace

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import chat.zurill.android.R
import chat.zurill.core.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

/** Only this private cache subtree can be shared with a camera. Discard abandoned
 * captures from previous processes; their pending picker tokens no longer exist. */
class CameraProvider : FileProvider() {
    override fun onCreate(): Boolean {
        val directory = File(requireNotNull(context).cacheDir, "camera")
        cleanup.launch { directory.listFiles()?.filter { it.name != session }?.forEach { it.deleteRecursively() } }
        return super.onCreate()
    }

    internal companion object {
        private val session = UUID.randomUUID().toString()
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun photo(context: Context, token: String) = File(context.cacheDir, "camera/$session/$token.jpg")
        fun discard(file: File) { cleanup.launch { file.delete() } }
    }
}

/** Local previews belong only to the selection, never the workspace image cache. */
internal class VisualUpload(file: Upload, val thumbnail: suspend () -> ImageBitmap) :
    Upload(file.name, file.mime, file.size, file.open)

private fun File.capturedPhoto(): Upload {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType == "image/jpeg")
    return VisualUpload(Upload("photo.jpg", "image/jpeg", length(), ::inputStream)) {
        decodeImage(ImageDecoder.createSource(this), maxSide = 192)
    }
}

internal enum class AttachmentSource { Files, Media, Camera }

@Composable
internal fun rememberAttachmentPicker(tools: ComposerTools): (AttachmentSource) -> Unit {
    val activity = LocalActivity.current
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    DisposableEffect(tools, activity) {
        onDispose { if (activity?.isChangingConfigurations != true) pending?.let(tools::cancelPicker) }
    }
    fun selected(uris: List<Uri>, media: Boolean) {
        val token = pending ?: return
        pending = null
        tools.picked(token, uris.size, reviewSingle = media) { index ->
            if (index == 0) app.requireFileGrants(uris)
            val file = app.contentResolver.document(uris[index])
            if (!media) return@picked file
            require(file.mime?.substringBefore('/') in setOf("image", "video"))
            VisualUpload(file) {
                withContext(Dispatchers.IO) { app.contentResolver.loadThumbnail(uris[index], Size(192, 192), null).asImageBitmap() }
            }
        }
    }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { selected(it, false) }
    val media = rememberLauncherForActivityResult(PickMultipleVisualMedia(MAX_UPLOAD_FILES)) { selected(it, true) }
    val camera = rememberLauncherForActivityResult(TakePicture()) { success ->
        val token = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (!success) tools.cancelPicker(token)
        else tools.picked(token, 1, reviewSingle = true) { CameraProvider.photo(app, token).capturedPhoto() }
    }
    fun pick(source: AttachmentSource) {
        if (pending?.let(tools::isPicking) == true) return
        val token = UUID.randomUUID().toString()
        val photo = if (source == AttachmentSource.Camera) CameraProvider.photo(app, token) else null
        if (!tools.startPicker(token, photo?.let { { CameraProvider.discard(it) } })) return
        pending = token
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (source) {
                    AttachmentSource.Files -> files.launch(arrayOf("*/*"))
                    AttachmentSource.Media -> media.launch(PickVisualMediaRequest.Builder().setOrderedSelection(true).build())
                    AttachmentSource.Camera -> {
                        val output = withContext(Dispatchers.IO) {
                            val file = requireNotNull(photo)
                            file.parentFile?.mkdirs()
                            FileProvider.getUriForFile(app, "${app.packageName}.camera", file)
                        }
                        if (tools.isPicking(token)) camera.launch(output)
                    }
                }
            } catch (_: Exception) {
                pending = null
                tools.cancelPicker(token)
                ensureActive()
                Toast.makeText(app, R.string.picker_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }
    // Android also requires the declared camera permission for ACTION_IMAGE_CAPTURE.
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) pick(AttachmentSource.Camera)
    }
    return { source ->
        if (source == AttachmentSource.Camera && !app.cameraAllowed()) permission.launch(android.Manifest.permission.CAMERA)
        else pick(source)
    }
}

internal fun Context.hasCameraApp() = Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(packageManager) != null
