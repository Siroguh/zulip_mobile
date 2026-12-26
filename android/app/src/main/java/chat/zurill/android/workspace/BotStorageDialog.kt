package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val editorLimit = 65536
private val storageProperties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn)
private val keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password)

@Composable
internal fun BotStorageDialog(panel: BotStoragePanel, storage: BotStorage, name: String, organization: String) {
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { storage.clear() }
    val entries = panel.entries
    var query by remember { mutableStateOf("") }
    val scroll = key(query) { rememberLazyListState() }
    var selected by remember(entries) { mutableStateOf<String?>(null) }
    var creating by remember(entries) { mutableStateOf(false) }
    if (entries != null && (creating || selected != null)) {
        EntryEditor(panel, storage, name, organization, selected) { creating = false; selected = null }
        return
    }
    val keys by key(entries) {
        produceState(emptyList<String>(), query) {
            val all = entries?.keys.orEmpty()
            val filter = query
            value = if (filter.isEmpty()) all else withContext(Dispatchers.Default) { all.filter { it.contains(filter, true) } }
        }
    }
    AlertDialog(onDismissRequest = storage::clear, properties = storageProperties, modifier = Modifier.safeDrawingPadding(),
        containerColor = palette.surface, title = { Text(stringResource(R.string.bot_storage), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("$name · $organization", style = type.titleSmall)
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            panel.notice?.let {
                val message = when (it) {
                    BotStorageNotice.Changed -> R.string.bot_key_changed
                    BotStorageNotice.Saved -> R.string.bot_key_saved
                    BotStorageNotice.Deleted -> R.string.bot_key_deleted
                    BotStorageNotice.Unconfirmed -> R.string.bot_key_uncertain
                }
                Text(stringResource(message), style = type.bodyMedium, color = if (it == BotStorageNotice.Changed ||
                    it == BotStorageNotice.Unconfirmed) palette.error else palette.onSurface)
            }
            if (entries != null) {
                Text(stringResource(R.string.bot_entries, entries.keys.size, entries.characters), style = type.bodySmall)
                Field(query, { query = it }, stringResource(R.string.bot_find_key), icon = R.drawable.ms_search, keyboard = keyboard) {
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
                RefreshList(Modifier.fillMaxWidth(), scroll, false, storage::refresh) {
                    if (keys.isEmpty()) item { Text(stringResource(if (entries.keys.isEmpty()) R.string.bot_storage_empty else R.string.no_matches)) }
                    items(keys) { key ->
                        HorizontalDivider(color = palette.outlineVariant)
                        Text(JSONObject.quote(key), Modifier.fillMaxWidth().clickable { selected = key }.heightIn(min = 48.dp)
                            .padding(vertical = 12.dp), style = type.bodyMedium, fontFamily = mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } }, confirmButton = {
            if (entries != null) TextButton({ creating = true }) { Text(stringResource(R.string.bot_new_key)) }
        }, dismissButton = {
            Row {
                TextButton(storage::clear) { Text(stringResource(R.string.back)) }
                if (!panel.busy) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), storage::refresh)
            }
        })
}

@Composable
private fun EntryEditor(panel: BotStoragePanel, storage: BotStorage, name: String, organization: String,
                        selected: String?, close: () -> Unit) {
    val entries = panel.entries ?: return
    val before = selected?.let { entries.values.getValue(it) }
    val review = panel.review
    val creating = selected == null
    var key by remember { mutableStateOf(selected.orEmpty()) }
    var value by remember { mutableStateOf(before.orEmpty()) }
    var discard by remember { mutableStateOf(false) }
    val duplicate = creating && key in entries.values
    val changed = value != before.orEmpty() || creating && key.isNotEmpty()
    val invalid = '\u0000' in key || '\u0000' in value
    val large = value.length > editorLimit
    val deleting = review != null && review.after == null
    fun back() {
        when {
            discard -> discard = false
            review != null -> storage.cancelReview()
            changed -> discard = true
            else -> close()
        }
    }
    AlertDialog(onDismissRequest = ::back, properties = storageProperties, modifier = Modifier.safeDrawingPadding(),
        containerColor = palette.surface, title = { Text(stringResource(when {
            discard -> R.string.bot_discard_key
            deleting -> R.string.bot_remove_key
            review != null -> R.string.review_changes
            creating -> R.string.bot_new_key
            else -> R.string.bot_storage
        }), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(key(review, discard) { rememberScrollState() }),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("$name · $organization", style = type.titleSmall)
            if (creating && review == null && !discard) {
                Field(key, { key = it }, stringResource(R.string.bot_storage_key), label = stringResource(R.string.bot_storage_key),
                    keyboard = keyboard)
                if (duplicate) Text(stringResource(R.string.bot_duplicate_key), color = palette.error, style = type.bodySmall)
            } else Text(JSONObject.quote(key), fontFamily = mono, style = type.bodyMedium)
            if (!discard) {
                if (review != null) {
                    if (deleting) Text(stringResource(R.string.bot_remove_warning), color = palette.error)
                    review.before?.let { ReviewedValue(R.string.bot_before, it) }
                    review.after?.let { ReviewedValue(R.string.bot_after, it) }
                } else {
                    if (before != null && before.length > editorLimit) ReviewedValue(R.string.bot_storage_value, before)
                    else Field(value, { value = it }, stringResource(R.string.bot_value_hint), label = stringResource(R.string.bot_storage_value),
                        maxLines = 10, keyboard = keyboard)
                    if (large) Text(stringResource(R.string.bot_large_value), style = type.bodySmall)
                    if (invalid) Text(stringResource(R.string.bot_text_invalid), style = type.bodySmall, color = palette.error)
                    if (!creating) TextButton({ storage.review(panel, key, null, false) }, enabled = !changed) {
                        Text(stringResource(R.string.delete), color = if (changed) palette.onSurfaceVariant else palette.error)
                    }
                }
            }
        } }, confirmButton = {
            when {
                discard -> TextButton(close) { Text(stringResource(R.string.discard)) }
                review != null -> TextButton({ storage.submit(panel) }) {
                    Text(stringResource(if (deleting) R.string.delete else R.string.save), color = if (deleting) palette.error else palette.primary)
                }
                else -> TextButton({ storage.review(panel, key, value, creating) },
                    enabled = changed && !duplicate && !invalid && !large && (!creating || key.isNotBlank())) {
                    Text(stringResource(R.string.review_changes))
                }
            }
        }, dismissButton = { TextButton(::back) { Text(stringResource(if (discard) R.string.keep_editing else R.string.back)) } })
}

@Composable
private fun ReviewedValue(label: Int, value: String) {
    Text(stringResource(label), style = type.titleSmall)
    if (value.length <= editorLimit) Text(remember(value) { JSONObject.quote(value) }, fontFamily = mono, style = type.bodyMedium)
    else {
        // Avoid measuring a multi-megabyte paragraph in a single Android text layout.
        LazyColumn(Modifier.fillMaxWidth().height(220.dp)) {
            items((value.length - 1) / 2048 + 1) { index ->
                fun boundary(at: Int) = if (at >= value.length) value.length else if (at > 0 && value[at].isLowSurrogate()) at - 1 else at
                Text(value.substring(boundary(index * 2048), boundary((index + 1) * 2048)), fontFamily = mono, style = type.bodyMedium)
            }
        }
    }
}
