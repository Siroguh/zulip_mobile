package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.MAX_MATH_SOURCE
import chat.zurill.core.MathExpression
import chat.zurill.core.Run
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun fitsInline(math: MathExpression, width: Float, height: Float) = width in .01f..10f && height in .01f..4f &&
    '\n' !in math.source && '\r' !in math.source

// null keeps the ordinary source fallback; a pending preview reserves a row
// until we know whether the expression can fit inside the paragraph.
internal class MathPreview(val viewport: Modifier, val image: Typeset? = null, val native: MathLayout? = null,
                           val loading: Boolean = false) {
    val pending get() = image == null && native == null
}

@Composable
internal fun rememberMathPreview(math: MathExpression, inMessage: Boolean = false): MathPreview? {
    val native = math.layout
    if (math.source.length > MAX_MATH_SOURCE || remember(math) { native?.quickToMeasure() == true }) return null
    val context = LocalContext.current
    val cache = LocalThumbnails.current
    return key(math, cache) {
        // A whole message is one list item. Cancel queued work and release large
        // masks as their rows leave the viewport; the shared cache is size-limited.
        var visible by remember { mutableStateOf(!inMessage) }
        val viewport = remember { Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty } }
        val idle = remember { MathPreview(viewport) }
        val preview by produceState<MathPreview?>(idle, visible) {
            if (visible) value = MathPreview(viewport, loading = true)
            value = when {
                !visible -> idle
                native != null -> MathPreview(viewport, native = withContext(Dispatchers.Default) { native.layout() })
                else -> (KaTeX.cached(math, cache) ?: KaTeX.render(context, math, cache))?.let { MathPreview(viewport, image = it) }
            }
        }
        preview
    }
}

@Composable
internal fun MathExpression.needsRow(widthPx: Int, fontSize: TextUnit, preview: MathPreview?): Boolean {
    if (display || source.length > 1024 || (preview != null && layout != null)) return true
    val formula = remember(this) { layout?.layout() }
    val width = formula?.width ?: preview?.image?.width ?: return preview != null
    val height = formula?.height ?: requireNotNull(preview?.image).height
    val em = with(LocalDensity.current) { fontSize.toPx() }
    return !fitsInline(this, width, height) || widthPx > 0 && width * em > widthPx
}

@Composable
internal fun inlineMath(spans: List<Run>, images: Map<MathExpression, Typeset> = emptyMap()): Map<Int, InlineTextContent> {
    val color = LocalContentColor.current.toArgb()
    return remember(spans, color, images) {
        buildMap {
            for ((index, span) in spans.withIndex()) {
                val math = span.math ?: continue
                val image = images[math]
                if (image != null && fitsInline(math, image.width, image.height)) {
                    put(index, InlineTextContent(Placeholder(image.width.em, image.height.em, PlaceholderVerticalAlign.TextCenter)) {
                        Canvas(Modifier.fillMaxSize()) { image.draw(drawContext.canvas.nativeCanvas, color, size.width, size.height) }
                    })
                    continue
                }
                val layout = math.layout?.takeIf { math.source.length <= 1024 && it.quickToMeasure() }?.layout() ?: continue
                if (!fitsInline(math, layout.width, layout.height)) continue
                put(index, InlineTextContent(Placeholder(layout.width.em, layout.height.em, PlaceholderVerticalAlign.TextCenter)) {
                    Canvas(Modifier.fillMaxSize()) { layout.paint(drawContext.canvas.nativeCanvas, color, size.width / layout.width) }
                })
            }
        }
    }
}

@Composable
private fun equationLayout(math: MathExpression, preview: MathPreview?): MathLayout? {
    val layout = if (preview == null) remember(math) { math.layout?.layout() } else preview.native
    val em = with(LocalDensity.current) { messageType.headlineMedium.fontSize.toPx() }
    return layout?.takeIf { it.width * em >= 1f && it.height * em in 1f..16000f }
}

@Composable
private fun TeXSource(source: String, modifier: Modifier = Modifier) {
    val style = messageType.bodyMedium
    val ranges = remember(source) { diagramSourceRanges(source) }
    if (ranges.size <= 1) {
        Text(source, modifier, style = style, fontFamily = mono)
        return
    }
    LazyColumn(modifier.fillMaxWidth().height(240.dp)) {
        items(ranges.size) { index ->
            val range = ranges[index]
            val skipBreak = index < ranges.lastIndex && source[range.last] == '\n'
            Text(source.substring(range.first, if (skipBreak) range.last else range.last + 1), style = style, fontFamily = mono)
        }
    }
}

