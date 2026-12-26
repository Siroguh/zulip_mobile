package chat.zurill.android.workspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.zurill.android.R
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class Drawing(val bitmap: ImageBitmap, val files: DiagramFiles, val reduced: Boolean = false,
                       private val writePng: suspend (OutputStream) -> Unit) {
    constructor(context: Context, bitmap: ImageBitmap, files: DiagramFiles) :
        this(bitmap, files, writePng = { output -> writeDiagramPng(context, files, output) })

    val bytes = bitmap.width * bitmap.height * 4
    // Rebuild the export list: reusing the SVG closure would pin the original drawing.
    fun reducedTo(image: ImageBitmap) = Drawing(image, files, true, writePng)
    fun svgImage() = files.svgImage()
    val exports = listOf(
        Export(R.string.share_svg, "diagram.svg") { out -> svgImage().use { it.copyTo(out) } },
        Export(R.string.share_png, "diagram.png", writePng),
    )
}

/** Native diagrams replay their scene without a PNG round trip. Pele supplies
 * a PNG and gzipped SVG on its private port; validate both before caching. */
internal class DiagramFiles {
    val png: ByteArray?
    private val compressed: ByteArray?
    val native: MerfolkDiagram?
    // Include a conservative estimate for native drawing commands and text layouts.
    val bytes get() = native?.let { 64 * 1024 + it.svg.length * 12 } ?: (png!!.size + compressed!!.size)
    fun svgImage(): InputStream = native?.svg?.byteInputStream() ?: GZIPInputStream(compressed!!.inputStream())

    constructor(diagram: MerfolkDiagram) {
        native = diagram
        compressed = null
        png = null
    }

    constructor(result: String) {
        native = null
        val split = result.indexOf('\n')
        require(split in 1..8_000_000 && result.length - split - 1 in 1..5_333_336)
        png = Base64.getDecoder().decode(result.substring(0, split))
        compressed = Base64.getDecoder().decode(result.substring(split + 1))
        require(png.size <= 6_000_000 && compressed.size <= 4_000_000)
        svgImage().use { input ->
            require(input.readNBytes(5).decodeToString() == "<svg ")
            val buffer = ByteArray(8192)
            var size = 5
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                require(size <= 25_600_000)
            }
        }
    }
}

// Bound the bitmap pinned by each visible row independently of export sizing.
internal fun diagramPreviewSize(width: Int, height: Int): Pair<Int, Int> {
    require(width in 1..8192 && height in 1..8192 && width * height <= 6_000_000)
    val scale = minOf(1.0, 4096.0 / maxOf(width, height), sqrt(1_400_000.0 / (width * height)))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

// Even square charts leave room for at least 32 scroll-back images in 12 MiB.
internal fun compactDiagramSize(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1.0, 480.0 / maxOf(width, height), sqrt(96_000.0 / (width * height)))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

internal data class DiagramResult(val drawing: Drawing? = null, val line: Int = 0)

internal object Diagrams {
    const val MAX_SOURCE = 600_000
    private val previews = Dispatchers.Default.limitedParallelism(2)

    private fun preview(diagram: MerfolkDiagram): Bitmap {
        val w = diagram.width
        val h = diagram.height
        val scale = minOf(1200f / maxOf(w, h), sqrt(850_000f / (w * h)))
        val image = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1),
            (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        diagram.paintScaled(Canvas(image), scale)
        return image
    }

    private suspend fun decode(context: Context, files: DiagramFiles) = withContext(previews) {
        val image = files.native?.let(::preview) ?: ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(checkNotNull(files.png)))) { decoder, info, _ ->
            require(info.mimeType == "image/png" && !info.isAnimated)
            val (width, height) = diagramPreviewSize(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(width, height)
        }
        ensureActive()
        image.prepareToDraw()
        Drawing(context.applicationContext, image.asImageBitmap(), files)
    }

    suspend fun compact(drawing: Drawing): Drawing = withContext(previews) {
        val image = drawing.bitmap.asAndroidBitmap()
        val (width, height) = compactDiagramSize(image.width, image.height)
        if (width == image.width && height == image.height) drawing
        else drawing.reducedTo(Bitmap.createScaledBitmap(image, width, height, true).asImageBitmap())
    }

    suspend fun render(context: Context, source: String, dark: Boolean, cache: ThumbnailCache,
                       preparing: Boolean = false) = withContext(Dispatchers.Main.immediate) {
        if (source.length > MAX_SOURCE || source.isBlank()) return@withContext DiagramResult()
        try {
            cache.diagrams.load(DiagramKey(source, dark), { decode(context, it) }, preparing = preparing, native = {
                withContext(previews) {
                    val job = coroutineContext.job
                    val scene = merfolkDiagram(source, dark) { !job.isActive }
                    ensureActive()
                    scene?.let { decode(context, DiagramFiles(it)) }
                }
            }) {
                val result = PeleFallback.render(context, source, dark)
                if ('\n' !in result) DiagramResult(line = result.toIntOrNull() ?: 0)
                else withContext(previews) { DiagramResult(decode(context, DiagramFiles(result))) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { DiagramResult() }
    }
}

/** Referenced only after a failed native attempt for a visible drawing. */
private object PeleFallback {
    private val pageLock = Mutex()
    private var bundled: String? = null

    suspend fun render(context: Context, source: String, dark: Boolean): String {
        val page = pageLock.withLock {
            bundled ?: withContext(Dispatchers.IO) {
                fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
                asset("diagram.html").replace("/* BUNDLED_PELE */", asset("pele.global.js"))
            }.also { bundled = it }
        }
        val request = withContext(Dispatchers.Default) { JSONObject().put("source", source).put("dark", dark).toString() }
        return PeleRenderer.rasterize(context, page, request)
    }
}
