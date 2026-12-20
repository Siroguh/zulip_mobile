package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.Block

@Composable
internal fun rememberDiagram(block: Block.Code): DiagramResult? {
    val context = LocalContext.current
    val cache = LocalThumbnails.current
    val dark = palette.surfaceContainer.luminance() < .5f
    val result by key(block.text, dark, cache) {
        produceState<DiagramResult?>(null) { value = Pele.render(context, block.text, dark, cache) }
    }
    return result
}

@Composable
internal fun Diagram(block: Block.Code, ready: DiagramResult?, fallback: @Composable () -> Unit) {
    val drawing = ready?.drawing
    when {
        ready == null -> Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp))
        }
        drawing == null -> {
            val error = when {
                block.text.length > Pele.MAX_SOURCE -> stringResource(R.string.diagram_too_large)
                ready.line > 0 -> stringResource(R.string.diagram_line, ready.line)
                else -> stringResource(R.string.diagram_error)
            }
            Text(error, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), color = palette.error, style = type.bodySmall)
            fallback()
        }
        else -> {
            var open by remember(block) { mutableStateOf(false) }
            val label = stringResource(R.string.mermaid_diagram)
            val expand = stringResource(R.string.expand_diagram)
            Image(drawing.bitmap, label, Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 340.dp)
                .clickable(onClickLabel = expand) { open = true }.padding(4.dp))
            if (open) ExpandedDiagram(drawing, block.text, label) { open = false }
        }
    }
}

@Composable
private fun ExpandedDiagram(drawing: Drawing, source: String, label: String, close: () -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surfaceContainer) {
            Column(Modifier.safeDrawingPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                    Text(label, Modifier.weight(1f), style = type.titleMedium)
                    ShareFiles(drawing.exports, R.string.share_diagram, source)
                }
                HorizontalDivider(color = palette.outlineVariant)
                ZoomableImage(drawing.bitmap, label)
            }
        }
    }
}
