@file:OptIn(com.makeramen.merfolk.core.MerfolkInternal::class, com.makeramen.merfolk.core.MerfolkPreview::class)

package chat.zurill.android.workspace

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Typeface
import android.util.DisplayMetrics
import android.util.TypedValue
import com.makeramen.merfolk.android.SceneRenderer
import com.makeramen.merfolk.android.StaticLayoutTextMeasurer
import com.makeramen.merfolk.core.*
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.ceil

internal class MerfolkDiagram(
    val width: Float,
    val height: Float,
    val paint: (Canvas) -> Unit,
    val svg: String,
)

/** Run once on a worker. Exercise class loading, text measurement and recording without a bitmap. */
internal fun prepareMerfolk() {
    merfolkDiagram("xychart-beta\nbar [1,2]", false) { false }
}

private fun checkCancellation(cancelled: () -> Boolean) {
    if (cancelled()) throw CancellationException()
}

/** Bypass the Android module's process-wide source and scene caches. Each call owns its
 * parser and a single work budget for parsing, measurement and as-authored layout. */
internal fun merfolkScene(source: String, measurer: TextMeasurer, cancelled: () -> Boolean): Scene? {
    checkCancellation(cancelled)
    val engine = Merfolk()

    // Merfolk turns exceptions (including a cancellation thrown by the host) into diagnostics.
    // Tell Control to stop normally, then rethrow the original cancellation outside the engine.
    var stopped: CancellationException? = null
    val control = Control(Control.DEFAULT_WORK_BUDGET) {
        try {
            cancelled()
        } catch (e: CancellationException) {
            stopped = e
            true
        }
    }
    fun active(): Boolean {
        stopped?.let { throw it }
        if (control.stopReason == StopReason.CANCELLED) throw CancellationException()
        checkCancellation(cancelled)
        return control.stopReason == null
    }

    // A lenient parse can silently omit an unsupported statement. Let Pele try the full input.
    val parsed = engine.parse(source, ParseMode.STRICT, control)
    if (!active() || parsed.hasErrors || parsed.diagnostics.any { it.code == DiagnosticCode.LABEL_TOO_LONG }) return null
    val model = parsed.model ?: return null
    if (model.isEmpty) return null
    // The planner also catches measurement failures and retries with synthetic metrics.
    // Preserve cancellation even when it originates in the platform measurer itself.
    val guarded = object : TextMeasurer by measurer {
        override fun measure(batch: List<TextRequest>): List<TextMeasurement> = try {
            measurer.measure(batch)
        } catch (e: CancellationException) {
            stopped = e
            control.cancel()
            throw e
        }
    }
    val result = engine.scene(model, guarded, control = control)
    if (!active() || result.diagnostics.any { it.severity == Severity.ERROR || it.code == DiagnosticCode.LABEL_TOO_LONG }) return null
    val scene = result.scene ?: return null
    return scene.takeUnless { it.report.measurerFallback || it.ops.isEmpty() }
}

/** Worker thread. Only the finished vector recording escapes into the replay callback. */
internal fun merfolkDiagram(source: String, dark: Boolean, cancelled: () -> Boolean): MerfolkDiagram? {
    try {
        checkCancellation(cancelled)
        val resources = Resources.getSystem()
        val config = resources.configuration
        val metrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
        val adjustment = StaticLayoutTextMeasurer.weightAdjustment(config)
        fun pixels(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
        val measurer = StaticLayoutTextMeasurer(
            Typeface.DEFAULT, "system", metrics.density, config.fontScale,
            config.locales[0] ?: Locale.getDefault(), adjustment, ::pixels,
        )
        val scene = merfolkScene(source, measurer, cancelled) ?: return null
        val palette = if (dark) scene.dark else scene.light
        // Validate the entire draw list and its limits before passing it to Android graphics.
        val svg = MerfolkSvg(scene, palette, adjustment, { pixels(it) / metrics.density },
            { checkCancellation(cancelled) }).export()
        checkCancellation(cancelled)
        val width = scene.width.toFloat()
        val height = scene.height.toFloat()
        val picture = Picture()
        val canvas = picture.beginRecording(ceil(scene.width).toInt(), ceil(scene.height).toInt())
        try {
            canvas.clipRect(0f, 0f, width, height)
            val renderer = SceneRenderer(measurer)
            renderer.drawBackground(canvas, palette, width, height)
            // SceneRenderer prepares every supplied operation up front, including pinned
            // headers. Record just the main list in paint order, dropping hit targets and
            // checking for cancellation between batches of paths and text layouts.
            for (start in scene.ops.indices step 256) {
                checkCancellation(cancelled)
                val ops = scene.ops.subList(start, minOf(start + 256, scene.ops.size))
                val batch = Scene(scene.width, scene.height, scene.light, scene.dark, ops, emptyList(), scene.report)
                renderer.draw(canvas, MermaidDiagram(batch, emptyList()), palette)
            }
        } finally {
            picture.endRecording()
        }
        checkCancellation(cancelled)
        // Canvas.drawPicture saves/restores the caller's transform. Serialize UI and PNG replays.
        return MerfolkDiagram(width, height, { target -> synchronized(picture) { target.drawPicture(picture) } }, svg)
    } catch (e: CancellationException) {
        throw e
    } catch (_: StackOverflowError) {
        return null
    } catch (_: Exception) {
        return null
    }
}
