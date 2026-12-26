package chat.zurill.android.workspace

import android.graphics.Paint
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
internal fun ShareTable(table: Block.Table, source: String? = null) {
    val clock = LocalClock.current
    val emoji = LocalEmojiStyle.current
    ShareFiles(emptyList(), R.string.share_table, source) { share ->
        val snapshot = remember(table, clock, emoji) {
            val zone = ZoneId.systemDefault()
            table.export { span -> span.time?.atZone(zone)?.let(clock::global) ?: span.unicode?.let(emoji::label) ?: span.text }
        }
        CardFormats("table", snapshot, stringResource(R.string.table_dimensions, snapshot.rows.size, snapshot.columns), share) {
            tablePicture(snapshot)
        }
        DropdownMenuItem(text = { Text(stringResource(R.string.share_csv)) }, onClick = {
            share(Export(R.string.share_csv, "table.csv") { stream ->
                val writer = stream.bufferedWriter()
                snapshot.writeCsv(writer)
                writer.flush()
            })
        })
    }
}

@Composable
internal fun ShareWidget(widget: MessageWidget) {
    ShareFiles(emptyList(), if (widget.poll) R.string.share_poll else R.string.share_tasks) { share ->
        // Freeze what was reviewed, including counts, for the lifetime of this menu.
        val snapshot = remember { widget }
        val heading = stringResource(if (snapshot.poll) R.string.poll else R.string.task_list)
        val total = snapshot.items.sumOf { it.votes }
        val summary = if (snapshot.poll) stringResource(if (total == 1) R.string.one_vote else R.string.votes, total)
            else stringResource(R.string.tasks_completed, snapshot.completed, snapshot.items.size)
        CardFormats(if (snapshot.poll) "poll" else "tasks", snapshot, "${snapshot.title}, $summary", share) {
            widgetPicture(snapshot, heading, summary)
        }
    }
}

private class CardPreview(val picture: VectorPicture, val image: ImageBitmap)

