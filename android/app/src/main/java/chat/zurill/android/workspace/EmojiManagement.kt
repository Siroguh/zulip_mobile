package chat.zurill.android.workspace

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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.*

@Composable
internal fun EmojiManagement(manager: EmojiManager, me: Long, muted: Set<Long>?) {
    val panel by manager.panel.collectAsStateWithLifecycle()
    val state = panel ?: return
    val catalog = LocalEmoji.current
    val creators by manager.creators.collectAsStateWithLifecycle()
    val filter = state.filter
    val (query, inactive, creator) = filter
    val list = remember(filter) { LazyListState() }
    val directory = creators.takeIf { creator != null && creator != EmojiCreator.Unknown }
    var matches by remember(catalog, directory, muted, filter) { mutableStateOf<List<CustomEmoji>?>(null) }
    LaunchedEffect(catalog, directory, muted, filter) {
        matches = creators.matching(catalog, filter, muted)
    }
    if (state.choosingCreator) {
        CreatorPicker(catalog, creators, inactive, muted, creator, manager::resolveCreators, manager::back) {
            manager.filter(filter.copy(creator = it))
        }
        return
    }
    if (state.adding) {
        EmojiUpload(manager, state, catalog, manager::upload)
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
    AlertDialog(onDismissRequest = manager::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.custom_emoji), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            val focus = LocalFocusManager.current
            if (state.loading || creators.loading || matches == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            Field(query, { manager.filter(filter.copy(query = it)) }, stringResource(R.string.emoji_name), icon = R.drawable.ms_search) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) {
                    manager.filter(filter.copy(query = ""))
                }
            }
            LazyColumn(Modifier.heightIn(max = 472.dp), state = list) {
                item {
                    Row(Modifier.fillMaxWidth().toggleable(inactive, role = Role.Checkbox) {
                        manager.filter(filter.copy(inactive = it))
                    }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Checkbox(inactive, null)
                        Text(stringResource(R.string.inactive_emoji), style = type.bodyMedium)
                    }
                    GroupRow(stringResource(R.string.emoji_creator), creatorLabel(creator, creators, muted)) {
                        focus.clearFocus()
                        manager.pickCreator()
                    }
                    if (creators.problem != null) CreatorProblem(manager::resolveCreators)
                    if (!state.loading && !creators.loading && matches?.isEmpty() == true)
                        Text(stringResource(if (query.isBlank() && creator == null) R.string.empty else R.string.no_matches))
                }
                items(matches.orEmpty(), key = { it.id }) { item ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        emojiImage(item)?.let { Image(it, null, Modifier.size(30.dp)) }
                        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                            Text(item.emoji.label, style = type.bodyLarge)
                            if (!creators.pending(item.author)) {
                                val identity = creators.identity(item, muted)
                                val label = creatorLabel(identity, creators, muted)
                                Text(if (identity is EmojiCreator.User) stringResource(R.string.emoji_created_by, label) else label,
                                    style = type.bodySmall, color = palette.onSurfaceVariant)
                            }
                        }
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

@Composable
private fun creatorLabel(creator: EmojiCreator?, creators: EmojiCreators, muted: Set<Long>?): String = when (creator) {
    null -> stringResource(R.string.all_emoji_creators)
    EmojiCreator.Unknown -> stringResource(R.string.unknown_emoji_creator)
    EmojiCreator.Unavailable -> stringResource(R.string.unavailable_emoji_creator)
    is EmojiCreator.User -> {
        val user = creators.visible(creator.id, muted)
        if (creators.pending(creator.id)) stringResource(R.string.emoji_creator_loading)
        else if (user == null) stringResource(R.string.selected_emoji_creator_unavailable) else {
            val name = if (user.guest && LocalGuestLabels.current != null) stringResource(R.string.guest_label, user.person.name)
                else user.person.name
            val identity = stringResource(R.string.user_identity, name, creator.id)
            if (user.active) identity else stringResource(R.string.invite_inactive, identity)
        }
    }
}

@Composable
private fun CreatorProblem(retry: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.emoji_creator_error), Modifier.weight(1f), style = type.bodySmall, color = palette.error)
        TextButton(retry) { Text(stringResource(R.string.retry)) }
    }
}

@Composable
private fun CreatorPicker(catalog: EmojiCatalog, creators: EmojiCreators, inactive: Boolean, muted: Set<Long>?,
                          selected: EmojiCreator?, retry: () -> Unit, back: () -> Unit, choose: (EmojiCreator?) -> Unit) {
    var query by remember { mutableStateOf("") }
    var choices by remember(catalog, creators, inactive, muted) { mutableStateOf<List<EmojiCreator>?>(null) }
    LaunchedEffect(catalog, creators, inactive, muted) {
        choices = creators.choices(catalog, inactive, muted)
    }
    val source = choices
    var matches by remember(source, query, creators, muted) { mutableStateOf<List<EmojiCreator>?>(null) }
    LaunchedEffect(source, query, creators, muted) {
        if (source != null) matches = creators.search(source, query, muted)
    }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.emoji_creator), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(query, { query = it }, stringResource(R.string.find_user), icon = R.drawable.ms_search) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
            }
            LazyColumn(state = remember(query) { LazyListState() }) {
                item { RuleChoice(stringResource(R.string.all_emoji_creators), selected == null, true) { choose(null) } }
                if (creators.problem != null) item { CreatorProblem(retry) }
                if (creators.loading || matches == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (matches.isNullOrEmpty()) item { Text(stringResource(R.string.no_matches)) }
                else items(matches.orEmpty()) { choice ->
                    RuleChoice(creatorLabel(choice, creators, muted), choice == selected, true) { choose(choice) }
                }
            }
        } }, confirmButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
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
