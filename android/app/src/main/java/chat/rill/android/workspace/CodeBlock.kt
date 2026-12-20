package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.Block
import chat.rill.core.Syntax
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun Block.Code.styled(colors: ColorScheme) = buildAnnotatedString {
    append(text)
    val dark = colors.surfaceContainer.luminance() < .5f
    for (span in spans) {
        val color = when (span.syntax) {
            Syntax.Keyword -> if (dark) Color(0xffcbb1ff) else Color(0xff6435a0)
            Syntax.Type, Syntax.Function -> colors.secondary
            Syntax.Literal, Syntax.Added -> if (dark) Color(0xff8ad9b4) else Color(0xff126342)
            Syntax.Number -> if (dark) Color(0xffffbd89) else Color(0xff934400)
            Syntax.Comment -> colors.onSurfaceVariant
            Syntax.Removed -> colors.error
            null -> colors.onSurface
        }
        addStyle(SpanStyle(color = if (span.match) colors.onSurface else color,
            background = if (span.match) colors.secondary.copy(alpha = .24f) else Color.Unspecified,
            fontWeight = if (span.match || span.syntax == Syntax.Keyword) FontWeight.Bold else null), span.start, span.end)
    }
}

@Composable
internal fun CodeBlock(block: Block.Code) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val colors = palette
    val text = remember(block, colors) { block.styled(colors) }
    var wrap by remember(block) { mutableStateOf(false) }
    var diagram by remember(block) { mutableStateOf(block.showDiagram) }
    val label = if (block.mermaid) stringResource(R.string.mermaid) else block.language.ifBlank { stringResource(R.string.code) }
    var failed by remember(block) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, control).border(1.dp, colors.outlineVariant, control)) {
        DisableSelection {
            FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), horizontalArrangement = Arrangement.End) {
                Text(label, Modifier.weight(1f).align(Alignment.CenterVertically),
                    style = type.labelMedium, color = colors.onSurfaceVariant)
                if (block.mermaid) TextButton({ diagram = !diagram }) {
                    Text(stringResource(if (diagram) R.string.code else R.string.diagram), style = type.labelMedium)
                }
                if (!diagram) TextButton({ wrap = !wrap }) {
                    Text(stringResource(if (wrap) R.string.unwrap_code else R.string.wrap_code), style = type.labelMedium)
                }
                TextButton({
                    scope.launch {
                        failed = false
                        try { clipboard.copySensitive(block.text) }
                        catch (e: CancellationException) { throw e }
                        catch (_: RuntimeException) { failed = true }
                    }
                }) { Text(stringResource(R.string.copy_code), style = type.labelMedium) }
                PlaygroundButton(block)
            }
            if (failed) Text(stringResource(R.string.markdown_share_failed), Modifier.padding(horizontal = 12.dp),
                color = colors.error, style = type.bodySmall)
        }
        HorizontalDivider(color = colors.outlineVariant)
        val source = @Composable {
            val viewport = if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())
            Text(text, viewport.padding(12.dp), softWrap = wrap, color = colors.onSurface, fontFamily = mono,
                style = type.bodyMedium.copy(textDirection = TextDirection.Ltr))
        }
        if (diagram) Diagram(block, source) else source()
    }
}
