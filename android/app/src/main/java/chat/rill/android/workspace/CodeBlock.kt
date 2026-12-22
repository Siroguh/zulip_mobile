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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.Block
import chat.rill.core.Syntax

private fun Block.Code.styled(colors: ColorScheme, query: String) = buildAnnotatedString {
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
    markMatches(query, colors)
}

@Composable
internal fun CodeBlock(block: Block.Code) {
    val colors = palette
    val query = LocalMessageQuery.current
    val text = remember(block, colors, query) { block.styled(colors, query) }
    var wrap by remember(block) { mutableStateOf(false) }
    var diagram by remember(block) { mutableStateOf(block.showDiagram) }
    val rendered = if (diagram) rememberDiagram(block) else null
    val label = if (block.mermaid) stringResource(R.string.mermaid) else block.language.ifBlank { stringResource(R.string.code) }
    val showText = !diagram || rendered != null && rendered.drawing == null
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, control).border(1.dp, colors.outlineVariant, control)) {
        DisableSelection {
            FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), horizontalArrangement = Arrangement.End) {
                Text(label, Modifier.weight(1f).align(Alignment.CenterVertically),
                    style = type.labelMedium, color = colors.onSurfaceVariant)
                if (block.mermaid && !block.showDiagram) TextButton({ diagram = !diagram }) {
                    Text(stringResource(if (diagram) R.string.hide_diagram else R.string.diagram), style = type.labelMedium)
                }
                if (showText) TextButton({ wrap = !wrap }) {
                    Text(stringResource(if (wrap) R.string.unwrap_code else R.string.wrap_code), style = type.labelMedium)
                }
                PlaygroundButton(block)
                val drawing = rendered?.drawing
                ShareFiles(drawing?.exports.orEmpty(), if (drawing == null) R.string.share_code else R.string.share_diagram, block.text)
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        val source = @Composable {
            val viewport = if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())
            Text(text, viewport.padding(12.dp), softWrap = wrap, color = colors.onSurface, fontFamily = mono,
                style = messageType.bodyMedium.copy(textDirection = TextDirection.Ltr))
        }
        if (diagram) Diagram(block, rendered, source) else source()
    }
}
