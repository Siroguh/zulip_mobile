package chat.zurill.android.workspace

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import chat.zurill.android.ui.palette
import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

// An inner list can scroll while the same message fills the transcript. Track actual
// placements by block identity: identical source may occur many times in one post.
internal class TranscriptDiagram(val block: Block.Code, val shown: Boolean)
internal val LocalTranscriptDiagrams = staticCompositionLocalOf<SnapshotStateList<TranscriptDiagram>?> { null }

@Composable
internal fun TrackTranscriptDiagram(block: Block.Code, visible: Boolean, diagram: Boolean) {
    if (diagram && !visible || !block.mermaid) return
    val placed = LocalTranscriptDiagrams.current ?: return
    if (!block.showDiagram) return
    DisposableEffect(placed, block, diagram) {
        val item = TranscriptDiagram(block, diagram)
        placed.add(item)
        onDispose { placed.remove(item) }
    }
}

internal fun Workspace.diagramThread(): Conversation? {
    val chat = (screen as? Screen.Thread)?.chat ?: return null
    if (loading || problem != null || !mutesLoaded || inspection != null || reactionPicker != null || moving != null ||
        chat.key in topicMoves || deletingTopic == chat.key || postingIssue(chat) != null || topicIssue(chat) != null ||
        !canPreviewUploads(chat)) return null
    if (chat is Conversation.Thread && subscriptions[chat.channel.id]?.channel != chat.channel) return null
    return chat
}

// This is an allowlist for speculative work only. Keep both data series and graph
// layout small, including compact inputs with many edges or points on one line.
private val chart = Regex("""xychart(?:-beta)?(?:\s+(?:horizontal|vertical))?""")
private val graph = Regex("""(?:graph|flowchart)\s+(?:TD|TB|LR|RL|BT)""")
private val series = Regex("""(?:line|bar)\s*\[([^\[\]]+)]""")
private val number = Regex("""-?\d{1,8}(?:\.\d{1,6})?""")
// Android's ICU parser requires escaping both closing braces outside the class.
private val chartInit = Regex("""%%\{init:\s*\{[a-zA-Z0-9"#{}:, \t]+\}\}%%""")

internal fun smallDiagram(source: String): Boolean {
    if (source.length !in 1..512 || source.any { it in "@&<" } || "://" in source) return false
    val lines = source.split('\n', ';').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    if (lines.size !in 2..10 || lines.any { it.length > 160 }) return false
    // Let Merfolk see the original init line. Only skip it for this size check.
    if (chartInit.matches(lines.first())) {
        lines.removeAt(0)
        if (!chart.matches(lines.first())) return false
    }
    if (lines.any { '%' in it }) return false
    val header = lines.first()
    if (graph.matches(header)) return lines.size <= 9 && lines.drop(1).all { line ->
        line.count { it == '-' } == 2 && "-->" in line && line.count { it == '>' } == 1
    }
    if (!chart.matches(header) || ';' in source) return false
    var plots = 0
    for (line in lines.drop(1)) {
        if (line.startsWith("title ") || line.startsWith("x-axis ") || line.startsWith("y-axis ")) {
            if (line.count { it == ',' } >= 16) return false
            continue
        }
        val values = series.matchEntire(line)?.groupValues?.get(1)?.split(',') ?: return false
        if (++plots > 2 || values.size > 16 || values.any { !number.matches(it.trim()) }) return false
    }
    return plots > 0
}

/** Run on Default. Only inspect the parsed top-level blocks: no spoiler descent,
 * live media expansion, upload lookup or composition of speculative rows. */
