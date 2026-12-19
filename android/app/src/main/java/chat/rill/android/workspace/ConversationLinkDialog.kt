package chat.rill.android.workspace

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalConversationLinks = staticCompositionLocalOf<ConversationLinks> { error("No workspace") }

@Composable
internal fun rememberCopyLink(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { url -> scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, url))) } }
    }
}

@Composable
internal fun ConversationLinkDialog(links: ConversationLinks) {
    val state by links.state.collectAsStateWithLifecycle()
    val request = state ?: return
    BackHandler(onBack = links::cancel)
    val problem = request.problem
    var visible by remember(request) { mutableStateOf(problem != null) }
    LaunchedEffect(request) { delay(250); visible = true }
    if (!visible) return
    AlertDialog(onDismissRequest = links::cancel, containerColor = palette.surface,
        title = { Text(stringResource(if (problem == null) R.string.opening_link else R.string.link_failed), style = type.titleLarge) },
        text = {
            when (problem) {
                null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                Problem.Server, Problem.Forbidden -> Text(stringResource(R.string.link_unavailable))
                else -> ProblemText(problem)
            }
        }, confirmButton = {
            if (problem != null) TextButton({ links.open(request.link) }) { Text(stringResource(R.string.retry)) }
        }, dismissButton = { TextButton(links::cancel) { Text(stringResource(R.string.cancel)) } })
}
