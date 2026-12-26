package chat.zurill.android.workspace

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.launch

/** Use the original Markdown, including whitespace. Selection offsets belong only to this snapshot. */
@Composable
internal fun MarkdownSource(view: Inspection, text: String, canQuote: Boolean, canForward: Boolean, dispatch: (Action) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val value = remember(view) { TextFieldState(text) }
    var failure by remember(view) { mutableStateOf(false) }
    val selection = value.selection
    val selected = !selection.collapsed
    val content = if (selected) text.substring(selection.min, selection.max) else text
    fun quote(forward: Boolean) = dispatch(Action.QuoteSelection(view, if (selected) selection.min else 0,
        if (selected) selection.max else text.length, forward))
    fun close() = dispatch(Action.CloseInspection)
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.source), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.markdown_select_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            BasicTextField(value, Modifier.fillMaxWidth().heightIn(min = 48.dp), readOnly = true,
                textStyle = messageType.bodyMedium.copy(fontFamily = mono, color = palette.onSurface))
            HorizontalDivider(color = palette.outlineVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, content)
                    try { context.startActivity(Intent.createChooser(send, null)) }
                    catch (_: RuntimeException) { failure = true }
                }) { Text(stringResource(if (selected) R.string.share_selection else R.string.share_markdown)) }
                if (canQuote) TextButton({ quote(false) }, enabled = content.isNotBlank()) {
                    Text(stringResource(if (selected) R.string.quote_selection else R.string.quote))
                }
                if (canForward) TextButton({ quote(true) }, enabled = content.isNotBlank()) {
                    Text(stringResource(if (selected) R.string.forward_selection else R.string.forward_message))
                }
            }
            if (failure) Text(stringResource(R.string.markdown_share_failed), color = palette.error, style = type.bodySmall)
        } }, confirmButton = { TextButton({
            scope.launch {
                try { clipboard.copySensitive(content) }
                catch (_: RuntimeException) { failure = true; return@launch }
                close()
            }
        }) { Text(stringResource(if (selected) R.string.copy_selection_close else R.string.copy_close)) } },
        dismissButton = { TextButton(::close) { Text(stringResource(R.string.close)) } })
}
