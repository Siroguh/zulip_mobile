package chat.zurill.android.workspace

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.PreviewLimitExceeded
import chat.zurill.core.playbackLimitMiB
import java.io.File
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.*

/** Each grant names one immutable file. The recipient may open it after Zurill is backgrounded. */
class ExportProvider : FileProvider() {
    override fun onCreate(): Boolean {
        val root = File(requireNotNull(context).cacheDir, "exports")
        cleanup.launch { root.listFiles()?.forEach { expire(it) } }
        return super.onCreate()
    }

    override fun getType(uri: Uri): String? = when (uri.lastPathSegment?.substringAfterLast('.')?.lowercase()) {
        "svg" -> "image/svg+xml"
        "csv" -> "text/csv"
        else -> super.getType(uri)
    }

    internal companion object {
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun expire(directory: File) {
            cleanup.launch {
                val lifetime = 60 * 60 * 1000L
                delay((directory.lastModified() + lifetime - System.currentTimeMillis()).coerceIn(0, lifetime))
                directory.deleteRecursively()
            }
        }
    }
}

internal class Export(val label: Int, val name: String, val write: suspend (OutputStream) -> Unit)

private suspend fun Context.share(export: Export) {
    val directory = File(cacheDir, "exports/${UUID.randomUUID()}")
    var launched = false
    try {
        val send = withContext(Dispatchers.IO) {
            val name = export.name
            require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() })
            check(directory.mkdirs())
            val file = File(directory, name)
            file.outputStream().buffered().use { export.write(it) }
            check(file.length() > 0)
            val uri = FileProvider.getUriForFile(this@share, "$packageName.exports", file)
            Intent(Intent.ACTION_SEND).apply {
                type = contentResolver.getType(uri) ?: "application/octet-stream"
                clipData = ClipData.newUri(contentResolver, name, uri)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        currentCoroutineContext().ensureActive()
        startActivity(Intent.createChooser(send, null))
        launched = true
    } finally {
        if (launched) ExportProvider.expire(directory)
        else withContext(NonCancellable + Dispatchers.IO) { directory.deleteRecursively() }
    }
}

/** A single file goes directly to Android. When several formats exist, pick one first. */
@Composable
internal fun ShareFiles(files: List<Export>, icon: Int, source: String? = null, sourceLabel: Int = R.string.share_code,
                        card: (@Composable ((Export) -> Unit) -> Unit)? = null) {
    val context = LocalContext.current
    val tooLarge = stringResource(R.string.share_media_large, playbackLimitMiB)
    val failed = stringResource(R.string.share_file_error)
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    fun share(file: Export?) {
        open = false
        if (job != null) return
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (file != null) context.share(file) else if (source != null && source.length > 65_536) {
                    val name = if (sourceLabel == R.string.share_code) "code.txt" else "text.txt"
                    context.share(Export(sourceLabel, name) { it.write(source.encodeToByteArray()) })
                } else {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, source)
                    context.startActivity(Intent.createChooser(send, null))
                }
            } catch (e: Exception) {
                ensureActive()
                val message = if (e is PreviewLimitExceeded) tooLarge else failed
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } finally { job = null }
        }
        job?.start()
    }
    if (job != null) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(36.dp), strokeWidth = 2.dp)
            Tool(R.drawable.ms_close, stringResource(R.string.share_cancel)) { job?.cancel() }
        }
    } else Box {
        Tool(R.drawable.ms_share, stringResource(icon)) {
            if (card == null && (files.isEmpty() || source == null && files.size == 1)) share(files.singleOrNull()) else open = true
        }
        DropdownMenu(open, { open = false }, containerColor = palette.surface) {
            card?.invoke { share(it) }
            for (file in files) DropdownMenuItem(text = { Text(stringResource(file.label)) }, onClick = { share(file) })
            if (source != null) DropdownMenuItem(text = { Text(stringResource(sourceLabel)) }, onClick = { share(null) })
        }
    }
}
