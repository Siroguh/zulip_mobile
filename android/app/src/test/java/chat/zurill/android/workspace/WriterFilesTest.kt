package chat.zurill.android.workspace

import chat.zurill.android.R
import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WriterFilesTest {
    private fun file() = WritingFile("note.txt", "text/plain", byteArrayOf(1))

    @Test fun `selection uses the exact reviewed bytes and preserves pick order across batches`() = runBlocking {
        val source = byteArrayOf(5, 6)
        val images = readWriterFiles(emptyList(), 1, images = true) {
            Upload("chart.png", "IMAGE/PNG", null) { source.inputStream() }
        }
        source.fill(0)
        val selection = readWriterFiles(images, 2, images = false) { index ->
            Upload("part$index", if (index == 0) null else "text/plain; charset=utf-8", null) { source.inputStream() }
        }
        assertEquals(listOf("chart.png", "part0", "part1"), selection.map { it.name })
        assertEquals(listOf("image/png", "application/octet-stream", "text/plain"), selection.map { it.mime })
        assertArrayEquals(byteArrayOf(5, 6), selection.first().bytes())
        assertSame(images.single(), selection.first())
    }

    @Test fun `overcount and advertised oversize fail before opening a stream`() {
        assertThrows(PreviewLimitExceeded::class.java) {
            runBlocking { readWriterFiles(listOf(file()), WRITING_FILE_LIMIT, false) { error("queried") } }
        }
        assertThrows(PreviewLimitExceeded::class.java) {
            runBlocking {
                readWriterFiles(listOf(file()), 1, false) {
                    Upload("part", null, WRITING_BYTE_LIMIT.toLong()) { error("opened") }
                }
            }
        }
    }

    @Test fun `untrusted provider sizes cannot exceed the remaining aggregate or leave a partial selection`() {
        val existing = listOf(WritingFile("large", "application/octet-stream", ByteArray(WRITING_BYTE_LIMIT - 3)))
        val last = byteArrayOf(1, 2, 3, 4).inputStream()
        assertThrows(PreviewLimitExceeded::class.java) {
            runBlocking {
                readWriterFiles(existing, 2, false) { index ->
                    if (index == 0) Upload("first", null, null) { byteArrayOf(1, 2).inputStream() }
                    else Upload("last", null, 1L) { last }
                }
            }
        }
        assertEquals(2, last.available()) // one remaining byte and one overflow probe
        assertEquals(1, existing.size)
    }

    @Test fun `photo picker rejects arbitrary documents and unsafe names fail closed`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { readWriterFiles(emptyList(), 1, true) { Upload("a.png", "text/plain", null) { error("opened") } } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { readWriterFiles(emptyList(), 1, false) { Upload("..", null, null) { byteArrayOf(1).inputStream() } } }
        }
    }

    @Test fun `only one picker can consume a result and a new panel inherits no pending save or selection`() {
        val files = WriterFiles()
        val first = file()
        val other = file()
        files.selected = setOf(first)
        files.launch(first) {}
        files.launch(other) { fail("already waiting") }
        assertFalse(files.take(other))
        val reopened = WriterFiles()
        assertFalse(reopened.take(first))
        assertTrue(reopened.selected.isEmpty())
        assertTrue(files.take(first))
        assertFalse(files.take(first))
        assertTrue(files.busy)
        files.finish()
        files.launch(AttachmentSource.Media) { throw SecurityException() }
        assertFalse(files.busy)
        assertFalse(files.take(AttachmentSource.Media))
        assertEquals(R.string.writer_picker_error, files.notice)
    }
}
