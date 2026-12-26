package chat.zurill.android.workspace

import android.graphics.Canvas

/** Replay the themed scene in its own coordinates, without allocating a zoomed bitmap. */
internal fun MerfolkDiagram.paintScaled(canvas: Canvas, scaleX: Float, scaleY: Float = scaleX,
                                       left: Float = 0f, top: Float = 0f) {
    require(scaleX.isFinite() && scaleX > 0 && scaleY.isFinite() && scaleY > 0)
    require(left.isFinite() && top.isFinite())
    val saved = canvas.save()
    try {
        canvas.translate(left, top)
        canvas.scale(scaleX, scaleY)
        if (canvas.clipRect(0f, 0f, width, height)) paint(canvas)
    } finally {
        canvas.restoreToCount(saved)
    }
}