@Composable
private fun CardFormats(name: String, snapshot: Any, description: String, share: (Export) -> Unit, build: CardStyle.() -> VectorPicture) {
    val resources = LocalResources.current
    val colors = palette
    val preview by key(snapshot, colors, description, resources) {
        produceState<Result<CardPreview>?>(null) {
            value = withContext(Dispatchers.Default) {
                try {
                    val picture = CardStyle(colors, resources.getFont(R.font.inter)).build()
                    Result.success(CardPreview(picture, picture.bitmap(1200, 900_000).asImageBitmap()))
                } catch (e: RuntimeException) { ensureActive(); Result.failure(e) }
            }
        }
    }
    val rendered = preview?.getOrNull()
    Box(Modifier.width(272.dp).heightIn(min = 60.dp, max = 270.dp).padding(10.dp), contentAlignment = Alignment.Center) {
        when {
            preview == null -> CircularProgressIndicator(Modifier.size(24.dp))
            rendered == null -> Text(stringResource(R.string.picture_limit), style = type.bodyMedium)
            else -> Image(rendered.image, description, Modifier.fillMaxWidth())
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
    if (rendered != null) for (file in rendered.picture.exports(name)) {
        DropdownMenuItem(text = { Text(stringResource(file.label)) }, onClick = { share(file) })
    }
}

private class CardStyle(colors: ColorScheme, private val font: Typeface) {
    val background = colors.surface.toArgb()
    val surface = colors.surfaceContainerHigh.toArgb()
    val line = colors.outlineVariant.toArgb()
    val accent = colors.secondary.toArgb()
    val ink = colors.onSurface.toArgb()
    val muted = colors.onSurfaceVariant.toArgb()
    val body = pen(24, 440, ink)
    val strong = pen(24, 620, ink)
    val small = pen(20, 480, muted)
    val title = pen(32, 620, ink)
    private fun pen(size: Int, weight: Int, tint: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(font, weight, false)
        textSize = size.toFloat()
        color = tint
    }
}

/** Use Android's line breaks for both formats. No HTML, URLs, voter IDs or interaction controls. */
private class Lines(value: String, val pen: TextPaint, width: Int, alignment: TableAlignment? = null) {
    private val text = value.replace("\t", "    ")
    private val layout = StaticLayout.Builder.obtain(text.withTableAlignment(alignment), 0, text.length, pen, width)
        .setIncludePad(false).build()
    val height = layout.height

    fun draw(target: VectorCanvas, x: Int, y: Int) {
        for (i in 0 until layout.lineCount) {
            val part = text.substring(layout.getLineStart(i), layout.getLineEnd(i)).trimEnd('\r', '\n')
            target.label(part, x + layout.getLineLeft(i).roundToInt(), y + layout.getLineBaseline(i), pen)
        }
    }
}

private fun CardStyle.tablePicture(table: TableExport): VectorPicture {
    require(table.columns in 1..128 && table.rows.size <= 1000 && table.rows.size * table.columns <= 8192)
    val widths = IntArray(table.columns) { 140 }
    for (row in table.rows) row.forEachIndexed { column, text ->
        widths[column] = maxOf(widths[column], (ceil(strong.measureText(text)).toInt() + 56).coerceAtMost(440))
    }
    val rows = table.rows.mapIndexed { y, row -> row.mapIndexed { x, text ->
        Lines(text, if (y to x in table.headers) strong else body, widths[x] - 40, table.alignments.getOrNull(x))
    } }
    val heights = rows.map { row -> (row.maxOfOrNull { it.height } ?: 0) + 32 }
    val width = widths.sum()
    return VectorPicture(width + 48, heights.sum() + 48, background) {
        var top = 24
        for ((y, row) in rows.withIndex()) {
            var left = 24
            for ((x, cell) in row.withIndex()) {
                if (y to x in table.headers) rect(left, top, widths[x], heights[y], surface)
                cell.draw(this, left + 20, top + 16)
                left += widths[x]
            }
            rect(24, top, width, 2, line)
            top += heights[y]
        }
        rect(24, top, width, 2, line)
        rect(24, 24, 2, top - 24, line)
        rect(22 + width, 24, 2, top - 24, line)
    }
}

private fun CardStyle.widgetPicture(widget: MessageWidget, heading: String, summary: String): VectorPicture {
    require(widget.items.size <= 1001)
    val question = widget.title.takeIf(String::isNotBlank)?.let { Lines(it, title, 640) }
    val labels = widget.items.map { Lines(it.label, body, if (widget.poll) 520 else 588) }
    val details = widget.items.map { item -> item.description.takeIf(String::isNotBlank)?.let { Lines(it, small, 588) } }
    val heights = labels.indices.map { labels[it].height + (details[it]?.height?.plus(6) ?: 0) + if (widget.poll) 54 else 40 }
    val first = 94 + (question?.height?.plus(24) ?: 0)
    val maxVotes = widget.voteScale
    return VectorPicture(720, first + heights.sum() + 16, background) {
        label(heading, 40, 54, small)
        label(summary, 680 - small.measureText(summary).roundToInt(), 54, small)
        question?.draw(this, 40, 80)
        if (!widget.poll && labels.isNotEmpty()) {
            rect(40, first - 8, 640, 8, surface, 4)
            rect(40, first - 8, 640 * widget.completed / labels.size, 8, accent, 4)
        }
        var y = first
        for ((i, item) in widget.items.withIndex()) {
            val left = if (widget.poll) 40 else 92
            labels[i].draw(this, left, y + 20)
            details[i]?.draw(this, left, y + 26 + labels[i].height)
            if (widget.poll) {
                val count = item.votes.toString()
                label(count, 680 - strong.measureText(count).roundToInt(), y + 20 - body.ascent().roundToInt(), strong)
                rect(40, y + heights[i] - 20, 640, 12, surface, 6)
                rect(40, y + heights[i] - 20, (640f * item.votes / maxVotes).roundToInt(), 12, accent, 6)
            } else {
                if (i > 0) rect(40, y, 640, 1, line)
                rect(40, y + 21, 30, 30, if (item.completed) accent else muted, 6)
                if (!item.completed) rect(43, y + 24, 24, 24, background, 4) else {
                    val check = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3.5f; color = background }
                    drawLine(46f, y + 35f, 53f, y + 42f, check)
                    drawLine(52f, y + 42f, 64f, y + 29f, check)
                }
            }
            y += heights[i]
        }
    }
}
