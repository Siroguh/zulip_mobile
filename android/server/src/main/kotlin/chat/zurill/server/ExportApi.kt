package chat.zurill.server

import chat.zurill.core.*
import java.io.OutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable internal class ExportResponse(private val exports: List<Row>) {
    @Serializable class Row(
        val id: Long, @SerialName("acting_user_id") val creator: Long, @SerialName("export_time") val started: Double,
        val pending: Boolean, @SerialName("export_url") val url: String? = null,
        @SerialName("deleted_timestamp") val deleted: Double? = null, @SerialName("failed_timestamp") val failed: Double? = null,
        @SerialName("export_from_prior_server") val prior: Boolean = false, @SerialName("export_type") val type: JsonElement? = null,
    )

    fun snapshot(level: Int): List<OrganizationExport> {
        val seen = mutableSetOf<Long>()
        return exports.map { row ->
            if (row.id <= 0 || !seen.add(row.id) || row.creator <= 0 || row.started.toLong() !in 0..253402300799L)
                throw ChatFailure(Problem.Server)
            val type = when (row.type) {
                JsonPrimitive("public"), JsonPrimitive(1) -> ExportType.Public
                JsonPrimitive("full_with_consent"), JsonPrimitive(2) -> ExportType.Consenting
                JsonPrimitive("full_without_consent") -> ExportType.All
                null -> ExportType.Public.takeIf { level in 1..303 }
                else -> null
            }
            val status = when {
                row.prior -> ExportStatus.PriorServer
                row.deleted != null -> ExportStatus.Deleted
                row.failed != null -> ExportStatus.Failed
                row.pending -> ExportStatus.Pending
                row.url.isNullOrBlank() || type == null -> ExportStatus.Unavailable
                else -> ExportStatus.Ready
            }
            OrganizationExport(row.id, row.creator, row.started.toLong(), type, status,
                (row.deleted ?: row.failed)?.toLong()?.takeIf { it in 0..253402300799L })
        }
    }

    fun download(target: OrganizationExport, level: Int): String {
        if (target.status != ExportStatus.Ready || target !in snapshot(level)) throw ChatFailure(Problem.Forbidden)
        return exports.single { it.id == target.id }.url ?: throw ChatFailure(Problem.Server)
    }
}

internal class ExportApi(private val api: Api) : ExportClient {
    private suspend fun list() = api.get<ExportResponse>("export/realm")
    override suspend fun exports() = list().snapshot(api.featureLevel)

    override suspend fun startExport(type: ExportType): Long? {
        val level = api.featureLevel
        val value = when (type) {
            ExportType.Public -> if (level >= 449) "public" else "1"
            ExportType.Consenting -> if (level >= 449) "full_with_consent" else "2"
            ExportType.All -> "full_without_consent"
        }
        if (level < 304 && type != ExportType.Public || level < 449 && type == ExportType.All)
            throw ChatFailure(Problem.Forbidden)
        val response = api.post("export/realm", if (level < 304) emptyMap() else mapOf("export_type" to value))
        response.requireApplied()
        if (level < 182) return null
        return response.number("id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
    }

    override suspend fun deleteExport(id: Long) {
        require(id > 0)
        api.form<JsonObject>("DELETE", "export/realm/$id", emptyMap()).requireApplied()
    }

    override suspend fun downloadExport(target: OrganizationExport, output: OutputStream, progress: (Long, Long?) -> Unit) {
        // Fetch a fresh URL only for the exact reviewed record. Never authenticate the storage request.
        val url = list().download(target, api.featureLevel).toHttpUrlOrNull() ?: throw ChatFailure(Problem.Server)
        if (url.scheme != api.base.toHttpUrl().scheme || url.username.isNotEmpty() || url.password.isNotEmpty())
            throw ChatFailure(Problem.Server)
        DownloadApi(api).transfer(url, output, progress)
    }
}
