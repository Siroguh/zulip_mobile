package chat.zurill.server

import chat.zurill.core.*
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

private val mediaRef = Regex("media:[0-9a-f]{64}")
private val blobID = Regex("blob_[0-9a-f]{12}[0-9A-Za-z]{14}")
private val generators = setOf("generate_image", "generate_video", "experimental_image_generate", "experimental_video_generate")

// Include namespaced readers. In particular, execute flattens nested read results into its own file content.
private val privateTool = Regex("(?:^|[^a-z])(?:read|execute|shell|webfetch|websearch|fetch|browser|resource|subagent|skill)(?:[^a-z]|$)",
    RegexOption.IGNORE_CASE)

private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()

private val segment = Regex("[\\p{L}\\p{M}\\p{N}()_ .-]+")

// Reject ambiguous components before URL encoding. A write input may already be location-relative.
private fun outputPath(root: String, raw: String, allowRelative: Boolean = false): String? {
    if (raw.length > 1024 || (!allowRelative && !raw.startsWith(root))) return null
    val path = raw.removePrefix(root)
    return path.takeIf { it.split('/').all { part ->
        part.length in 1..255 && part.trim() == part && !part.startsWith('.') && !part.endsWith('.') &&
            segment.matches(part) && part.toByteArray().size <= 255
    } }
}

private fun fileMime(path: String) = when (val ext = path.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "svg" -> "image/svg+xml"
    "png", "gif", "webp", "avif", "heic", "heif", "bmp", "tiff" -> "image/$ext"
    "mp4", "webm" -> "video/$ext"
    "mov" -> "video/quicktime"
    "txt" -> "text/plain"
    "md" -> "text/markdown"
    "csv" -> "text/csv"
    "pdf", "zip", "json" -> "application/$ext"
    else -> "application/octet-stream"
}

private val imageNotice = Regex("""Image request finished\. Saved (?:image|([1-9]\d*) images): (.+) \([^()\r\n]+\)\.""")
private val partialNotice = Regex("""Saved ([1-9]\d*) of [1-9]\d* images: (.+) \([^()\r\n]+\); stopped at .+\.""")
private val videoNotice = Regex("""Video request finished\. Saved (?:video|([1-9]\d*) videos): (.+)\.""")

