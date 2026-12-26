package chat.zurill.core

import java.io.InputStream
import java.io.SequenceInputStream
import java.io.StringReader
import java.util.Collections
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal const val svgByteLimit = 6_400 * 1024
private const val attributeLimit = 51_200
private const val dimensionLimit = 32_768
private const val elementLimit = 38_400

/** Both resources share one validated drawing. The still skips animation nodes, including infinite loops. */
class SvgPreview internal constructor(bytes: ByteArray, animations: List<IntRange>, val ratio: Float) {
    internal val byteCount = bytes.size
    val still = SvgResource(bytes, animations)
    val animation = if (animations.isEmpty()) null else SvgResource(bytes, emptyList())
}

class SvgResource internal constructor(private val bytes: ByteArray, private val omit: List<IntRange>) {
    fun open(): InputStream {
        if (omit.isEmpty()) return bytes.inputStream()
        val parts = ArrayList<InputStream>(omit.size + 1)
        var start = 0
        for (range in omit) {
            if (start < range.first) parts += bytes.inputStream(start, range.first - start)
            start = range.last + 1
        }
        parts += bytes.inputStream(start, bytes.size - start)
        return SequenceInputStream(Collections.enumeration(parts))
    }
}

fun svgPreview(bytes: ByteArray): SvgPreview {
    require(bytes.size in 1..svgByteLimit)
    // Parse characters, never a URL or a byte stream whose encoding an XML declaration can change.
    val source = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    require("<!DOCTYPE" !in source && "<!ENTITY" !in source)
    val handler = SvgReader()
    val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = false }
    factory.newSAXParser().parse(InputSource(StringReader(source)), handler)
    return handler.preview()
}

private const val svgNamespace = "http://www.w3.org/2000/svg"
private val shapes = setOf("path", "rect", "circle", "ellipse", "line", "polyline", "polygon", "text", "tspan")
private val containers = setOf("g", "defs", "linearGradient", "radialGradient", "stop", "title", "desc")
private val properties = setOf(
    "id", "version", "viewBox", "preserveAspectRatio", "width", "height", "x", "y", "x1", "x2", "y1", "y2",
    "d", "points", "pathLength", "r", "rx", "ry", "cx", "cy", "transform", "opacity", "fill", "fill-opacity",
    "fill-rule", "stroke", "stroke-opacity", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-miterlimit",
    "stroke-dasharray", "stroke-dashoffset", "vector-effect", "color", "gradientUnits", "gradientTransform", "fx", "fy",
    "offset", "stop-color", "stop-opacity", "dx", "dy", "font-family", "font-size", "font-weight", "font-style",
    "text-anchor", "dominant-baseline", "letter-spacing",
)
private val timing = setOf("attributeName", "attributeType", "type", "from", "to", "by", "values", "keyTimes", "keySplines",
    "begin", "dur", "repeatCount", "calcMode", "fill", "additive", "path", "rotate", "keyPoints")
private val targets = setOf("opacity", "fill", "stroke", "fill-opacity", "stroke-opacity", "stroke-width", "stroke-dashoffset",
    "x", "y", "r", "rx", "ry", "cx", "cy", "stop-color", "stop-opacity", "offset", "stroke-dasharray")
private val transformTypes = setOf("rotate", "translate", "scale", "skewX", "skewY")
private val dimensions = setOf("width", "height")
private val groupShapes = setOf("circle", "ellipse", "path")
private val localPaint = Regex("""url\(\s*#[a-zA-Z0-9_.-]+\s*\)""")
private val localPath = Regex("""#[a-zA-Z0-9_.-]+""")
private val plainValue = Regex("""[a-zA-Z0-9 #%,.()+_;-]*""")
private val clock = Regex("""-?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:ms|s)""")

/** Rebuild a small drawing vocabulary without stylesheets, external links, filters, nested documents
 * or event handlers. Only paints, motion paths and flat groups of static shapes can use local IDs. */
private class SvgReader : DefaultHandler() {
    private val output = PreviewBuffer(svgByteLimit)
    private val drawing = output.bufferedWriter()
    private val animations = mutableListOf<IntRange>()
    private val paths = mutableSetOf<String>()
    private val references = mutableSetOf<String>()
    private val ids = mutableSetOf<String>()
    private val duplicates = mutableSetOf<String>()
    private val uses = mutableListOf<String>()
    private class Group(val id: String, val depth: Int, val start: Int, var elements: Int = 1, var bytes: Int = 0)
    private var candidate: Group? = null
    private val groups = mutableMapOf<String, Group>()
    private var allowMotionPath = false
    private var start = -1
    private val elements = ArrayDeque<String>()
    private var remainingValues = 1_638_400
    private var remainingPoints = 819_200
    private var count = 0
    private var hasShape = false
    private var ratio = 1.6f

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = error("Entities are disabled")
    override fun processingInstruction(target: String, data: String?) { error("Processing instructions are disabled") }

