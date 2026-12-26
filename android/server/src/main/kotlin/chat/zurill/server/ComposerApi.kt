package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable private data class Rendered(val rendered: String)
@Serializable private data class Uploaded(val url: String? = null, val uri: String? = null, val filename: String? = null)
@Serializable private data class Files(
    val attachments: List<FileInfo>,
    @SerialName("upload_space_used") val organizationBytes: Long? = null,
)
@Serializable private data class FileReference(val id: Long)
@Serializable private data class FileInfo(
    val id: Long,
    val name: String,
    @SerialName("path_id") val path: String,
    val size: Long,
    @SerialName("create_time") val created: Double,
    @SerialName("message_ids") val uses: List<Long>? = null,
    val messages: List<FileReference>? = null,
)

internal class UploadException(val problem: Problem) : IOException()

/** Limit the bytes read from the provider, even if its reported size is missing or stale. */
internal inline fun Upload.stream(limit: Long?, write: (ByteArray, Int) -> Unit): Long {
    val expected = size
    val input = try { open() } catch (_: Exception) { throw UploadException(Problem.UploadAccess) }
    input.use {
        val bytes = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val remaining = limit?.let { it - total } ?: bytes.size.toLong()
            val count = try { input.read(bytes, 0, minOf(bytes.size.toLong(), remaining + 1).toInt()) }
                catch (_: Exception) { throw UploadException(Problem.UploadAccess) }
            if (count < 0) break
            if (count > remaining) throw UploadException(Problem.UploadSize)
            total += count
            if (count == 0 || expected != null && total > expected) throw UploadException(Problem.UploadAccess)
            write(bytes, count)
        }
        if (expected != null && total != expected) throw UploadException(Problem.UploadAccess)
        return total
    }
}

internal class StreamBody(private val file: Upload, private val limit: Long? = null) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = file.mime?.toMediaTypeOrNull()
    override fun contentLength() = file.size ?: -1L
    override fun writeTo(sink: BufferedSink) {
        file.stream(limit) { bytes, count -> sink.write(bytes, 0, count) }
    }
}

internal class ComposerApi(private val api: Api) : ComposerClient {
    override suspend fun render(text: String) = api.form<Rendered>("POST", "messages/render", mapOf("content" to text)).rendered

    override suspend fun renderAt(text: String, destination: Conversation?) = render(text, destination, false)
    override suspend fun renderPreview(text: String, destination: Conversation?) = render(text, destination, true)

    private suspend fun render(text: String, destination: Conversation?, preview: Boolean): String {
        val fields = mutableMapOf("content" to text)
        if (preview && api.featureLevel >= 513) fields["populate_url_embed_data"] = "true"
        codeLanguage(text, destination)?.let { fields["default_code_block_language"] = it }
        return api.form<Rendered>("POST", "messages/render", fields).rendered
    }

    private suspend fun codeLanguage(text: String, destination: Conversation?): String? {
        if (api.featureLevel < 530 || destination !is Conversation.Thread ||
            ("```" !in text && "~~~" !in text && "    " !in text && '\t' !in text)) return null
        val id = destination.channel.id
        val stream = api.get<StreamDetails>("streams/$id").stream
        if (stream.id != id || stream.archived) throw ChatFailure(Problem.MissingChannel)
        // An empty channel setting inherits; sending an empty render parameter would suppress the realm default.
        return stream.codeTag?.takeIf { it.isNotEmpty() }
    }

    override fun resumable(file: Upload): UploadTransfer? =
        if (api.featureLevel >= 296 && (file.size ?: 0) >= 25L * 1024 * 1024) TusUpload(api, file) else null

    override suspend fun upload(file: Upload): Attachment {
        resumable(file)?.let { return it.transfer {} }
        val limit = api.uploadLimitMiB?.let { it * 1024L * 1024 }
        if (limit != null && (limit == 0L || (file.size ?: 0) > limit)) throw ChatFailure(Problem.UploadSize)
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("filename", file.name, StreamBody(file, limit)).build()
        val uploadClient = api.http.newBuilder().callTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        val response = api.execute<Uploaded>(Request.Builder().url(api.base + "user_uploads").post(multipart), uploadClient)
        val path = response.url ?: response.uri ?: throw ChatFailure(Problem.Server)
        val attachment = uploadLink(path, "") ?: throw ChatFailure(Problem.Server)
        return attachment.copy(name = response.filename ?: file.name)
    }

    override suspend fun files(): UploadSnapshot {
        val result = api.get<Files>("attachments")
        val files = result.attachments.map { file ->
            val seconds = if (file.created >= 100_000_000_000L) file.created / 1000 else file.created
            val uses = file.uses ?: file.messages?.map { it.id } ?: throw ChatFailure(Problem.Server)
            val path = uploadLink("/user_uploads/${file.path}", "") ?: throw ChatFailure(Problem.Server)
            if (file.id <= 0 || file.size < 0 || seconds !in 0.0..99_999_999_999.0 || uses.any { it <= 0 })
                throw ChatFailure(Problem.Server)
            OwnedFile(file.id, path.copy(name = file.name), file.size, seconds.toLong(), uses.distinct().sortedDescending())
        }
        if (files.map { it.id }.toSet().size != files.size) throw ChatFailure(Problem.Server)
        return UploadSnapshot(files, result.organizationBytes?.takeIf { it >= 0 })
    }

    override suspend fun removeFile(id: Long) {
        api.form<JsonObject>("DELETE", "attachments/$id", emptyMap())
    }
}
