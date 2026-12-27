package chat.zurill.android.workspace

import android.content.ClipData
import android.content.res.AssetManager
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import java.io.IOException
import kotlinx.coroutines.*

internal enum class LegalSection(@StringRes val title: Int, val file: String? = null) {
    Terms(R.string.legal_terms, "terms.txt"), Privacy(R.string.legal_privacy, "privacy.txt"),
    Services(R.string.legal_services, "services.txt"), Sources(R.string.legal_sources, "sources.txt"),
    Licenses(R.string.legal_licenses),
}

internal fun licenseLabel(file: String, components: String) = if (file == "Components.txt") components
    else file.removeSuffix(".txt").replace('-', ' ').replace('_', ' ')

internal fun licenseIndex(files: List<String>, components: String): List<String> = files
    .filter { it.endsWith(".txt") && it.length > 4 }
    .sortedWith(compareBy<String> { it != "Zurill.txt" }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { licenseLabel(it, components) })

// Keep paragraph boundaries for accessibility and bound the layout of unusually long paragraphs.
// Retain the original separators for Copy all, even if most of the document isn't composed.
internal fun legalBlocks(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        val blank = text.indexOf("\n\n", start)
        val end = if (blank < 0) text.length else blank + 2
        val paragraph = text.substring(start, end)
        for (range in diagramSourceRanges(paragraph)) add(paragraph.substring(range))
        start = end
    }
}

@Composable
internal fun LegalLink(beforeOpen: () -> Unit = {}) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton({ beforeOpen(); open = true }, contentPadding = PaddingValues(0.dp), shape = control) {
        Text(stringResource(R.string.legal_title), style = type.labelMedium, color = palette.secondary)
    }
    if (open) LegalReader { open = false }
}

@Composable
private fun loadLegal(read: (AssetManager) -> List<String>): List<String>? {
    val assets = LocalContext.current.assets
    return produceState<List<String>?>(null, assets) {
        value = try { withContext(Dispatchers.IO) { read(assets) } } catch (_: IOException) { emptyList() }
    }.value
}

@Composable
private fun LegalReader(close: () -> Unit) {
    var section by rememberSaveable { mutableStateOf<LegalSection?>(null) }
    var license by rememberSaveable { mutableStateOf<String?>(null) }
    val menu = rememberLazyListState()
    val index = rememberLazyListState()
    val current = section
    val file = license
    val components = stringResource(R.string.legal_components)
    val language = stringResource(R.string.legal_language)
    val title = if (file != null) licenseLabel(file, components) else stringResource(current?.title ?: R.string.legal_title)
    val path = if (file != null) "licenses/$file" else current?.file?.let { "legal/$language/$it" }
    val licenses = if (current == LegalSection.Licenses) loadLegal { assets ->
        licenseIndex(assets.list("licenses").orEmpty().toList(), components)
    } else null
    fun back() {
        when {
            file != null -> license = null
            current != null -> section = null
            else -> close()
        }
    }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            key(current, path) {
                val list = when {
                    current == null -> menu
                    path == null -> index
                    else -> rememberLazyListState()
                }
                val blocks = if (path == null) null else loadLegal { assets ->
                    assets.open(path).bufferedReader(Charsets.UTF_8).use { legalBlocks(it.readText()) }
                }
                val saveSource = if (current == LegalSection.Sources) rememberSourceExport() else null
                Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()
                    .semantics { paneTitle = title }.readerKeys(list, path != null, ::back)) {
                    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
                        Text(title, Modifier.weight(1f).semantics { heading() }, style = type.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!blocks.isNullOrEmpty()) CopyLegal(title, blocks)
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                    val content = if (path == null) licenses else blocks
                    when {
                        current == null -> LazyColumn(Modifier.fillMaxSize(), menu) {
                            items(LegalSection.entries) { item -> LegalRow(stringResource(item.title)) { section = item } }
                        }
                        content == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        content.isEmpty() -> Text(stringResource(R.string.legal_unavailable), Modifier.padding(16.dp), color = palette.error)
                        path == null -> LazyColumn(Modifier.fillMaxSize(), index) {
                            items(content, key = { it }) { name -> LegalRow(licenseLabel(name, components)) { license = name } }
                        }
                        else -> LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(16.dp)) {
                            if (current == LegalSection.Sources) item { SourceButtons(saveSource) }
                            items(content) { block ->
                                SelectionContainer {
                                    // The next item already starts on a new line.
                                    Text(block.removeSuffix("\n"), style = type.bodyLarge)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegalRow(label: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).heightIn(min = 56.dp)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = type.titleMedium)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
    HorizontalDivider(color = palette.outlineVariant)
}

@Composable
private fun CopyLegal(title: String, blocks: List<String>) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    TextButton({
        scope.launch {
            try { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(title, blocks.joinToString("")))) }
            catch (_: Exception) { ensureActive(); Toast.makeText(context, R.string.copy_error, Toast.LENGTH_SHORT).show() }
        }
    }) { Text(stringResource(R.string.legal_copy)) }
}

@Composable
private fun Modifier.readerKeys(list: LazyListState, document: Boolean, back: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val step = with(LocalDensity.current) { 48.dp.toPx() }
    var reading by remember { mutableStateOf(false) }
    var pressed by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(focus) { focus.requestFocus() }
    fun scroll(down: Boolean, distance: Float = list.layoutInfo.viewportSize.height * .85f) {
        scope.launch { list.scrollBy(if (down) distance else -distance) }
    }
    val keys = onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (!key.hasNoModifiers()) return@onPreviewKeyEvent false
        // Android can consume the initial navigation key-down when leaving touch mode.
        val move = key.action == KeyEvent.ACTION_DOWN ||
            key.action == KeyEvent.ACTION_UP && !key.isCanceled && pressed != key.downTime
        val code = key.keyCode
        when (code) {
            KeyEvent.KEYCODE_ESCAPE -> if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) back()
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP -> if (move) scroll(code == KeyEvent.KEYCODE_PAGE_DOWN)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> {
                if (!reading || code == KeyEvent.KEYCODE_DPAD_UP && !list.canScrollBackward ||
                    code == KeyEvent.KEYCODE_DPAD_DOWN && !list.canScrollForward) return@onPreviewKeyEvent false
                if (move) scroll(code == KeyEvent.KEYCODE_DPAD_DOWN, step)
            }
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END -> if (move) {
                scope.launch {
                    val last = list.layoutInfo.totalItemsCount - 1
                    if (last < 0) return@launch
                    if (code == KeyEvent.KEYCODE_MOVE_HOME) list.scrollToItem(0) else {
                        list.scrollToItem(last)
                        // The final paragraph can be taller than the viewport.
                        list.layoutInfo.visibleItemsInfo.lastOrNull()?.let { list.scrollBy(it.size.toFloat()) }
                    }
                }
            }
            else -> return@onPreviewKeyEvent false
        }
        if (key.action == KeyEvent.ACTION_DOWN) pressed = key.downTime
        true
    }.focusRequester(focus)
    if (!document) return keys
    // Let buttons handle Space first, including the source export actions.
    return keys.onKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (key.keyCode != KeyEvent.KEYCODE_SPACE || !key.hasNoModifiers()) false else {
            if (key.action == KeyEvent.ACTION_DOWN) scroll(true)
            true
        }
    }.onFocusChanged { reading = it.isFocused }.focusable()
}
