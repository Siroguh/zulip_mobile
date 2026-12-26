package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.Block
import chat.zurill.core.Syntax

internal fun Block.Code.styled(colors: ColorScheme, query: String, start: Int = 0, end: Int = text.length) = buildAnnotatedString {
    append(text.substring(start, end))
    val dark = colors.surfaceContainer.luminance() < .5f
    // The parser emits ordered, non-overlapping spans. Seek directly to this page,
    // including any token that began on an earlier page.
    val first = spans.binarySearchBy(start + 1) { it.end }
    for (index in (if (first < 0) first.inv() else first) until spans.size) {
        val span = spans[index]
        if (span.start >= end) break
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
            fontWeight = if (span.match || span.syntax == Syntax.Keyword) FontWeight.Bold else null),
            maxOf(start, span.start) - start, minOf(end, span.end) - start)
    }
    markMatches(query, colors)
}

// A failed or manually opened diagram can contain hundreds of thousands of characters.
// Bound both axes of each text layout, preferring complete lines and keeping surrogate pairs intact.
internal fun diagramSourceRanges(source: String): List<IntRange> = buildList {
    var start = 0
    while (start < source.length) {
        var end = start
        var newline = start
        var lines = 0
        while (end < source.length && end - start < 1024 && lines < 32) {
            if (source[end++] == '\n') {
                newline = end
                lines++
            }
        }
        if (end < source.length) {
            if (newline > start) end = newline
            else if (source[end].isLowSurrogate()) end--
        }
        add(start until end)
        start = end
    }
}

private val Block.Code.pagedSource get() = mermaid || text.length > 1024 || spans.size > 512

@Composable
private fun CodeSource(block: Block.Code, wrap: Boolean, visible: Boolean) {
    val colors = palette
    val query = LocalMessageQuery.current
    val ranges = remember(block) { if (block.pagedSource) diagramSourceRanges(block.text) else emptyList() }
    val style = messageType.bodyMedium.copy(textDirection = TextDirection.Ltr)
    if (ranges.size <= 1) {
        val text = remember(block, colors, query) { block.styled(colors, query) }
        val scroll = if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())
        Text(text, scroll.padding(12.dp), softWrap = wrap, color = colors.onSurface, fontFamily = mono, style = style)
        return
    }
    val state = rememberLazyListState()
    Box(Modifier.fillMaxWidth().height(340.dp)) {
        if (visible) LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(vertical = 12.dp)) {
            items(ranges.size) { index ->
                val text = remember(block, colors, query, index) {
                    val range = ranges[index]
                    val skipBreak = index < ranges.lastIndex && block.text[range.last] == '\n'
                    block.styled(colors, query, range.first, if (skipBreak) range.last else range.last + 1)
                }
                val scroll = if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())
                Text(text, scroll.padding(horizontal = 12.dp), softWrap = wrap, color = colors.onSurface, fontFamily = mono, style = style)
            }
        }
    }
}

@Composable
internal fun CodeBlock(block: Block.Code, showTable: (() -> Unit)? = null) {
    val colors = palette
    var wrap by rememberSaveable(block) { mutableStateOf(false) }
    var diagram by rememberSaveable(block) { mutableStateOf(block.showDiagram) }
    // Both the transcript and a long message's own scroll area can clip a block.
    var visible by remember { mutableStateOf(false) }
    val viewport = if (block.pagedSource) remember {
        Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
    } else Modifier
    TrackTranscriptDiagram(block, visible, diagram)
    val preview = if (diagram) rememberDiagram(block, visible) else null
    val rendered = preview?.ready
    val label = if (block.mermaid) stringResource(R.string.mermaid) else block.language.ifBlank { stringResource(R.string.code) }
    val showText = !diagram || rendered != null && rendered.drawing == null
    Column(viewport.fillMaxWidth().background(colors.surfaceContainer, control).border(1.dp, colors.outlineVariant, control)) {
        DisableSelection {
            FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), horizontalArrangement = Arrangement.End) {
                Text(label, Modifier.weight(1f).align(Alignment.CenterVertically),
                    style = type.labelMedium, color = colors.onSurfaceVariant)
                if (block.mermaid) TextButton({ diagram = !diagram }) {
                    Text(stringResource(if (diagram) R.string.hide_diagram else R.string.diagram), style = type.labelMedium)
                }
                if (showTable != null) TextButton(showTable) {
                    Text(stringResource(R.string.view_table), style = type.labelMedium)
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
        val source = @Composable { CodeSource(block, wrap, visible) }
        if (preview != null) Diagram(block, preview, source) else source()
    }
}
