package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val LocalEmojiFrequency = staticCompositionLocalOf<EmojiFrequency?> { null }

private val EmojiCategory.label get() = when (this) {
    EmojiCategory.Custom -> R.string.custom_emoji
    EmojiCategory.Smileys -> R.string.emoji_smileys
    EmojiCategory.People -> R.string.emoji_people
    EmojiCategory.Animals -> R.string.emoji_animals
    EmojiCategory.Food -> R.string.emoji_food
    EmojiCategory.Travel -> R.string.emoji_travel
    EmojiCategory.Activities -> R.string.emoji_activities
    EmojiCategory.Objects -> R.string.emoji_objects
    EmojiCategory.Symbols -> R.string.emoji_symbols
    EmojiCategory.Flags -> R.string.emoji_flags
}

@Composable
internal fun emojiIndex(topic: Boolean = false): EmojiIndex? {
    val catalog = if (topic) null else LocalEmoji.current
    return key(catalog) { produceState<EmojiIndex?>(null) {
        value = if (catalog == null) EmojiIndex.topics() else EmojiIndex.load(catalog)
    }.value }
}

@Composable
internal fun EmojiSuggestions(query: EmojiQuery, dismiss: () -> Unit, change: (Selection) -> Unit) {
    val index = emojiIndex()
    val matches = remember(index, query.query) { index?.search(query.query)?.take(50).orEmpty() }
    if (matches.isEmpty()) return
    BackHandler(onBack = dismiss)
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 12.dp)) {
        key(query.query) {
            LazyColumn(Modifier.weight(1f).heightIn(max = 154.dp)) {
                items(matches) { row ->
                    EmojiCell(row, named = true, selected = false, reacting = false) { change(query.complete(row)) }
                }
            }
        }
        Tool(R.drawable.ms_close, stringResource(R.string.close), dismiss)
    }
}

@Composable
internal fun EmojiPicker(close: () -> Unit, selected: Set<Pair<String, String>> = emptySet(),
                         reactByName: ((String) -> Unit)? = null, topic: Boolean = false,
                         picker: ReactionPicker? = null, selectedNames: Set<String> = emptySet(), choose: (EmojiChoice) -> Unit) {
    val catalog = LocalEmoji.current
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<EmojiCategory?>(null) }
    val categories = EmojiCategory.entries.filter { it != EmojiCategory.Custom || !topic && catalog.active.isNotEmpty() }
    val filter = category?.takeIf { it in categories }
    val index = emojiIndex(topic)
    val plain = LocalEmojiStyle.current.plain
    val pending = picker?.pending.orEmpty().mapTo(mutableSetOf()) { it.key }
    val matches = remember(index, query, filter) { index?.search(query, filter).orEmpty() }
    // Keep targets in place while the picker is open, even when a reaction is confirmed.
    val frequency = LocalEmojiFrequency.current
    val frequent = remember(index, frequency) { if (index == null) emptyList() else frequency?.choices(index).orEmpty() }
    val quick = if (frequent.isEmpty() && reactByName != null) remember(index) {
        listOf("+1", "heart", "tada", "joy", "eyes", "check").mapNotNull { name ->
            index?.choices?.find { it.category != EmojiCategory.Custom && it.emoji.name == name }
        }
    } else emptyList()
    Dialog(close) {
        Surface(shape = MaterialTheme.shapes.large, color = palette.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(if (topic) R.string.topic_emoji else if (reactByName == null) R.string.choose_emoji else R.string.your_reactions),
                        Modifier.weight(1f), style = type.titleLarge)
                    if (picker == null) Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                    else TextButton(close) { Text(stringResource(R.string.done)) }
                }
                Field(query, { query = it }, stringResource(R.string.search_emoji), icon = R.drawable.ms_search) {
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in listOf(null) + categories) {
                        FilterChip(selected = option == filter, onClick = { category = if (option == filter) null else option },
                            shape = control, label = { Text(stringResource(option?.label ?: R.string.all_emoji), style = type.labelMedium) })
                    }
                }
                HorizontalDivider(color = palette.outlineVariant)
                picker?.failed?.let { emoji ->
                    Text(stringResource(R.string.reaction_failed, emoji.name),
                        Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = type.bodyMedium, color = palette.error)
                }
                Box(Modifier.fillMaxWidth().height(360.dp)) {
                    val grid = key(query, filter) { rememberLazyGridState() }
                    when {
                        index == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        matches.isEmpty() -> Column(Modifier.padding(vertical = 16.dp)) {
                            Text(stringResource(R.string.no_matches), style = type.bodyMedium)
                            val name = query.trim().trim(':')
                            if (reactByName != null && filter == null && name.isNotEmpty() && name.none { it.isWhitespace() || it == ':' }) {
                                val saving = picker?.pending.orEmpty().any { it.type == "unicode_emoji" && it.name == name }
                                val label = when {
                                    saving -> R.string.reaction_saving
                                    name in selectedNames -> R.string.remove_reaction
                                    else -> R.string.reaction_by_name
                                }
                                TextButton({ reactByName(name) }, enabled = !saving) { Text(stringResource(label, name)) }
                            }
                        }
                        else -> key(query, filter) {
                            val sections = remember(matches) { matches.groupBy { it.category } }
                            LazyVerticalGrid(GridCells.Adaptive(48.dp), state = grid) {
                                fun section(title: Int?, rows: List<EmojiChoice>, named: Boolean) {
                                    if (title != null) item(span = { GridItemSpan(maxLineSpan) }) {
                                        Text(stringResource(title), Modifier.padding(vertical = 8.dp).semantics { heading() },
                                            style = type.labelMedium, color = palette.onSurfaceVariant)
                                    }
                                    fun showName(row: EmojiChoice) = named || plain || row.category == EmojiCategory.Custom
                                    items(rows, span = { GridItemSpan(if (showName(it)) maxLineSpan else 1) }) { row ->
                                        EmojiCell(row, showName(row), row.emoji.key in selected, reactByName != null,
                                            saving = row.emoji.key in pending) { choose(row) }
                                    }
                                }
                                if (query.isNotBlank()) section(null, matches, true) else {
                                    if (filter == null) {
                                        if (frequent.isNotEmpty()) section(R.string.frequent_emoji, frequent, false)
                                        else if (reactByName != null) section(R.string.quick_emoji, quick, false)
                                    }
                                    for ((kind, rows) in sections) {
                                        section(if (filter == null) kind.label else null, rows, false)
                                    }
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
internal fun EmojiCell(row: EmojiChoice, named: Boolean, selected: Boolean, reacting: Boolean, saving: Boolean = false, click: () -> Unit) {
    val emoji = row.emoji
    val label = when {
        saving -> stringResource(R.string.reaction_saving, emoji.name)
        reacting -> stringResource(if (selected) R.string.remove_reaction else R.string.add_reaction, emoji.name)
        else -> emoji.name
    }
    Surface(selected, click, Modifier.semantics { contentDescription = label }, enabled = !saving, shape = control,
        border = if (selected) BorderStroke(1.dp, palette.primary) else null,
        color = if (selected) palette.surfaceContainerHigh else palette.surface) {
        Row(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            val image = emojiImage(emoji)
            if (image != null) Image(image, null, Modifier.size(28.dp))
            else if (!LocalEmojiStyle.current.plain && row.category != EmojiCategory.Custom)
                Text(row.text, style = type.headlineLarge, maxLines = 1)
            if (named) Text(":${emoji.name}:", Modifier.weight(1f).padding(horizontal = 8.dp), style = type.bodyLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
