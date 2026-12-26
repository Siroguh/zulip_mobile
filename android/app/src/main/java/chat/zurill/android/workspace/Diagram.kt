package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.Block
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class DiagramPreview(val ready: DiagramResult? = null, val showProgress: Boolean = false)

@Composable
internal fun rememberDiagram(block: Block.Code, visible: Boolean): DiagramPreview {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current.applicationContext
    val cache = LocalThumbnails.current
    val dark = palette.surfaceContainer.luminance() < .5f
    val key = remember(block.text, dark) { DiagramKey(block.text, dark) }
    var error by remember(cache, key) { mutableStateOf<DiagramResult?>(null) }
    if (error != null || !lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)) return DiagramPreview(error)

    // Prefetched rows haven't reported their bounds yet. Observe the cache directly
    // until placement; only visible rows keep their own reference across eviction.
    fun cached() = DiagramPreview(cache.diagrams.cached(key)?.let { DiagramResult(it) })
    if (!visible) return cached()
    var preview by remember(cache, key) { mutableStateOf(cached()) }
    val drawing = preview.ready?.drawing
    if (drawing == null || drawing.reduced) LaunchedEffect(cache, key, lifecycle) {
        cache.observeDiagrams(lifecycle)
        // A stop/start can cancel the render between two compositions. Observe both
        // events directly and resume only an interrupted attempt, never a failure.
        var completed = false
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (completed) return@repeatOnLifecycle
            val cold = drawing == null && key.source.length <= Diagrams.MAX_SOURCE && cache.diagrams.needsRender(key)
            val indicator = if (cold) launch {
                delay(220)
                preview = DiagramPreview(showProgress = true)
            } else null
            try {
                val ready = Diagrams.render(context, key.source, key.dark, cache)
                completed = true
                if (ready.drawing != null) preview = DiagramPreview(ready)
                else if (drawing == null) error = ready // Keep a usable preview if sharpening failed.
            } finally {
                indicator?.cancel()
                if (preview.showProgress) preview = DiagramPreview()
            }
        }
    }
    return preview
}

@Composable
internal fun Diagram(block: Block.Code, preview: DiagramPreview, fallback: @Composable () -> Unit) {
    val ready = preview.ready
    val drawing = ready?.drawing
    val density = LocalDensity.current
    // Keep only the measured dp height across lazy-row recycling, including when
    // the bitmap was evicted and its compressed preview is still being decoded.
    var height by rememberSaveable(block) { mutableFloatStateOf(0f) }
    when {
        ready == null -> Box(Modifier.fillMaxWidth().height(if (height > 0) height.dp else 96.dp), contentAlignment = Alignment.Center) {
            if (preview.showProgress) CircularProgressIndicator(Modifier.size(24.dp))
        }
        drawing == null -> {
            val error = when {
                block.text.length > Diagrams.MAX_SOURCE -> stringResource(R.string.diagram_too_large, Diagrams.MAX_SOURCE)
                ready.line > 0 -> stringResource(R.string.diagram_line, ready.line)
                else -> stringResource(R.string.diagram_error)
            }
            Text(error, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), color = palette.error, style = type.bodySmall)
            fallback()
        }
        else -> {
            // Opening a compact preview must not reset the SVG viewer when the sharp bitmap arrives.
            var open by remember(block, drawing.files) { mutableStateOf<Drawing?>(null) }
            val label = stringResource(R.string.mermaid_diagram)
            val expand = stringResource(R.string.expand_diagram)
            Image(drawing.bitmap, label, Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 340.dp)
                .then(if (drawing.reduced && height > 0) Modifier.height(height.dp) else Modifier)
                .onSizeChanged { height = with(density) { it.height.toDp().value } }
                .clickable(onClickLabel = expand) { open = drawing }.padding(4.dp))
            open?.let { ExpandedDiagram(it, block.text, label) { open = null } }
        }
    }
}

@Composable
private fun ExpandedDiagram(drawing: Drawing, source: String, label: String, close: () -> Unit) = DisableSelection {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surfaceContainer) {
            Column(Modifier.safeDrawingPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                    Text(label, Modifier.weight(1f), style = type.titleMedium)
                    ShareFiles(drawing.exports, R.string.share_diagram, source)
                }
                HorizontalDivider(color = palette.outlineVariant)
                DiagramViewer(drawing, label)
            }
        }
    }
}