    override fun startElement(uri: String, local: String, name: String, attrs: Attributes) {
        val parent = elements.lastOrNull()
        elements.addLast(name)
        val depth = elements.size
        require(depth <= 96 && ++count <= elementLimit && attrs.length <= 64)
        require(parent != "use" || name == "animateTransform")
        if (start >= 0) {
            require(allowMotionPath && name == "mpath" && (0 until attrs.length).count { !metadata(attrs.getQName(it)) } == 1)
            val link = attrs.localReference()
            references += link.drop(1)
            drawing.append("<mpath href=\"").append(link).append("\">")
            allowMotionPath = false
            return
        }
        val motion = name == "animate" || name == "animateTransform" || name == "animateMotion"
        when {
            depth == 1 -> {
                require(name == "svg")
                ratio = attrs.aspectRatio()
            }
            motion -> {
                require(animations.size < 800)
                attrs.checkAnimation(name, parent)
                allowMotionPath = name == "animateMotion" && attrs.getValue("path") == null
                start = byteOffset()
            }
            name in shapes -> hasShape = true
            name == "use" -> uses += attrs.localReference().drop(1)
            else -> require(name in containers)
        }
        // Any grandchild, animation, or nested use disqualifies the entire target group.
        candidate?.let {
            if (depth == it.depth + 1 && name in groupShapes) it.elements++ else candidate = null
        }
        attrs.getValue("id")?.let { id ->
            if (!ids.add(id)) duplicates += id
            if (name == "path") paths += id
            if (name == "g") candidate = Group(id, depth, byteOffset())
        }
        drawing.append('<').append(name)
        if (depth == 1) drawing.append(" xmlns=\"$svgNamespace\"")
        for (i in 0 until attrs.length) {
            val key = attrs.getQName(i)
            val value = attrs.getValue(i)
            if (metadata(key)) continue
            if (name == "use" && (key == "href" || key == "xlink:href")) {
                drawing.append(" href=\"").append(value).append('"')
                continue
            }
            if (key == "xmlns" || key == "xmlns:xlink") {
                require(depth == 1 && value == if (key == "xmlns") svgNamespace else "http://www.w3.org/1999/xlink")
                continue
            }
            require(key in (if (motion) timing else properties))
            if (key == "values") {
                checkValues(name, attrs, value)
            } else {
                require(value.length <= when (key) {
                    "d", "points" -> 1_638_400
                    "path" -> 204_800
                    else -> attributeLimit
                })
                require(plainValue.matches(value))
                if (value.contains("url", ignoreCase = true)) {
                    require(!motion && (key == "fill" || key == "stroke") && localPaint.matches(value))
                }
            }
            drawing.append(' ').append(key).append("=\"").append(value).append('"')
        }
        drawing.append('>')
    }

    private fun metadata(key: String) = key.startsWith("aria-") || key == "role" || key == "focusable"

    private fun Attributes.localReference(): String {
        val href = getValue("href")
        val xlink = getValue("xlink:href")
        require(href == null || xlink == null)
        val link = requireNotNull(href ?: xlink)
        require(link.length <= attributeLimit && localPath.matches(link))
        return link
    }

    private fun checkValues(name: String, attrs: Attributes, values: String) {
        val target = attrs.getValue("attributeName")
        val limit = minOf(3_200, remainingValues)
        if (name == "animateTransform" && attrs.getValue("type") == "translate") {
            remainingValues -= NumericValues(values).validate(minOf(819_200, remainingValues), translate = true)
        } else if (target == "points") {
            val (frames, points) = NumericValues(values).pointFrames(limit, remainingPoints)
            remainingValues -= frames
            remainingPoints -= points
        } else {
            require(values.length <= attributeLimit)
            remainingValues -= if (target in dimensions) {
                NumericValues(values).validate(limit, translate = false)
            } else {
                require(plainValue.matches(values) && !values.contains("url", ignoreCase = true))
                (1 + values.count { it == ';' }).also { require(it <= limit) }
            }
        }
    }

