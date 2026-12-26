package chat.zurill.android.workspace

import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.Lifecycle
import chat.zurill.core.PreviewLimitExceeded
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `recycled image row restores only the aspect ratio and waits for fresh positioning`() {
        val viewport = PreviewViewport()
        viewport.measured(1440, 720)
        viewport.positioned(Rect(0f, 0f, 100f, 50f))
        assertTrue(viewport.active(true, Lifecycle.State.RESUMED))
        val restored = requireNotNull(PreviewViewport.saver.restore(requireNotNull(viewport.ratio)))
        assertEquals(2f, restored.ratio)
        assertFalse(restored.active(true, Lifecycle.State.RESUMED))
        restored.positioned(Rect(0f, 0f, 100f, 50f))
        assertTrue(restored.active(true, Lifecycle.State.RESUMED))
    }

    @Test fun `only clipped visible frames are active and their layout survives scrolling away`() {
        val frames = List(300) { PreviewViewport() }
        fun active() = frames.filter { it.active(true, Lifecycle.State.RESUMED) }
        assertTrue(active().isEmpty())
        frames[1].positioned(Rect(0f, 10f, 100f, 11f))
        frames[2].positioned(Rect(0f, 11f, 100f, 91f))
        frames[3].positioned(Rect(0f, 91f, 100f, 91f))
        assertEquals(frames.slice(1..2), active())
        assertFalse(frames[1].active(false, Lifecycle.State.RESUMED))
        assertFalse(frames[2].active(true, Lifecycle.State.STARTED))
        frames[1].measured(1440, 720)
        frames[1].positioned(Rect.Zero)
        frames[2].positioned(Rect.Zero)
        frames.last().positioned(Rect(0f, 0f, 100f, 100f))
        assertEquals(listOf(frames.last()), active())
        assertEquals(2f, frames[1].ratio)
    }

    @Test fun `the private file has no name before the first write and only the animation mapping survives`() = runBlocking {
        lateinit var handle: RandomAccessFile
        val frames = withPreviewFile(folder.root, { out ->
            assertTrue(folder.root.list()!!.isEmpty())
            out.write(byteArrayOf(11, 12, 13))
        }) { file ->
            handle = file
            assertEquals(11, file.read())
            file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
        }
        assertFalse(handle.channel.isOpen)
        assertTrue(frames.isReadOnly)
        assertEquals(13, frames.get(2).toInt())
    }

    @Test fun `cancelling a partial transfer leaves no path or decode`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var decoded = false
        val job = launch {
            withPreviewFile(folder.root, { out ->
                out.write(42)
                started.complete(Unit)
                awaitCancellation()
            }) { decoded = true }
        }
        started.await()
        job.cancelAndJoin()
        assertFalse(decoded)
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun `downsampling limits both long edges and total pixels with smaller animation buffers`() {
        assertEquals(1440 to 810, previewDimensions(7680, 4320, INLINE_IMAGE_SIDE, false))
        assertEquals(4096 to 1024, previewDimensions(8192, 2048, FULL_IMAGE_SIDE, false))
        assertEquals(2048 to 512, previewDimensions(8192, 2048, FULL_IMAGE_SIDE, true))
        assertEquals(1080 to 270, previewDimensions(8192, 2048, INLINE_IMAGE_SIDE, true))
        assertEquals(45 to 90, previewDimensions(45, 90, FULL_IMAGE_SIDE, false))
        assertEquals(1 to 1440, previewDimensions(1, 16384, INLINE_IMAGE_SIDE, false))
        for ((side, animated, limit) in listOf(Triple(INLINE_IMAGE_SIDE, false, 1_440_000),
                Triple(INLINE_IMAGE_SIDE, true, 1_000_000), Triple(FULL_IMAGE_SIDE, false, 8_000_000),
                Triple(FULL_IMAGE_SIDE, true, 3_000_000))) {
            val (width, height) = previewDimensions(8000, 8000, side, animated)
            assertEquals(width, height)
            assertTrue(width * height <= limit)
            assertTrue((width + 1) * (height + 1) > limit)
        }
        for ((width, height) in listOf(0 to 100, 16385 to 10, 8000 to 8001, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(PreviewLimitExceeded::class.java) { previewDimensions(width, height, FULL_IMAGE_SIDE, false) }
        }
    }
}
