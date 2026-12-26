package chat.zurill.android.workspace

import android.content.ContentResolver
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.ActionButton
import kotlinx.coroutines.*

internal val legalSources = listOf("LazySodium-5.2.0.zip", "PublicSuffixList-5.5.1.zip")

// Keep the launcher and selected file alive independently of the visible lazy list items.
@Composable
internal fun rememberSourceExport(): ((String) -> Unit)? {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var writing by remember { mutableStateOf(false) }
    fun report(result: Int) = Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val name = pending
        pending = null
        if (uri != null && name != null && name in legalSources) {
            writing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                        context.assets.open("sources/$name").use { input ->
                            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { input.copyTo(it) }
                        }
                    }
                    report(R.string.file_saved)
                } catch (_: Exception) { ensureActive(); report(R.string.file_save_error) }
                finally { writing = false }
            }
        }
    }
    if (pending != null || writing) return null
    return { name ->
        pending = name
        try { picker.launch(name) }
        catch (_: RuntimeException) { pending = null; report(R.string.file_save_error) }
    }
}

@Composable
internal fun SourceButtons(save: ((String) -> Unit)?) {
    Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (name in legalSources) {
            ActionButton(stringResource(R.string.legal_save_source, name), enabled = save != null, secondary = true) {
                save?.invoke(name)
            }
        }
    }
}
