package chat.zurill.android.account

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.KeyGenerator

class WriterRecordsTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val binding = "writer:slot\nhttps://chat.example.org\n1"
    private val server = WriterConnection("https://writer.example.org", "private-token")
    private val input = WritingFile("private-input.txt", "text/plain", "private-source".repeat(1024).toByteArray())
    private val output = WritingFile("private-output.png", "image/png", byteArrayOf(1, 2, 3))
    private val request = WritingRequest("chat", "title", "  \n", inputs = listOf(input))
    private val complete = WritingRequest(request.destination, request.label, request.instruction, request.id, true, "",
        request.inputs, listOf(output), true)
    private val directory get() = File(folder.root, "writer")
    private fun records(account: String = binding) = WriterRecords(directory, account, key)

    @Test fun `encrypted files are bound to the login and restored separately from the small writer manifest`() = runBlocking {
        var saved: ByteArray? = null
        val writer = records()
        writer.save(server, request) { saved = it }
        val original = directory.listFiles()!!.single()
        assertEquals(input.size + 28L, original.length())
        assertFalse(original.name.contains(input.name))
        assertFalse(String(original.readBytes()).contains("private-source"))
        writer.save(server, request.accepted()) { saved = it }
        assertEquals(original, directory.listFiles()!!.single())
        writer.save(server, complete) { saved = it }
        assertEquals(2, directory.listFiles()!!.size)
        assertTrue(saved!!.size < 1024)
        assertFalse(String(saved!!).contains("private"))
        val other = "writer:slot\nhttps://chat.example.org\n2"
        assertThrows(GeneralSecurityException::class.java) { records(other).restore(saved) }
        // Even a valid manifest under another login cannot authorize this account's blobs.
        val rebound = seal(key, unsealWithKey(key, saved!!, binding.toByteArray()), other.toByteArray())
        assertNull(records(other).restore(rebound).second)
        val restored = records()
        val (connection, review) = restored.restore(saved)
        assertEquals(server.token, connection!!.token)
        assertEquals(request.id, review!!.id)
        assertEquals(request.instruction, review.instruction)
        assertTrue(review.queued && review.omitted)
        assertEquals("", review.result)
        assertEquals(input.name, review.inputs.single().name)
        assertEquals(output.mime, review.outputs.single().mime)
        assertArrayEquals(input.bytes(), review.inputs.single().bytes())
        assertArrayEquals(output.bytes(), review.outputs.single().bytes())
        restored.save(connection, null) { saved = it }
        assertFalse(directory.exists())
        assertNull(records().restore(saved).second)
    }

    @Test fun `failed save leaves the full previous request and damaged files never resume as a partial prompt`() = runBlocking {
        var saved: ByteArray? = null
        val writer = records()
        writer.save(server, request) { saved = it }
        val original = directory.listFiles()!!.single()
        try {
            writer.save(server, complete) { error("disk full") }
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals(original, directory.listFiles()!!.single())
        val orphan = File(directory, UUID.randomUUID().toString()).apply { writeBytes(byteArrayOf(1)) }
        val pending = records().restore(saved).second!!
        assertFalse(orphan.exists())
        assertFalse(pending.queued)
        assertArrayEquals(input.bytes(), pending.inputs.single().bytes())
        original.writeBytes(original.readBytes().also { it[12] = it[12].inc() })
        val (connection, damaged) = records().restore(saved)
        assertNull(damaged)
        assertEquals(server.token, connection!!.token)
    }

    @Test fun `old text only manifests still restore pending instructions`() {
        val id = UUID.randomUUID()
        val text = """{"origin":"https://writer.example.org","token":"test","request":{"id":"$id","destination":"chat","label":"title","instruction":"  text  ","queued":true}}"""
        val pending = records().restore(seal(key, text.toByteArray(), binding.toByteArray())).second!!
        assertEquals(id, pending.id)
        assertEquals("  text  ", pending.instruction)
        assertTrue(pending.queued && pending.inputs.isEmpty() && pending.outputs.isEmpty() && !pending.omitted)
        assertNull(pending.result)
    }
}
