package chat.zurill.android.workspace

import android.graphics.BitmapFactory
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import chat.zurill.core.*
import kotlinx.coroutines.*

internal val LocalEmojiStyle = compositionLocalOf { EmojiStyle(null, null) }
// Every inline image mounts a separate composable, including repeated uses of
// the same glyph. Fall back to the full Unicode text in very large paragraphs.
internal const val MAX_EMOJI_RUNS = 128

@Composable
internal fun rememberEmojiStyle(set: Setting.EmojiSet?): EmojiStyle {
    val display by produceState<EmojiDisplay?>(null) { value = EmojiIndex.display() }
    return remember(set, display) { EmojiStyle(set, display) }
}

internal class EmojiStyle(private val set: Setting.EmojiSet?, private val display: EmojiDisplay?) {
    val plain = set == Setting.EmojiSet.Text

    fun label(emoji: Emoji): String = when {
        plain && emoji.name.isNotBlank() -> ":${emoji.name}:"
        else -> display?.choice(emoji)?.text ?: emoji.label
    }

    fun runs(spans: List<Run>) = if (set == null) spans else display?.expand(spans) ?: spans

    // Only the offline index can supply an asset path. A realm emoji can have
    // the same name or numeric ID and still refer to a different image.
    fun asset(emoji: Emoji): String? {
        if (plain || set == null) return null
        val code = display?.choice(emoji)?.emoji?.code ?: return null
        return "emoji/${set.key}/$code.webp"
    }
}

@Composable
private fun bundledImage(path: String): ImageBitmap? {
    val cache = LocalThumbnails.current
    val assets = LocalContext.current.assets
    var bitmap by remember(cache, path) { mutableStateOf(cache.get(path)) }
    LaunchedEffect(cache, path) {
        if (bitmap == null) {
            val image = withContext(Dispatchers.IO) {
                try { assets.open(path).use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }
                catch (_: java.io.IOException) { null }
            } ?: return@LaunchedEffect
            cache.put(path, image)
            bitmap = image
        }
    }
    return bitmap
}

@Composable
internal fun emojiImage(emoji: Emoji): ImageBitmap? {
    val style = LocalEmojiStyle.current
    if (style.plain) return null
    val custom = LocalEmoji.current.find(emoji)
    return if (custom != null) emojiImage(custom) else style.asset(emoji)?.let { bundledImage(it) }
}

@Composable
internal fun unicodeImages(spans: List<Run>): Map<String, InlineTextContent> {
    val style = LocalEmojiStyle.current
    val paths = remember(spans, style) {
        spans.asSequence().take(MAX_EMOJI_RUNS).mapNotNull { it.unicode?.let(style::asset) }.distinct().take(32).toList()
    }
    val inline = mutableMapOf<String, InlineTextContent>()
    for (path in paths) key(path) {
        bundledImage(path)?.let { inline[path] = inlineEmoji(it) }
    }
    return inline
}
