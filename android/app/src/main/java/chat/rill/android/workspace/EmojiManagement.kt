package chat.rill.android.workspace

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.*

@Composable
internal fun EmojiManagement(manager: EmojiManager, me: Long) {
    val panel by manager.panel.collectAsStateWithLifecycle()
    val state = panel ?: return
    val catalog = LocalEmoji.current
    var query by remember { mutableStateOf("") }
    var inactive by remember { mutableStateOf(false) }
    if (state.adding) {
        EmojiUpload(manager, state, catalog) { name, file ->
            query = ""
            inactive = false
            manager.upload(name, file)
        }
        return
    }
    val selected = state.removing
    if (selected != null) {
        AlertDialog(onDismissRequest = manager::back, containerColor = palette.surface,
            title = { Text(stringResource(R.string.deactivate_emoji), style = type.titleLarge) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.saving || state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                emojiImage(selected)?.let { Image(it, null, Modifier.size(56.dp)) }
                Text(stringResource(R.string.confirm_emoji_removal, selected.emoji.label))
                state.problem?.let { ProblemText(it) }
            } }, confirmButton = {
                TextButton(manager::confirmRemoval, enabled = !state.saving && !state.loading) {
                    Text(stringResource(R.string.deactivate_emoji), color = palette.error)
                }
            }, dismissButton = { TextButton(manager::back, enabled = !state.saving) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val matches = remember(catalog, inactive, query) {
        val term = emojiName(query.trim().trim(':'))
        val source = if (inactive) catalog.items.values.filter { it.inactive }.sortedBy { it.name } else catalog.active
        source.filter { it.name.contains(term, true) }
    }
    AlertDialog(onDismissRequest = manager::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.custom_emoji), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            Field(query, { query = it }, stringResource(R.string.emoji_name), icon = R.drawable.ms_search,
                trailing = { if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" } })
            Row(Modifier.fillMaxWidth().toggleable(inactive, role = Role.Checkbox) { inactive = it }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(inactive, null)
                Text(stringResource(R.string.inactive_emoji), style = type.bodyMedium)
            }
            if (!state.loading && matches.isEmpty()) Text(stringResource(if (query.isBlank()) R.string.empty else R.string.no_matches))
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(matches, key = { it.id }) { item ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        emojiImage(item)?.let { Image(it, null, Modifier.size(30.dp)) }
                        Text(item.emoji.label, Modifier.weight(1f), style = type.bodyLarge)
                        if (!state.loading && state.canRemove(item, me)) {
                            Tool(R.drawable.ms_close, stringResource(R.string.deactivate_named_emoji, item.name)) { manager.remove(item) }
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(manager::back) { Text(stringResource(R.string.close)) } },
        dismissButton = {
            if (state.problem != null) TextButton(manager::refresh) { Text(stringResource(R.string.retry)) }
            else if (state.canUpload) TextButton(manager::add, enabled = !state.loading) { Text(stringResource(R.string.add_emoji)) }
        })
}

private class PreparedEmoji(val image: ImageBitmap, val file: Upload)

// Freeze the exact bytes being previewed; document providers can change between preview and upload.
private suspend fun prepareEmoji(document: Upload) = withContext(Dispatchers.IO) {
    if ((document.size ?: 0) > emojiByteLimit) throw PreviewLimitExceeded()
    val bytes = document.open().use { it.readNBytes(emojiByteLimit + 1) }
    if (bytes.size > emojiByteLimit) throw PreviewLimitExceeded()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val mime = options.outMimeType
    require(mime in setOf("image/png", "image/gif", "image/jpeg", "image/webp"))
    val image = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 192)
    PreparedEmoji(image, Upload("emoji.${mime.substringAfter('/')}", mime, bytes.size.toLong()) { bytes.inputStream() })
}

@Composable
private fun EmojiUpload(manager: EmojiManager, state: EmojiPanel, catalog: EmojiCatalog, upload: (String, Upload) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var selected by remember { mutableStateOf<Uri?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var prepared by remember { mutableStateOf<PreparedEmoji?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { prepared = null; error = null; selected = uri; attempt++ }
    }
    LaunchedEffect(attempt) {
        val uri = selected ?: return@LaunchedEffect
        try {
            prepared = prepareEmoji(withContext(Dispatchers.IO) { resolver.document(uri) })
        } catch (_: PreviewLimitExceeded) {
            error = R.string.emoji_too_large
        } catch (_: Exception) {
            ensureActive()
            error = R.string.picture_error
        }
    }
    val name = emojiName(input)
    val valid = validEmojiName(name)
    val duplicate = name in catalog.names
    val busy = state.loading || state.saving || (selected != null && prepared == null && error == null)
    AlertDialog(onDismissRequest = manager::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.add_emoji), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (!state.canUpload && !busy) {
                if (state.problem != null) TextButton(manager::refresh) { Text(stringResource(R.string.retry)) }
                else ProblemText(Problem.Forbidden)
            }
            Field(input, { input = it }, stringResource(R.string.emoji_name), enabled = !state.saving)
            when {
                duplicate -> Text(stringResource(R.string.duplicate_emoji), color = palette.error, style = type.bodySmall)
                !valid -> Text(stringResource(R.string.emoji_name_hint), style = type.bodySmall,
                    color = if (name.isBlank()) palette.onSurfaceVariant else palette.error)
                else -> Text(":$name:", style = type.bodyMedium)
            }
            prepared?.let { Image(it.image, name, Modifier.size(76.dp).align(Alignment.CenterHorizontally)) }
            error?.let { Text(stringResource(it), style = type.bodySmall, color = palette.error) }
            ActionButton(stringResource(R.string.choose_picture), enabled = !busy, secondary = true) {
                picker.launch(arrayOf("image/png", "image/jpeg", "image/gif", "image/webp"))
            }
            Text(stringResource(R.string.emoji_file_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
        } }, confirmButton = {
            TextButton({ prepared?.let { upload(name, it.file) } }, enabled = !busy && state.canUpload && prepared != null && valid && !duplicate) {
                Text(stringResource(R.string.upload_emoji))
            }
        }, dismissButton = { TextButton(manager::back, enabled = !state.saving) { Text(stringResource(R.string.cancel)) } })
}
