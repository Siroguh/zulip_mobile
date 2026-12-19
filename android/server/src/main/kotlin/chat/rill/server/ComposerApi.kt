package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable private data class Rendered(val rendered: String)
@Serializable private data class Uploaded(val url: String? = null, val uri: String? = null, val filename: String? = null)
@Serializable private data class Files(val attachments: List<FileInfo>)
@Serializable private data class FileInfo(
    val id: Long,
    val name: String,
    @SerialName("path_id") val path: String,
    val size: Long,
    @SerialName("create_time") val created: Long,
    @SerialName("message_ids") val uses: List<Long> = emptyList(),
)

internal class StreamBody(private val file: Upload) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = file.mime?.toMediaTypeOrNull()
    override fun contentLength() = file.size ?: -1L
    override fun writeTo(sink: BufferedSink) {
        try {
            file.open().source().use { sink.writeAll(it) }
        } catch (_: SecurityException) {
            throw IOException("Document access expired")
        }
    }
}

internal class ComposerApi(private val api: Api) : ComposerClient {
    override suspend fun render(text: String) = api.form<Rendered>("POST", "messages/render", mapOf("content" to text)).rendered

    override suspend fun upload(file: Upload): Attachment {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("filename", file.name, StreamBody(file)).build()
        val uploadClient = api.http.newBuilder().callTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        val response = api.execute<Uploaded>(Request.Builder().url(api.base + "user_uploads").post(multipart), uploadClient)
        val path = response.url ?: response.uri ?: throw ChatFailure(Problem.Server)
        if (!path.startsWith("/user_uploads/") || path.any { it.isISOControl() }) throw ChatFailure(Problem.Server)
        return Attachment(response.filename ?: file.name, path)
    }

    override suspend fun files() = api.get<Files>("attachments").attachments.map { file ->
        val timestamp = if (file.created >= 100_000_000_000L) file.created / 1000 else file.created
        OwnedFile(file.id, Attachment(file.name, "/user_uploads/${file.path}"), file.size, timestamp, file.uses)
    }

    override suspend fun removeFile(id: Long) {
        api.form<JsonObject>("DELETE", "attachments/$id", emptyMap())
    }
}
