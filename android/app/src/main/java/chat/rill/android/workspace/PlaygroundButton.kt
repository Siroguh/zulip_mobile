package chat.rill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val LocalPlaygrounds = staticCompositionLocalOf<Playgrounds?> { null }

@Composable
internal fun PlaygroundButton(block: Block.Code) {
    if (block.language.isBlank() || block.text.isBlank()) return
    val catalog = LocalPlaygrounds.current ?: return
    val items by catalog.items.collectAsStateWithLifecycle()
    val choices = remember(block.language, items) { items.filter { it.language == block.language && it.origin != null } }
    if (choices.isEmpty()) return
    var open by remember(block, choices, catalog) { mutableStateOf(false) }
    val title = stringResource(R.string.open_playground)
    Tool(R.drawable.ms_open_in_new, title) { open = true }
    if (!open) return
    val browser = LocalUriHandler.current
    var selected by remember { mutableStateOf(choices.singleOrNull()) }
    var failed by remember { mutableStateOf(false) }
    val target = selected
    val supported = remember(target) { target?.url(block) != null }
    AlertDialog(onDismissRequest = { open = false }, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (target == null) {
                item { Text(block.language, style = type.titleMedium) }
                items(choices, key = { it.id }) { choice ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().clickable { selected = choice }.heightIn(min = 56.dp).padding(vertical = 8.dp)) {
                        Text(choice.name, style = type.titleSmall, color = palette.onSurface)
                        Text(choice.origin.orEmpty(), style = type.bodyMedium)
                    }
                }
            } else item {
                Text(target.name, style = type.titleSmall, color = palette.onSurface)
                Text(target.origin.orEmpty(), style = type.bodyLarge, color = palette.onSurface)
                Text(stringResource(if (supported) R.string.playground_share else R.string.playground_unavailable),
                    Modifier.padding(top = 12.dp), style = type.bodyMedium)
                if (failed) Text(stringResource(R.string.link_failed), color = palette.error)
            }
        } }, confirmButton = {
            if (target != null && supported) TextButton({
                val url = catalog.url(target, block)
                if (url == null || runCatching { browser.openUri(url) }.isFailure) failed = true else open = false
            }) { Text(stringResource(R.string.playground_browser)) }
        }, dismissButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } })
}
