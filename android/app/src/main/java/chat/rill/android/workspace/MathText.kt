package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.MathExpression
import chat.rill.core.Run
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun inlineMath(spans: List<Run>): Map<Int, InlineTextContent> {
    val color = LocalContentColor.current.toArgb()
    return remember(spans, color) {
        buildMap {
            for ((index, span) in spans.withIndex()) {
                val math = span.math ?: continue
                if ('\n' in math.source || '\r' in math.source) continue
                val layout = math.layout?.layout() ?: continue
                if (layout.width !in .01f..10f || layout.height !in .01f..4f) continue
                put(index, InlineTextContent(Placeholder(layout.width.em, layout.height.em, PlaceholderVerticalAlign.TextCenter)) {
                    Canvas(Modifier.fillMaxSize()) { layout.paint(drawContext.canvas.nativeCanvas, color, size.width / layout.width) }
                })
            }
        }
    }
}

@Composable
private fun Equation(math: MathExpression, modifier: Modifier) {
    val layout = remember(math) { math.layout?.layout() }
    val color = LocalContentColor.current.toArgb()
    val density = LocalDensity.current
    val em = with(density) { 20.sp.toPx() }
    Box(modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        if (layout == null || layout.width * em !in 1f..12000f || layout.height * em !in 1f..4000f) {
            Text(math.source, style = type.bodyMedium, fontFamily = mono)
        } else {
            val size = with(density) { Modifier.size((layout.width * em).toDp(), (layout.height * em).toDp()) }
            Canvas(size.semantics { contentDescription = math.source }) {
                layout.paint(drawContext.canvas.nativeCanvas, color, em)
            }
        }
    }
}

@Composable
internal fun DisplayMath(math: MathExpression) {
    var review by remember(math) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().border(1.dp, palette.outlineVariant, control).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Equation(math, Modifier.weight(1f))
        TextButton({ review = true }) { Text(stringResource(R.string.latex), style = type.labelMedium) }
    }
    if (review) MathSource(math) { review = false }
}

@Composable
internal fun MathSource(math: MathExpression, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var failed by remember { mutableStateOf(false) }
    fun copy(value: String) {
        scope.launch {
            try {
                clipboard.copySensitive(value)
                close()
            } catch (e: CancellationException) { throw e }
            catch (_: RuntimeException) { failed = true }
        }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface, shape = control,
        title = { Text(stringResource(R.string.md_math), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (math.layout != null) Equation(math, Modifier.fillMaxWidth())
            SelectionContainer { Text(math.source, fontFamily = mono, style = type.bodyMedium) }
            if (failed) Text(stringResource(R.string.copy_error), color = palette.error, style = type.bodySmall)
            ActionButton(stringResource(R.string.copy_for_zulip)) { copy(math.markdown) }
            ActionButton(stringResource(R.string.copy_latex), secondary = true) { copy(math.source) }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
