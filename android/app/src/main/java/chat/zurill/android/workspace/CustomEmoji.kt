package chat.zurill.android.workspace

import android.graphics.ImageDecoder
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer

internal val LocalEmoji = compositionLocalOf { EmojiCatalog() }
internal val LocalSmallImages = staticCompositionLocalOf<SmallImages<ImageBitmap>> { error("No workspace") }

internal fun Downloads.workspacePictures() = smallImages {
    decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(it)), maxSide = 96)
}

internal fun inlineEmoji(bitmap: ImageBitmap) = InlineTextContent(Placeholder(1.2.em, 1.2.em, PlaceholderVerticalAlign.TextCenter)) {
    Image(bitmap, null, Modifier.fillMaxSize())
}

@Composable
internal fun emojiImage(item: CustomEmoji): ImageBitmap? = item.image?.let { smallImage(it) }

@Composable
internal fun smallImage(path: String): ImageBitmap? {
    val cache = LocalSmallImages.current
    var bitmap by remember(cache, path) { mutableStateOf(cache.cached(path)) }
    LaunchedEffect(cache, path) {
        if (bitmap == null) bitmap = cache.image(path)
    }
    return bitmap
}

@Composable
internal fun EmojiLabel(emoji: Emoji, large: Boolean = false) {
    val bitmap = emojiImage(emoji)
    val style = LocalEmojiStyle.current
    if (bitmap == null) Text(style.label(emoji), style = if (large && !style.plain) type.titleLarge else type.bodyMedium)
    else Image(bitmap, emoji.name, Modifier.size(if (large) 28.dp else 20.dp))
}