@Composable
private fun Equation(math: MathExpression, modifier: Modifier, layout: MathLayout?, preview: MathPreview?, showFallback: Boolean = true) {
    val color = LocalContentColor.current.toArgb()
    val density = LocalDensity.current
    val em = with(density) { messageType.headlineMedium.fontSize.toPx() }
    var viewport by remember { mutableIntStateOf(0) }
    val measured = modifier.onSizeChanged { viewport = it.width }
    // Apply canvas limits after wrapping and bound the height of the entire column.
    val rows = remember(layout, viewport, em) {
        layout?.let { requireNotNull(math.layout).lines(it, (if (viewport > 0) viewport else 16000) / em) }
            ?.takeIf { lines -> lines.size <= 256 && lines.all { it.width * em <= 16000f } &&
                lines.sumOf { it.height.toDouble() } * em <= 48000 }
    }
    if (rows == null && preview?.image == null && preview?.pending != true) {
        if (showFallback) TeXSource(math.source, measured.padding(vertical = 6.dp))
        return
    }
    Column(measured.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)
        .semantics { contentDescription = math.source }, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        val image = preview?.image
        if (image != null) {
            // Fit near misses without making a long equation unreadably small.
            val fit = if (viewport == 0) em else (viewport / image.width).coerceIn(.8f * em, em)
            val scale = minOf(fit, 16000f / maxOf(image.width, image.height))
            val size = with(density) { Modifier.size((image.width * scale).toDp(), (image.height * scale).toDp()) }
            Canvas(size) { image.draw(drawContext.canvas.nativeCanvas, color, this.size.width, this.size.height) }
        } else if (rows == null) {
            if (preview?.loading == true) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            else Spacer(Modifier.size(24.dp))
        } else {
            for (line in rows) {
                val size = with(density) { Modifier.size((line.width * em).toDp(), (line.height * em).toDp()) }
                Canvas(size) { line.paint(drawContext.canvas.nativeCanvas, color, em) }
            }
        }
    }
}

@Composable
internal fun DisplayMath(math: MathExpression, preview: MathPreview?) {
    var review by remember(math) { mutableStateOf(false) }
    var measured by remember(math) { mutableIntStateOf(0) }
    val viewport = preview?.viewport ?: Modifier
    val reserve = if (preview?.pending == true) with(LocalDensity.current) { Modifier.heightIn(min = measured.toDp()) }
        else Modifier.onSizeChanged { measured = it.height }
    Row(viewport.then(reserve).fillMaxWidth().border(1.dp, palette.outlineVariant, control).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val layout = equationLayout(math, preview)
        Equation(math, Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.latex)) { review = true }, layout, preview)
        ShareEquation(math, layout, preview)
    }
    if (review) MathSource(math, preview) { review = false }
}

@Composable
private fun ShareEquation(math: MathExpression, layout: MathLayout?, preview: MathPreview?) {
    if (preview?.pending == true) {
        Spacer(Modifier.size(48.dp))
        return
    }
    val picture = layout?.takeIf { it.width <= 654f && it.height <= 654f }
        ?.picture(palette.onSurface.toArgb(), palette.surface.toArgb())
    val exports = picture?.exports("equation") ?: listOfNotNull(preview?.image?.png(palette.onSurface.toArgb(), palette.surface.toArgb()))
    ShareFiles(exports, R.string.share_equation, math.source, R.string.share_latex)
}

@Composable
internal fun MathSource(math: MathExpression, preview: MathPreview? = rememberMathPreview(math), close: () -> Unit) {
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
    val layout = equationLayout(math, preview)
    AlertDialog(onDismissRequest = close, containerColor = palette.surface, shape = control,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.md_math), Modifier.weight(1f), style = type.titleLarge)
            ShareEquation(math, layout, preview)
        } },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (layout != null || preview != null) Equation(math, Modifier.fillMaxWidth(), layout, preview, showFallback = false)
            SelectionContainer { TeXSource(math.source) }
            if (failed) Text(stringResource(R.string.copy_error), color = palette.error, style = type.bodySmall)
            ActionButton(stringResource(R.string.copy_for_zulip)) { copy(math.markdown) }
            ActionButton(stringResource(R.string.copy_latex), secondary = true) { copy(math.source) }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