    override fun characters(chars: CharArray, offset: Int, length: Int) {
        val blankOnly = start >= 0 || elements.lastOrNull() == "use"
        val end = offset + length
        var chunk = offset
        for (i in offset until end) {
            val c = chars[i]
            if (!c.isWhitespace()) {
                require(!blankOnly)
                candidate = null
            }
            val escaped = when (c) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                else -> continue
            }
            drawing.write(chars, chunk, i - chunk)
            drawing.write(escaped)
            chunk = i + 1
        }
        drawing.write(chars, chunk, end - chunk)
    }

    override fun endElement(uri: String, local: String, name: String) {
        drawing.append("</").append(name).append('>')
        candidate?.let {
            if (it.depth == elements.size) {
                it.bytes = byteOffset() - it.start
                if (it.elements > 1) groups[it.id] = it
                candidate = null
            }
        }
        if (start >= 0 && name != "mpath") {
            animations += start until byteOffset()
            start = -1
        }
        elements.removeLast()
    }

    private fun byteOffset(): Int {
        drawing.flush()
        return output.size()
    }

    fun preview(): SvgPreview {
        require(hasShape && elements.isEmpty() && paths.containsAll(references) && references.none { it in duplicates })
        drawing.close()
        // Resolve forward references only after seeing every ID. Charge every instance of a group.
        var expandedBytes = output.size()
        for (id in uses) {
            require(id !in duplicates)
            val group = requireNotNull(groups[id])
            expandedBytes += group.bytes
            count += group.elements
            require(expandedBytes <= svgByteLimit && count <= elementLimit)
        }
        return SvgPreview(output.toByteArray(), animations, ratio)
    }
}

/** Scan once without allocating a list or substring for each position. */
private class NumericValues(private val text: String) {
    private var index = 0

    fun pointFrames(limit: Int, budget: Int): Pair<Int, Int> {
        var frames = 0
        var size = 0
        var total = 0
        do {
            require(++frames <= limit)
            spaces()
            var points = 0
            do {
                require(++points <= 4_096 && ++total <= budget)
                number(100_000, signed = true)
                require(nextCoordinate())
                number(100_000, signed = true)
            } while (nextCoordinate())
            if (frames == 1) size = points else require(points == size)
        } while (take(';'))
        require(index == text.length)
        return frames to total
    }

    fun validate(limit: Int, translate: Boolean): Int {
        var count = 0
        do {
            require(++count <= limit)
            spaces()
            if (translate) {
                number(100_000, signed = true)
                // SVG translate accepts x alone or x and y separated by whitespace or a comma.
                if (nextCoordinate()) {
                    number(100_000, signed = true)
                    spaces()
                }
            } else {
                number(dimensionLimit, signed = false)
                spaces()
            }
        } while (take(';'))
        require(index == text.length)
        return count
    }

    private fun nextCoordinate(): Boolean {
        val end = index
        spaces()
        if (index == text.length || text[index] == ';') return false
        require(take(',') || index > end)
        spaces()
        return true
    }

    private fun number(max: Int, signed: Boolean) {
        val start = index
        if (!take('+') && signed) take('-')
        var digits = 0
        var whole = 0
        while (index < text.length && text[index] in '0'..'9') {
            whole = whole * 10 + (text[index++] - '0')
            require(whole <= max)
            digits++
        }
        if (take('.')) {
            while (index < text.length && text[index] in '0'..'9') {
                require(whole < max || text[index] == '0')
                index++
                digits++
            }
        }
        require(digits > 0 && index - start <= 24)
    }

    private fun spaces() {
        while (index < text.length && text[index] == ' ') index++
    }

    private fun take(c: Char): Boolean {
        if (index == text.length || text[index] != c) return false
        index++
        return true
    }
}

private fun Attributes.aspectRatio(): Float {
    fun size(key: String) = getValue(key)?.let { value ->
        require(value.length <= attributeLimit)
        val number = value.removeSuffix("px").removeSuffix("%").toFloat()
        require(number in 0.01f..dimensionLimit.toFloat())
        number.takeUnless { value.endsWith('%') }
    }
    val width = size("width")
    val height = size("height")
    val box = getValue("viewBox")?.let { value ->
        require(value.length <= 128)
        val coords = value.trim().split(Regex("[,\\s]+")).map { it.toFloat() }
        require(coords.size == 4 && coords.all { it in -100000f..100000f } && coords[2] >= .001f && coords[3] >= .001f)
        coords[2] / coords[3]
    }
    return if (width != null && height != null) width / height else box ?: 1.6f
}

private fun Attributes.checkAnimation(name: String, parent: String?) {
    val target = getValue("attributeName")
    when {
        name == "animateTransform" -> require(target == "transform" && getValue("type") in transformTypes)
        name == "animateMotion" -> require(target == null)
        target in dimensions || target == "points" -> {
            require(if (target == "points") parent == "polyline" || parent == "polygon" else parent == "rect")
            require(getValue("values") != null)
            require(getValue("from") == null && getValue("to") == null && getValue("by") == null)
            require(getValue("additive") == null || getValue("additive") == "replace")
        }
        else -> require(target in targets)
    }
    val duration = requireNotNull(getValue("dur"))
    require(duration.length <= 24 && clock.matches(duration))
    val seconds = if (duration.endsWith("ms")) duration.dropLast(2).toDouble() / 1000 else duration.dropLast(1).toDouble()
    require(seconds in 0.05..3600.0)
    getValue("begin")?.let { require(it == "0" || it.length <= 24 && clock.matches(it)) }
}
