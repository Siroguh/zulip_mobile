package chat.zurill.android.account

import chat.zurill.core.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import javax.crypto.SecretKey

/** Only the encrypted manifest goes in DataStore. A new blob is unreachable until that write commits. */
internal class WriterRecords(private val directory: File, private val binding: String, private val key: SecretKey) {
    private class Blob(val id: UUID, val file: WritingFile)
    private var blobs = emptyMap<String, Blob>()

    private fun retain() {
        val names = blobs.values.mapTo(mutableSetOf()) { it.id.toString() }
        directory.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
        if (names.isEmpty()) directory.delete()
    }

    fun restore(saved: ByteArray?): Pair<WriterConnection?, WritingRequest?> {
        val record = saved?.let { JSONObject(String(unsealWithKey(key, it, binding.toByteArray()), Charsets.UTF_8)) }
        val connection = record?.let {
            val workspace = (it.opt("username") as? String)?.let { name -> WriterWorkspace.from(name) }
            WriterConnection(it.getString("origin"), it.getString("token"), workspace)
        }
        val loaded = mutableMapOf<String, Blob>()
        val request = record?.optJSONObject("request")?.let { row ->
            val id = UUID.fromString(row.getString("id"))
            fun read(direction: String): List<WritingFile> {
                if (!row.has(direction)) return emptyList() // Text-only records from earlier versions.
                val items = row.getJSONArray(direction)
                require(items.length() <= WRITING_FILE_LIMIT)
                var remaining = WRITING_BYTE_LIMIT
                return List(items.length()) { index ->
                    val item = items.getJSONObject(index)
                    val uuid = UUID.fromString(item.getString("id"))
                    val file = File(directory, uuid.toString())
                    val size = item.getInt("size")
                    require(size in 0..remaining && file.length() == size + 28L)
                    remaining -= size
                    val position = "$id:$direction:$index"
                    val bytes = unsealWithKey(key, file.readBytes(), "$binding\n$position:$uuid".toByteArray())
                    try {
                        require(bytes.size == size)
                        WritingFile(item.getString("name"), item.getString("mime"), bytes).also {
                            loaded[position] = Blob(uuid, it)
                        }
                    } finally { bytes.fill(0) }
                }
            }
            try {
                WritingRequest(row.getString("destination"), row.getString("label"), row.getString("instruction"),
                    id, row.getBoolean("queued"), row.opt("result") as? String, read("inputs"), read("outputs"), row.optBoolean("omitted"))
            } catch (_: Exception) {
                // A missing or unreadable file must never turn a retry into a different prompt.
                // Keep the pairing usable and leave the original record intact until the next save.
                return connection to null
            }
        }
        blobs = loaded
        retain() // Also collect writes interrupted by process death.
        return connection to request
    }

    suspend fun save(server: WriterConnection?, request: WritingRequest?, commit: suspend (ByteArray?) -> Unit) {
        require(server != null || request == null)
        val created = mutableListOf<File>()
        val next = mutableMapOf<String, Blob>()
        suspend fun write(id: UUID, direction: String, files: List<WritingFile>): JSONArray {
            val items = JSONArray()
            for ((index, file) in files.withIndex()) {
                currentCoroutineContext().ensureActive()
                val position = "$id:$direction:$index"
                // Acknowledgement and answer updates reuse the immutable input snapshots.
                val blob = blobs[position]?.takeIf { it.file === file } ?: run {
                    val uuid = UUID.randomUUID()
                    val bytes = file.bytes()
                    val sealed = try { seal(key, bytes, "$binding\n$position:$uuid".toByteArray()) } finally { bytes.fill(0) }
                    directory.mkdirs()
                    val target = File(directory, uuid.toString())
                    check(target.createNewFile())
                    created += target
                    target.outputStream().use { it.write(sealed); it.fd.sync() }
                    Blob(uuid, file)
                }
                next[position] = blob
                items.put(JSONObject().put("id", blob.id.toString()).put("name", file.name).put("mime", file.mime).put("size", file.size))
            }
            return items
        }
        try {
            val value = server?.let {
                val row = JSONObject().put("origin", it.origin).put("token", it.token).put("username", it.workspace?.username)
                if (request != null) row.put("request", JSONObject().put("destination", request.destination)
                    .put("label", request.label).put("instruction", request.instruction).put("id", request.id.toString())
                    .put("queued", request.queued).put("result", request.result).put("omitted", request.omitted)
                    .put("inputs", write(request.id, "inputs", request.inputs)).put("outputs", write(request.id, "outputs", request.outputs)))
                seal(key, row.toString().toByteArray(), binding.toByteArray())
            }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { commit(value) }
        } catch (e: Exception) {
            created.forEach { it.delete() }
            throw e
        }
        blobs = next
        retain()
    }
}
