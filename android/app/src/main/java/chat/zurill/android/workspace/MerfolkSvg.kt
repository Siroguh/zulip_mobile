@file:OptIn(com.makeramen.merfolk.core.MerfolkInternal::class, com.makeramen.merfolk.core.MerfolkPreview::class)

package chat.zurill.android.workspace

import com.makeramen.merfolk.core.*

private const val maxSvgBytes = 25_600_000

/** Merfolk supplies the draw list but no SVG backend. Emit only known geometry and typed
 * colors. The only source text copied to the document is XML-escaped, visible label text.
 * Group IDs, click targets, CSS, links, images and other metadata never leave the scene. */
internal class MerfolkSvg(
    private val scene: Scene,
    private val palette: Palette,
    private val weightAdjustment: Int = 0,
    private val fontSize: (Float) -> Float = { it },
    private val ensureActive: () -> Unit = {},
    byteLimit: Int = maxSvgBytes,
) {
    private val out = StringBuilder()
    private var remaining = minOf(byteLimit, maxSvgBytes)
    private var gradientCount = 0
    // Merfolk's Android scene cache allows 100,000 units total. Bound the work to record
    // one picture even for compact SVG with many tiny commands or repeated dash arrays.
    private var units = 100_000

    private fun charge(cost: Int) {
        require(cost in 0..units)
        units -= cost
        ensureActive()
    }

    // All markup is ASCII. Only label() writes Unicode, accounting for its UTF-8 bytes.
    private fun markup(s: String) {
        require(s.length <= remaining)
        remaining -= s.length
        out.append(s)
    }

    fun export(): String {
        val w = scene.width
        val h = scene.height
        require(w in 1.0..409_600.0 && h in 1.0..409_600.0)
        charge(scene.elements.size)
        markup("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$w\" height=\"$h\" viewBox=\"0 0 $w $h\" font-family=\"Roboto, sans-serif\">")
        markup("<rect width=\"$w\" height=\"$h\"")
        color("fill", ColorRef.Token(Tokens.BACKGROUND))
        markup("/>")

        // Groups only identify elements. Preserve their paint order without recursing.
        val stack = ArrayDeque<Iterator<DrawOp>>()
        stack.addLast(scene.ops.iterator())
        while (stack.isNotEmpty()) {
            val top = stack.last()
            if (!top.hasNext()) {
                stack.removeLast()
                continue
            }
            charge(1)
            when (val op = top.next()) {
                is DrawOp.Group -> stack.addLast(op.ops.iterator())
                is DrawOp.Text -> text(op)
                is DrawOp.Rect -> shape(op.fill, op.stroke) {
                    markup("<rect x=\"${number(op.x)}\" y=\"${number(op.y)}\" width=\"${size(op.width)}\" height=\"${size(op.height)}\"")
                    if (size(op.cornerRadius) > 0) markup(" rx=\"${op.cornerRadius}\"")
                }
                is DrawOp.Ellipse -> shape(op.fill, op.stroke) {
                    markup("<ellipse cx=\"${number(op.centerX)}\" cy=\"${number(op.centerY)}\" rx=\"${size(op.radiusX)}\" ry=\"${size(op.radiusY)}\"")
                }
                is DrawOp.Path -> shape(op.fill, op.stroke) {
                    charge(op.commands.size)
                    markup("<path d=\"")
                    for ((i, c) in op.commands.withIndex()) {
                        if (i % 256 == 0) ensureActive()
                        when (c) {
                            is PathCommand.MoveTo -> markup("M${number(c.x)} ${number(c.y)}")
                            is PathCommand.LineTo -> markup("L${number(c.x)} ${number(c.y)}")
                            is PathCommand.CubicTo -> markup("C${number(c.x1)} ${number(c.y1)} ${number(c.x2)} ${number(c.y2)} ${number(c.x)} ${number(c.y)}")
                            PathCommand.Close -> markup("Z")
                        }
                    }
                    markup("\"")
                }
            }
        }
        markup("</svg>")
        return out.toString()
    }

    private fun number(value: Double): Double {
        require(value in -LayoutValidation.MAX_SIZE..LayoutValidation.MAX_SIZE)
        return value
    }

    private fun size(value: Double): Double {
        require(value >= 0)
        return number(value)
    }

    private fun color(attribute: String, ref: ColorRef?) {
        val rgba = when (ref) {
            is ColorRef.Literal -> ref.color
            is ColorRef.Token -> palette.color(ref.name)
            null -> null
        }
        if (rgba == null) {
            if (attribute == "stop-color") markup(" stop-color=\"#000000\" stop-opacity=\"0\"")
            else markup(" $attribute=\"none\"")
            return
        }
        markup(" $attribute=\"${rgba.hex().take(7)}\"")
        if (rgba.alpha < 255) markup(" ${attribute.removeSuffix("-color")}-opacity=\"${rgba.alpha / 255.0}\"")
    }

    private fun gradient(g: StrokeGradient): String {
        // Only locally generated fragment references are possible, even for named elements.
        val id = "g${++gradientCount}"
        markup("<defs><linearGradient id=\"$id\" gradientUnits=\"userSpaceOnUse\"")
        markup(" x1=\"${number(g.x1)}\" y1=\"${number(g.y1)}\" x2=\"${number(g.x2)}\" y2=\"${number(g.y2)}\">")
        markup("<stop offset=\"0\"")
        color("stop-color", g.from)
        markup("/><stop offset=\"1\"")
        color("stop-color", g.to)
        markup("/></linearGradient></defs>")
        return id
    }

    private inline fun shape(fill: ColorRef?, stroke: Stroke?, geometry: () -> Unit) {
        // Android prepares a DashPathEffect even when the stroke itself is invisible.
        if (stroke != null && stroke.dash.isNotEmpty()) {
            charge(stroke.dash.size)
            require(stroke.dash.sumOf { size(it) } >= 0.1)
        }
        val gradient = stroke?.gradient?.let(::gradient)
        geometry()
        color("fill", fill)
        if (stroke != null && size(stroke.width) > 0) {
            if (gradient == null) color("stroke", stroke.color)
            else markup(" stroke=\"url(#$gradient)\"")
            markup(" stroke-width=\"${stroke.width}\"")
            if (stroke.dash.isNotEmpty()) {
                markup(" stroke-dasharray=\"")
                for ((i, length) in stroke.dash.withIndex()) {
                    if (i % 256 == 0) ensureActive()
                    if (i > 0) markup(" ")
                    markup(length.toString())
                }
                markup("\"")
            }
        }
        markup("/>")
    }

    private fun weight(value: Int) = (value + weightAdjustment).coerceIn(1, 1000)

    private fun text(op: DrawOp.Text) {
        charge(op.lines.size + op.text.length / 16 + op.spans.size)
        number(op.box.x)
        number(op.box.y)
        size(op.box.width)
        size(op.box.height)
        val rotation = op.rotation?.let { " transform=\"rotate(${number(it.degrees)} ${number(it.pivotX)} ${number(it.pivotY)})\"" }
        val scaled = fontSize(size(op.size).toFloat())
        require(scaled.isFinite() && scaled > 0)
        val spans = if (op.spans.isEmpty()) emptyList() else TextSpan.styleRuns(op.text, op.weight, op.spans)
        var firstSpan = 0
        for (line in op.lines) {
            ensureActive()
            require(line.start in 0..line.end && line.end <= op.text.length)
            // Same visible end as StaticLayoutTextMeasurer: trailing spaces have no advance.
            var end = line.end
            while (end > line.start && Character.isWhitespace(op.text[end - 1])) end--
            if (end <= line.start) continue
            markup("<text x=\"${number(line.x)}\" y=\"${number(line.baseline)}\" font-size=\"$scaled\" font-weight=\"${weight(op.weight)}\" xml:space=\"preserve\"")
            color("fill", op.color)
            if (size(line.width) > 0) markup(" textLength=\"${line.width}\" lengthAdjust=\"spacingAndGlyphs\"")
            if (line.rtl) markup(" direction=\"rtl\" text-anchor=\"end\" unicode-bidi=\"embed\"")
            if (rotation != null) markup(rotation)
            markup(">")
            if (spans.isEmpty()) label(op.text, line.start, end) else {
                while (firstSpan < spans.size && spans[firstSpan].end <= line.start) firstSpan++
                for (i in firstSpan until spans.size) {
                    val span = spans[i]
                    if (span.start >= end) break
                    markup("<tspan font-weight=\"${weight(span.style.weight)}\"")
                    if (span.style.italic) markup(" font-style=\"italic\"")
                    if (span.style.role == FontRole.MONOSPACE) markup(" font-family=\"monospace\"")
                    markup(">")
                    label(op.text, maxOf(span.start, line.start), minOf(span.end, end))
                    markup("</tspan>")
                }
            }
            if (line.hyphen) markup("-")
            markup("</text>")
        }
    }

    private fun label(text: String, start: Int, end: Int) {
        var i = start
        while (i < end) {
            val c = text[i++]
            when (c) {
                '&' -> markup("&amp;")
                '<' -> markup("&lt;")
                '>' -> markup("&gt;")
                else -> {
                    // XML 1.0 disallows lone surrogates, most C0 controls and U+FFFE/U+FFFF.
                    val cp = when {
                        c.isHighSurrogate() && i < end && text[i].isLowSurrogate() -> Character.toCodePoint(c, text[i++])
                        c.isSurrogate() || c >= '\ufffe' || (c < ' ' && c !in "\t\r\n") -> 0xfffd
                        else -> c.code
                    }
                    remaining -= when {
                        cp < 0x80 -> 1
                        cp < 0x800 -> 2
                        cp < 0x10000 -> 3
                        else -> 4
                    }
                    require(remaining >= 0)
                    out.appendCodePoint(cp)
                }
            }
        }
    }
}
