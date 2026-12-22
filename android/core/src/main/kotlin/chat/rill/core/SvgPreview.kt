package chat.rill.core

import java.io.StringReader
import java.util.Base64
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal const val svgByteLimit = 128 * 1024

/** Base64 image resources only. The still contains no animation nodes, even for infinite loops. */
class SvgPreview internal constructor(val still: String, val animation: String?, val ratio: Float)

internal fun svgPreview(bytes: ByteArray): SvgPreview {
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
    "text-anchor", "dominant-baseline", "letter-spacing", "role", "aria-hidden",
)
private val timing = setOf("attributeName", "attributeType", "type", "from", "to", "by", "values", "keyTimes", "keySplines",
    "begin", "dur", "repeatCount", "calcMode", "fill", "additive", "path", "rotate", "keyPoints")
private val targets = setOf("opacity", "fill", "stroke", "fill-opacity", "stroke-opacity", "stroke-width", "stroke-dashoffset",
    "x", "y", "r", "rx", "ry", "cx", "cy", "stop-color", "stop-opacity", "offset", "stroke-dasharray")
private val transformTypes = setOf("rotate", "translate", "scale", "skewX", "skewY")
private val localPaint = Regex("""url\(\s*#[a-zA-Z0-9_.-]+\s*\)""")
private val localPath = Regex("""#[a-zA-Z0-9_.-]+""")
private val plainValue = Regex("""[a-zA-Z0-9 #%,.()+_;-]*""")
private val clock = Regex("""-?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:ms|s)""")

/** Rebuild a small drawing vocabulary. In particular there are no stylesheets, links, reusable
 * subtrees, filters, nested documents or event handlers. Only paints and motion paths can use local IDs. */
private class SvgReader : DefaultHandler() {
    private val drawing = StringBuilder()
    private val animations = mutableListOf<IntRange>()
    private val paths = mutableSetOf<String>()
    private val references = mutableSetOf<String>()
    private var allowMotionPath = false
    private var start = -1
    private var depth = 0
    private var count = 0
    private var hasShape = false
    private var ratio = 1.6f

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = error("Entities are disabled")
    override fun processingInstruction(target: String, data: String?) { error("Processing instructions are disabled") }

    override fun startElement(uri: String, local: String, name: String, attrs: Attributes) {
        require(++depth <= 24 && ++count <= 768 && attrs.length <= 32)
        if (start >= 0) {
            require(allowMotionPath && name == "mpath" && attrs.length == 1)
            val link = requireNotNull(attrs.getValue("href") ?: attrs.getValue("xlink:href"))
            require(localPath.matches(link))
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
                require(animations.size < 16)
                attrs.checkAnimation(name)
                allowMotionPath = name == "animateMotion" && attrs.getValue("path") == null
                start = drawing.length
            }
            name in shapes -> hasShape = true
            else -> require(name in containers)
        }
        if (name == "path") attrs.getValue("id")?.let { paths += it }
        drawing.append('<').append(name)
        if (depth == 1) drawing.append(" xmlns=\"$svgNamespace\"")
        for (i in 0 until attrs.length) {
            val key = attrs.getQName(i)
            val value = attrs.getValue(i)
            if (key == "xmlns" || key == "xmlns:xlink") {
                require(depth == 1 && value == if (key == "xmlns") svgNamespace else "http://www.w3.org/1999/xlink")
                continue
            }
            require(key in (if (motion) timing else properties))
            require(value.length <= when (key) {
                "d", "points" -> 32768
                "path" -> 4096
                else -> 1024
            })
            require(plainValue.matches(value))
            if (value.contains("url", ignoreCase = true)) {
                require(!motion && (key == "fill" || key == "stroke") && localPaint.matches(value))
            }
            drawing.append(' ').append(key).append("=\"").append(value).append('"')
        }
        drawing.append('>')
    }

    override fun characters(chars: CharArray, offset: Int, length: Int) {
        val text = String(chars, offset, length)
        require(start < 0 || text.isBlank())
        drawing.append(text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
    }

    override fun endElement(uri: String, local: String, name: String) {
        drawing.append("</").append(name).append('>')
        if (start >= 0 && name != "mpath") {
            animations += start until drawing.length
            start = -1
        }
        depth--
    }

    fun preview(): SvgPreview {
        require(hasShape && depth == 0 && paths.containsAll(references))
        fun encode(): String {
            val bytes = drawing.toString().encodeToByteArray()
            require(bytes.size <= svgByteLimit)
            return Base64.getEncoder().encodeToString(bytes)
        }
        val animation = if (animations.isEmpty()) null else encode()
        for (range in animations.asReversed()) drawing.deleteRange(range.first, range.last + 1)
        return SvgPreview(encode(), animation, ratio)
    }
}

private fun Attributes.aspectRatio(): Float {
    fun size(key: String) = getValue(key)?.let { value ->
        val number = value.removeSuffix("px").removeSuffix("%").toFloat()
        require(number in 0.01f..8192f)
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

private fun Attributes.checkAnimation(name: String) {
    val target = getValue("attributeName")
    when (name) {
        "animateTransform" -> require(target == "transform" && getValue("type") in transformTypes)
        "animateMotion" -> require(target == null)
        else -> require(target in targets)
    }
    val duration = requireNotNull(getValue("dur"))
    require(duration.length <= 24 && clock.matches(duration))
    val seconds = if (duration.endsWith("ms")) duration.dropLast(2).toDouble() / 1000 else duration.dropLast(1).toDouble()
    require(seconds in 0.05..3600.0)
    getValue("begin")?.let { require(it == "0" || it.length <= 24 && clock.matches(it)) }
    getValue("values")?.let { require(it.count { c -> c == ';' } < 64) }
}
