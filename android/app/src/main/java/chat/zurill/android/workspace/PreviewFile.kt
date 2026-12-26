package chat.zurill.android.workspace

import chat.zurill.core.PreviewLimitExceeded
import chat.zurill.core.PreviewTransfer
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.Channels
import kotlin.math.sqrt
import kotlinx.coroutines.*

/** Unlink before writing any private bytes. The kernel reclaims the file when
 * the last open descriptor and read-only mapping are released. */
internal suspend fun <T> withPreviewFile(directory: File, write: PreviewTransfer, read: suspend (RandomAccessFile) -> T): T =
    withContext(Dispatchers.IO) {
        val path = File.createTempFile("preview-", null, directory)
        val file = try { RandomAccessFile(path, "rw") } catch (e: Exception) {
            path.delete()
            throw e
        }
        file.use {
            check(path.delete())
            write(Channels.newOutputStream(it.channel))
            ensureActive()
            it.seek(0)
            read(it)
        }
    }

internal const val INLINE_IMAGE_SIDE = 1440
internal const val FULL_IMAGE_SIDE = 4096

/** Bound both dimensions and allocation. Playback needs several frame buffers. */
internal fun previewDimensions(width: Int, height: Int, maxSide: Int, animated: Boolean): Pair<Int, Int> {
    val longest = maxOf(width, height)
    val pixels = width.toLong() * height
    if (width <= 0 || height <= 0 || longest > 16384 || pixels > 64_000_000) throw PreviewLimitExceeded()
    val full = maxSide == FULL_IMAGE_SIDE
    val side = if (animated) minOf(maxSide, if (full) 2048 else 1080) else maxSide
    val budget = when {
        animated -> if (full) 3_000_000 else 1_000_000
        full -> 8_000_000
        else -> 1_440_000
    }
    val scale = minOf(1.0, side.toDouble() / longest, sqrt(budget.toDouble() / pixels))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}