internal fun Workspace.nearbyDiagrams(visible: List<Long>, placed: List<TranscriptDiagram>, olderFirst: Boolean,
                                      clipped: List<Long> = emptyList()): List<String> {
    val chat = diagramThread() ?: return emptyList()
    val oldest = messages.binarySearchBy(visible.minOrNull() ?: return emptyList()) { it.id }
    val newest = messages.binarySearchBy(visible.maxOrNull() ?: return emptyList()) { it.id }
    if (oldest < 0 || newest < 0 || newest - oldest + 1 != visible.size ||
        visible.any { messages.messageById(it)?.conversation?.key != chat.key }) return emptyList()

    fun blocks(message: Message, limit: Int): List<Block> {
        if (message.conversation.key != chat.key || message.match != null || message.id in updating ||
            message.id == changing || !canPreviewLinkedMedia(message) || message.html.length > limit ||
            !message.html.contains("mermaid", ignoreCase = true)) return emptyList()
        return message.body.blocks
    }
    fun candidate(block: Block?): String? {
        if (block !is Block.Code || !block.showDiagram || !smallDiagram(block.text) || placed.any { it.block.text == block.text }) return null
        return block.text
    }

    val directions = if (olderFirst) listOf(-1, 1) else listOf(1, -1)
    val sources = linkedSetOf<String>()
    // A sender header can peek into view before its chart. Restrict this to short,
    // single-code rows; candidate also excludes manually hidden and visible blocks.
    for (id in clipped) {
        if (id !in visible) continue
        val rows = blocks(messages.messageById(id) ?: continue, 4096)
        if (rows.size <= 3) candidate(rows.filterIsInstance<Block.Code>().singleOrNull())?.let(sources::add)
        if (sources.size == 2) break
    }
    if (sources.size < 2 && placed.any { it.shown }) for (id in visible) {
        val rows = blocks(messages.messageById(id) ?: return emptyList(), 32 * 1024)
        fun shown(block: Block) = placed.any { it.shown && it.block === block }
        val first = rows.indexOfFirst(::shown)
        if (first < 0) continue
        val last = rows.indexOfLast(::shown)
        for (step in directions) {
            if (sources.size == 2) break
            val edge = if (step < 0) first else last
            candidate(rows.getOrNull(edge + step))?.let(sources::add)
        }
        if (sources.size == 2) break
    }
    // Messages are ascending, while the lazy list is reversed and may have extra
    // outgoing rows and paging buttons. Only message keys identify the two edges.
    // Take the nearest eligible message on both sides before either second one.
    // Keep the walk lazy so a full batch doesn't parse any more bodies.
    val sides = directions.map { step ->
        val edge = if (step < 0) oldest else newest
        (1..2).asSequence().mapNotNull { distance ->
            val message = messages.getOrNull(edge + step * distance) ?: return@mapNotNull null
            val rows = blocks(message, 4096)
            val near = if (step < 0) rows.asReversed() else rows
            near.take(3).firstNotNullOfOrNull(::candidate)
        }.iterator()
    }
    repeat(2) {
        for (side in sides) {
            if (sources.size == 4) return sources.toList()
            if (side.hasNext()) sources.add(side.next())
        }
    }
    return sources.toList()
}

private data class TranscriptViewport(val visible: List<Long>, val clipped: List<Long>, val placed: List<TranscriptDiagram>)

@Composable
internal fun PrepareNearbyDiagrams(state: Workspace, store: WorkspaceStore, list: LazyListState,
                                   diagrams: SnapshotStateList<TranscriptDiagram>) {
    val disconnected by store.disconnected.collectAsStateWithLifecycle()
    if (disconnected || LocalReadOnly.current || state.diagramThread() == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val context = LocalContext.current.applicationContext
    val cache = LocalThumbnails.current
    val dark = palette.surfaceContainer.luminance() < .5f
    LaunchedEffect(lifecycle, window, list, cache, dark, state.visit, state.jump, state.messages, state.mutedUsers,
        state.changing, state.updating) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fun viewport(): TranscriptViewport? {
                if (!window.isWindowFocused || list.isScrollInProgress) return null
                val layout = list.layoutInfo
                val visible = layout.visibleItemsInfo.mapNotNull { it.key as? Long }
                val clipped = layout.visibleItemsInfo.mapNotNull {
                    if (it.offset < layout.viewportStartOffset || it.offset + it.size > layout.viewportEndOffset) it.key as? Long else null
                }
                return TranscriptViewport(visible, clipped, diagrams.toList())
            }
            snapshotFlow { viewport() }.collectLatest { view ->
                if (view == null || view.visible.isEmpty()) return@collectLatest
                delay(260)
                // Allow a cold visible render to settle, without queuing behind it.
                if (!cache.diagrams.idle) delay(400)
                if (!cache.diagrams.idle || view != viewport()) return@collectLatest
                val olderFirst = !list.lastScrolledBackward
                val sources = withContext(Dispatchers.Default) {
                    state.nearbyDiagrams(view.visible, view.placed, olderFirst, view.clipped)
                }
                for (source in sources) {
                    val live = store.state.value
                    if (store.disconnected.value || live.visit != state.visit || live.jump != state.jump ||
                        live.messages !== state.messages || live.mutedUsers != state.mutedUsers || live.diagramThread() == null ||
                        live.changing != state.changing || live.updating != state.updating || view != viewport() ||
                        lifecycle.currentState != Lifecycle.State.RESUMED || !cache.diagrams.idle) break
                    if (!cache.diagrams.needsRender(DiagramKey(source, dark))) continue
                    cache.observeDiagrams(lifecycle)
                    Diagrams.render(context, source, dark, cache, preparing = true)
                    delay(80) // Give newly placed rows first use of the renderer.
                }
            }
        }
    }
}
