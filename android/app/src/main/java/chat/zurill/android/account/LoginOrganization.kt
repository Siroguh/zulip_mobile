package chat.zurill.android.account

import android.graphics.ImageDecoder
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.server.LoginServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

@Composable
internal fun LoginOrganization(server: LoginServer, load: suspend (LoginServer) -> ByteArray?) {
    // A fresh discovery, even at the same address, owns its own image and expansion state.
    key(server) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (server.name != null || server.hasIcon) {
                val image by produceState<ImageBitmap?>(null) {
                    if (server.hasIcon) try {
                        load(server)?.let { value = decodeIcon(it) }
                    } catch (_: Exception) { ensureActive() }
                }
                Box(Modifier.size(48.dp).clip(control).background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control),
                    contentAlignment = Alignment.Center) {
                    val bitmap = image
                    if (bitmap == null) Symbol(R.drawable.ms_group, color = palette.onSurfaceVariant)
                    else Image(bitmap, null, Modifier.fillMaxSize())
                }
            }
            Column(Modifier.weight(1f)) {
                server.name?.let {
                    Text(it, Modifier.semantics { heading() }, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(server.origin, color = palette.onSurfaceVariant, style = type.bodyMedium)
            }
        }
        server.description?.let { description ->
            var expanded by remember { mutableStateOf(false) }
            var overflows by remember { mutableStateOf(false) }
            Text(description, Modifier.padding(top = 8.dp), style = type.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow })
            if (expanded || overflows) TextButton({ expanded = !expanded }, shape = control, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(if (expanded) R.string.org_description_collapse else R.string.org_description_expand))
            }
        }
    }
}

private suspend fun decodeIcon(bytes: ByteArray) = withContext(Dispatchers.Default) {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        val side = info.size.width
        require(info.mimeType == "image/png" && !info.isAnimated && side in 1..1024 && info.size.height == side)
        if (side > 192) decoder.setTargetSize(192, 192)
    }.asImageBitmap()
}
