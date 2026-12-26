package chat.zurill.android.workspace

import android.content.Context
import android.graphics.*
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.*
import android.print.pdf.PrintedPdfDocument
import android.text.*
import android.text.style.*
import androidx.core.graphics.withClip
import chat.zurill.android.R
import chat.zurill.core.PrintMessage
import kotlinx.coroutines.*

/** A print job owns a fixed snapshot. No Activity, account, URL loader or temporary files. */
internal class MessageDocument(private val context: Context, private val messages: List<PrintMessage>,
                               private val clock: ClockFormat, private val title: String,
                               private val pictures: List<Bitmap?>) : PrintDocumentAdapter() {
    private val scope = MainScope()
    private val failure = context.getString(R.string.print_failed)
    private var layout: Document? = null

    private inline fun <T> withPdf(attributes: PrintAttributes, block: (PrintedPdfDocument) -> T): T {
        val pdf = PrintedPdfDocument(context, attributes)
        return try { block(pdf) } finally { pdf.close() }
    }

    override fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes, signal: CancellationSignal,
                          callback: LayoutResultCallback, extras: Bundle?) {
        layout = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val document = withContext(Dispatchers.Default) {
                    val area = withPdf(newAttributes) { it.pageContentRect }
                    val width = area.width() - 2 * inset
                    val height = area.height() - 2 * inset - footer
                    require(width >= 80 && height >= 60)
                    val pages = TextPages<StaticLayout>(height)
                    for (message in messages) {
                        ensureActive()
                        val text = SpannableStringBuilder()
                        text.append(message.destination, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE).append('\n')
                        text.append(message.sender).append("  ·  ").append(clock.exact(message.timestamp).replace('\n', ' '))
                        text.setSpan(AbsoluteSizeSpan(9), message.destination.length + 1, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        text.append('\n')
                        val body = text.length
                        PrintBody(width, height, clock).appendTo(text, message, pictures)
                        val block = StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            textSize = 11f
                            color = Color.BLACK
                        }, width).setLineSpacing(1f, 1f).setUseLineSpacingFromFallbacks(true).build()
                        pages.add(block, block.lineCount, block.getLineForOffset(body) + 1, block::getLineTop)
                    }
                    Document(newAttributes, width, height, pages.items)
                }
                if (signal.isCanceled) callback.onLayoutCancelled() else {
                    val info = PrintDocumentInfo.Builder("$title.pdf").setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                        .setPageCount(document.pages.size).build()
                    layout = document
                    callback.onLayoutFinished(info, oldAttributes != newAttributes)
                }
            } catch (_: CancellationException) { callback.onLayoutCancelled() }
            catch (_: Exception) { callback.onLayoutFailed(failure) }
        }.let { job -> signal.setOnCancelListener { job.cancel() } }
    }

    override fun onWrite(pages: Array<out PageRange>, destination: ParcelFileDescriptor, signal: CancellationSignal,
                         callback: WriteResultCallback) {
        val document = layout
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val written = withContext(Dispatchers.IO) {
                    requireNotNull(document)
                    val selected = document.pages.indices.filter { page -> pages.any { page in it.start..it.end } }
                    require(selected.isNotEmpty())
                    withPdf(document.attributes) { pdf ->
                        for (index in selected) {
                            ensureActive()
                            val page = pdf.startPage(index)
                            try { document.draw(page.canvas, index) } finally { pdf.finishPage(page) }
                        }
                        ensureActive()
                        ParcelFileDescriptor.AutoCloseOutputStream(destination).use(pdf::writeTo)
                    }
                    selected.map { PageRange(it, it) }.toTypedArray()
                }
                if (signal.isCanceled) callback.onWriteCancelled() else callback.onWriteFinished(written)
            } catch (_: CancellationException) { callback.onWriteCancelled() }
            catch (_: Exception) { callback.onWriteFailed(failure) }
            finally { runCatching { destination.close() } }
        }.let { job -> signal.setOnCancelListener { job.cancel() } }
    }

    override fun onFinish() {
        scope.cancel()
        layout = null
    }

    private class Document(val attributes: PrintAttributes, val width: Int, val height: Int,
                           val pages: List<List<TextSlice<StaticLayout>>>) {
        fun draw(canvas: Canvas, index: Int) {
            canvas.drawColor(Color.WHITE)
            canvas.translate(inset.toFloat(), inset.toFloat())
            for (slice in pages[index]) {
                canvas.withClip(0, slice.y, width, slice.y + slice.height) {
                    translate(0f, (slice.y - slice.top).toFloat())
                    slice.block.draw(this)
                }
            }
            canvas.drawText("${index + 1} / ${pages.size}", width.toFloat(), height + 14f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; textAlign = Paint.Align.RIGHT })
        }
    }

    private companion object {
        const val inset = 24
        const val footer = 18
    }
}

internal class TextSlice<T>(val block: T, val y: Int, val top: Int, val height: Int)

/** Work in PDF points. Keep a short message together and split long ones only between lines. */
internal class TextPages<T>(private val height: Int) {
    val items = mutableListOf<MutableList<TextSlice<T>>>()
    private var y = 0

    fun add(block: T, lines: Int, headingAndFirstLine: Int, top: (Int) -> Int) {
        var start = 0
        while (start < lines) {
            val keep = if (top(lines) <= height) top(lines) else top(headingAndFirstLine).coerceAtMost(height)
            if (items.isEmpty() || start > 0 || y + keep > height) {
                require(items.size < 200)
                items.add(mutableListOf())
                y = 0
            }
            var end = start
            while (end < lines && y + top(end + 1) - top(start) <= height) end++
            require(end > start)
            val size = top(end) - top(start)
            items.last().add(TextSlice(block, y, top(start), size))
            y += size + 12
            start = end
        }
    }
}
