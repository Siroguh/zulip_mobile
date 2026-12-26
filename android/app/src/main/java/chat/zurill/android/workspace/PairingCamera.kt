package chat.zurill.android.workspace

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LocalLifecycleOwner
import chat.zurill.android.R
import chat.zurill.android.ui.*
import java.util.concurrent.Executors

internal fun Context.cameraAllowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun PairingCamera(close: () -> Unit, scanned: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val camera = remember(context) { LifecycleCameraController(context) }
    var failed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(scanned)
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(R.string.writer_scan), style = type.titleLarge) },
        text = {
            if (failed) Text(stringResource(R.string.writer_camera_error))
            else AndroidView(factory = { PreviewView(it).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                controller = camera
            } }, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
        }, confirmButton = { WriterAction(R.drawable.ms_close, R.string.cancel, click = close) })

    DisposableEffect(camera, owner) {
        var active = true
        val executor = Executors.newSingleThreadExecutor()
        try {
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            camera.setImageAnalysisAnalyzer(executor) { frame ->
                try {
                    val plane = frame.planes.first()
                    val bytes = ByteArray(plane.buffer.remaining())
                    plane.buffer.get(bytes)
                    val link = readPairingQr(bytes, frame.width, frame.height, plane.rowStride)
                    if (link != null) context.mainExecutor.execute {
                        if (active) {
                            active = false
                            latest(link)
                        }
                    }
                } catch (_: RuntimeException) {
                    context.mainExecutor.execute { if (active) failed = true }
                } finally {
                    frame.close()
                }
            }
            camera.bindToLifecycle(owner)
            val ready = camera.initializationFuture
            ready.addListener({
                if (active && runCatching { ready.get() }.isFailure) failed = true
            }, context.mainExecutor)
        } catch (_: Exception) {
            failed = true
        }
        onDispose {
            active = false
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            executor.shutdown()
        }
    }
}