// V2's generator reports the actual extension in the first line. Never scan prose, warnings or failed paths.
private fun noticePaths(root: String, text: String, metadata: JsonObject): List<String> {
    require(text.length <= 16384)
    val image = metadata.string("source")!!.contains("image")
    val kind = if (image) "image" else "video"
    val body = if (text.startsWith("<background-result ")) {
        val job = requireNotNull(metadata.string("jobID"))
        require(job.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        require(text.startsWith("<background-result kind=\"$kind\" id=\"$job\" state=\"completed\">\n") &&
            text.endsWith("\n</background-result>"))
        text.substringAfter('\n').removeSuffix("\n</background-result>")
    } else text
    val lines = body.lines()
    val line = lines.first()
    require(lines.drop(1).all { image && (it.startsWith("Note: ") || it.startsWith("Use the read tool on ")) })
    val match = requireNotNull(if (image) imageNotice.matchEntire(line) ?: partialNotice.matchEntire(line)
        else videoNotice.matchEntire(line))
    val count = match.groups[1]?.value?.toInt() ?: 1
    val paths = match.groupValues[2].split(", ")
    require(count == paths.size)
    return paths.mapIndexed { index, raw ->
        val path = requireNotNull(outputPath(root, raw))
        require(fileMime(path).startsWith("$kind/"))
        if ("path" in metadata) {
            val target = requireNotNull(metadata.string("path"))
            val suffix = if (index == 0) "" else "-$index"
            val stem = if (image) target else target.substringBeforeLast('.')
            require(raw.substringBeforeLast('.') == stem + suffix)
            if (!image) require(raw.substringAfterLast('.') == target.substringAfterLast('.'))
        }
        path
    }
}

private fun String.namesFile(path: String): Boolean {
    val name = Regex.escape(path)
    return Regex("(?:^|[\\s`'\"(\\[<])$name(?=$|[\\s`'\")\\]>!,;:]|\\.(?:\\s|$))").containsMatchIn(this)
}

/** One matched turn only. Keep bounded file references across history pages; fetch nothing before success. */
internal class OpenCodeFiles(private val session: String, inputs: List<WritingFile>, workspace: WriterWorkspace) {
    private val root = workspace.directory + "/"
    private val inputHashes by lazy { inputs.map { it.bytes().sha256() }.toSet() }
    private val generatedMessages = mutableMapOf<String, List<String>>()
    private val written = mutableSetOf<String>()
    private class Attachment(val uri: String?, val mime: String, val name: String?, val size: Int?, val path: String? = null)
    private val attachments = mutableListOf<Attachment>()
    private var inlineBytes = 0
    private var omitted = false
    private var originalLocation = true

    fun locationChanged() {
        originalLocation = false
    }

    fun collect(content: JsonArray) {
        for (part in content) {
            if (part !is JsonObject || part.string("type") != "tool") continue
            val name = (part["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (name.isBlank() || privateTool.containsMatchIn(name)) continue
            val state = part["state"] as? JsonObject ?: continue
            if (state.string("status") != "completed") continue
            if (name == "write") {
                val input = state["input"] as? JsonObject ?: continue
                val field = listOfNotNull(input["path"], input["filePath"], input["file_path"]).distinct().singleOrNull()
                val path = (field as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { outputPath(root, it, allowRelative = true) }
                if (path == null || written.size >= 32) omitted = true else written.add(path)
            }
            for (item in state["content"] as? JsonArray ?: continue) {
                val file = item as? JsonObject ?: continue
                if (file.string("type") == "file") add(file, file.string("uri"))
            }
        }
    }

    // Only the generator's own completed synthetic notice can authorize generated paths.
    fun generated(message: JsonObject) {
        val metadata = message["metadata"] as? JsonObject ?: return
        if (metadata.string("source") !in generators || metadata.string("state") != "completed") return
        val id = message.string("id")
        if (id == null || id.length > 255 || !id.startsWith("msg_") || generatedMessages.size >= WRITING_FILE_LIMIT)
            omitted = true
        else optional {
            check(id !in generatedMessages)
            val paths = noticePaths(root, message.getValue("text").jsonPrimitive.content, metadata)
            if (paths.size > WRITING_FILE_LIMIT) omitted = true
            generatedMessages[id] = paths.take(WRITING_FILE_LIMIT)
        }
    }

    private fun add(file: JsonObject, uri: String?) {
        val mime = file.string("mime")
        val name = file.string("name")
        val size = (file["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (attachments.size >= WRITING_FILE_LIMIT || uri == null || mime == null || mime.length > 255 ||
            ("bytes" in file && (size == null || size !in 0..WRITING_BYTE_LIMIT)) ||
            (name != null && !safeOfflineName(name))) {
            omitted = true
            return
        }
        when {
            uri.startsWith("data:$mime;base64,", ignoreCase = true) -> {
                val length = uri.length - uri.indexOf(',') - 1
                val decoded = length / 4 * 3 - when {
                    uri.endsWith("==") -> 2
                    uri.endsWith('=') -> 1
                    else -> 0
                }
                if (length % 4 != 0 || decoded !in 0..WRITING_BYTE_LIMIT - inlineBytes) {
                    omitted = true
                    return
                }
                inlineBytes += decoded
            }
            mediaRef.matches(uri) -> if (uri.substringAfter(':') in inputHashes) return
            uri.length <= 64 && uri.startsWith("blob:") && blobID.matches(uri.substringAfter(':')) -> Unit
            else -> {
                omitted = true
                return
            }
        }
        attachments += Attachment(uri, mime, name, size)
    }

    private fun addPath(path: String, size: Int? = null) {
        val name = path.substringAfterLast('/')
        if (attachments.any { it.path == path || (it.uri != null && it.name == name) }) return
        if (attachments.size >= WRITING_FILE_LIMIT) omitted = true
        else attachments += Attachment(null, fileMime(path), name, size, path)
    }

    private suspend fun generatedAssets(metadata: suspend (String) -> JsonObject) {
        if (generatedMessages.isEmpty()) return
        val page = try { metadata("session/$session/asset?source=generated") } catch (e: OpenCodeHttpError) {
            if (e.code != 503 && e.code != 404) throw e
            null // Experimental session_asset disabled or unavailable on this version.
        }
        val assets = page?.getValue("data")?.jsonArray.orEmpty()
        val more = (page?.get("cursor") as? JsonObject)?.string("next") != null
        for ((id, paths) in generatedMessages) for ((index, path) in paths.withIndex()) optional {
            if (assets.isEmpty() && !more) {
                addPath(path)
                return@optional
            }
            val asset = assets.single { it.jsonObject.string("id") == "$id:generated:$index" }.jsonObject
            check(asset.string("sessionID") == session && asset.string("messageID") == id && asset.string("source") == "generated")
            check(asset.string("mime") == fileMime(path))
            if ("name" in asset) check(asset.string("name") == path.substringAfterLast('/'))
            if ("environmentID" in asset) check(asset.string("environmentID") == "local")
            if ("path" in asset) check(asset.string("path") == root + path)
            val localKey = "file:local:$root$path"
            if (asset.string("key")?.startsWith("file:") == true) check(asset.string("key") == localKey)
            if ("blobID" in asset) add(asset, asset.string("blobID")?.let { "blob:$it" })
            else {
                check(asset.string("path") == root + path && asset.string("key") == localKey)
                val size = asset["bytes"]?.jsonPrimitive?.int
                check(size == null || size in 0..WRITING_BYTE_LIMIT)
                addPath(path, size)
            }
        }
    }

    private fun writtenFiles(text: String) {
        val generated = generatedMessages.values.flatten().toSet()
        for (path in written) {
            if (path in generated) continue // A rejected generated blob must never fall back to a write.
            val name = path.substringAfterLast('/')
            if (text.namesFile(root + path) || text.namesFile(path) ||
                (written.count { it.substringAfterLast('/') == name } == 1 && text.namesFile(name))) addPath(path)
        }
    }

    suspend fun answer(text: String, metadata: suspend (String) -> JsonObject,
                       download: suspend (String, Int) -> ByteArray, readFile: suspend (String, Int) -> ByteArray): WritingAnswer {
        if (originalLocation) {
            optional { generatedAssets(metadata) }
            writtenFiles(text)
        } else if (generatedMessages.isNotEmpty() || written.isNotEmpty()) omitted = true
        val files = mutableListOf<WritingFile>()
        var remaining = WRITING_BYTE_LIMIT
        for (attachment in attachments) optional {
            val limit = attachment.size ?: remaining
            check(limit <= remaining)
            val uri = attachment.uri
            check(originalLocation || uri?.startsWith("data:", ignoreCase = true) == true)
            val mime = attachment.mime
            var name = attachment.name
            val bytes = when {
                uri == null -> readFile(checkNotNull(attachment.path), limit)
                uri.startsWith("media:") -> {
                    val hash = uri.substringAfter(':')
                    download("media/$hash", limit).also { check(it.sha256() == hash) }
                }
                uri.startsWith("blob:") -> {
                    val id = uri.substringAfter(':')
                    val info = metadata("blob/$id").getValue("data").jsonObject
                    check(info.string("id") == id && info.string("sessionID") == session && info.string("mime") == mime)
                    val size = info.getValue("bytes").jsonPrimitive
                    check(!size.isString && size.int in 0..remaining && (attachment.size == null || attachment.size == size.int))
                    if (name == null) name = info.string("name")
                    download("blob/$id/content", size.int).also { check(it.size == size.int) }
                }
                else -> Base64.decode(uri, startIndex = uri.indexOf(',') + 1)
            }
            check(bytes.size <= remaining && (attachment.size == null || attachment.size == bytes.size))
            if (inputHashes.isNotEmpty() && bytes.sha256() in inputHashes) return@optional
            files += WritingFile(name ?: defaultName(files.size + 1, mime), mime, bytes)
            remaining -= bytes.size
        }
        if (text.isBlank() && files.isEmpty()) throw GenerationFailed()
        return WritingAnswer(text, files, omitted)
    }

    private inline fun optional(read: () -> Unit) {
        try { read() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { omitted = true }
    }

    private fun defaultName(number: Int, mime: String): String {
        val extension = when (mime.lowercase()) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/svg+xml" -> "svg"
            "video/mp4" -> "mp4"
            "text/plain" -> "txt"
            "text/markdown" -> "md"
            "application/pdf" -> "pdf"
            "application/zip" -> "zip"
            else -> "bin"
        }
        return "attachment-$number.$extension"
    }
}
