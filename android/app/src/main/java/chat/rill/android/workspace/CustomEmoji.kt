package chat.rill.android.workspace

import android.graphics.ImageDecoder
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive

internal val LocalEmoji = compositionLocalOf { EmojiCatalog() }

internal fun inlineEmoji(bitmap: ImageBitmap) = InlineTextContent(Placeholder(1.2.em, 1.2.em, PlaceholderVerticalAlign.TextCenter)) {
    Image(bitmap, null, Modifier.fillMaxSize())
}

@Composable
internal fun emojiImage(item: CustomEmoji): ImageBitmap? {
    val path = item.image ?: return null
    val cache = LocalThumbnails.current
    val downloads = LocalDownloads.current
    var bitmap by remember(cache, path) { mutableStateOf(cache.get(path)) }
    LaunchedEffect(cache, path) {
        if (bitmap != null) return@LaunchedEffect
        try {
            val image = downloads.emoji(item) { decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(it)), maxSide = 96) }
            ensureActive()
            cache.put(path, image)
            bitmap = image
        } catch (_: Exception) {
            ensureActive() // Keep the text representation if the image is unavailable.
        }
    }
    return bitmap
}

@Composable
internal fun EmojiLabel(emoji: Emoji, large: Boolean = false) {
    val bitmap = LocalEmoji.current.find(emoji)?.let { emojiImage(it) }
    if (bitmap == null) Text(emoji.label, style = if (large) type.titleLarge else type.bodyMedium)
    else Image(bitmap, emoji.name, Modifier.size(if (large) 28.dp else 20.dp))
}

@Composable
internal fun EmojiPicker(close: () -> Unit, choose: (Emoji) -> Unit) {
    var query by remember { mutableStateOf("") }
    val catalog = LocalEmoji.current
    val matches = remember(catalog, query) {
        val term = query.trim().trim(':').replace(' ', '_')
        catalog.active.filter { it.name.contains(term, true) }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.custom_emoji), style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(query, { query = it }, stringResource(R.string.emoji_name), icon = R.drawable.ms_search)
            if (matches.isEmpty()) Text(stringResource(R.string.no_matches), style = type.bodyMedium)
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(matches, key = { it.id }) { item ->
                    Row(Modifier.fillMaxWidth().clickable { choose(item.emoji) }.heightIn(min = 52.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        emojiImage(item)?.let { Image(it, null, Modifier.size(28.dp)) }
                        Text(item.emoji.label, style = type.bodyLarge)
                    }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
