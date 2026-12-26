package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun Api.gifSource(level: Int, rating: GifRating?, tenor: String?, klipy: String?, giphy: String?): GifSource? {
    if (level < 55 || rating == null || rating == GifRating.Disabled) return null
    val (provider, key) = when {
        level >= 442 && !tenor.isNullOrBlank() -> GifProvider.Tenor to tenor
        level >= 486 && !klipy.isNullOrBlank() -> GifProvider.Klipy to klipy
        !giphy.isNullOrBlank() -> GifProvider.Giphy to giphy
        else -> return null
    }
    return ProviderGifs(publicHttp, provider, key, rating)
}

private class ProviderGifs(private val http: OkHttpClient, override val provider: GifProvider,
                           private val key: String, private val rating: GifRating) : GifSource {
    override suspend fun search(query: String, language: String, cursor: String?): GifPage = withContext(Dispatchers.IO) {
        val giphy = provider == GifProvider.Giphy
        val base = when (provider) {
            GifProvider.Tenor -> "https://tenor.googleapis.com/v2"
            GifProvider.Klipy -> "https://api.klipy.com/v2"
            GifProvider.Giphy -> "https://api.giphy.com/v1/gifs"
        }
        val path = if (query.isNotEmpty()) "search" else if (giphy) "trending" else "featured"
        val url = "$base/$path".toHttpUrl().newBuilder().apply {
            addQueryParameter("limit", "15")
            if (query.isNotEmpty()) addQueryParameter("q", query)
            if (giphy) {
                addQueryParameter("api_key", key)
                addQueryParameter("rating", rating.key)
                addQueryParameter("fields", "images.downsized_medium,images.fixed_height")
                addQueryParameter("offset", cursor ?: "0")
                if (query.isNotEmpty()) addQueryParameter("lang", language)
            } else {
                addQueryParameter("key", key)
                addQueryParameter("locale", language)
                if (provider == GifProvider.Tenor) addQueryParameter("client_key", "ZurillAndroid")
                addQueryParameter("media_filter", "tinygif,mediumgif")
                addQueryParameter("contentfilter", when (rating) {
                    GifRating.G -> "high"
                    GifRating.PG -> "medium"
                    GifRating.PG13 -> "low"
                    GifRating.R -> "off"
                    GifRating.Disabled -> error("Disabled provider")
                })
                if (cursor != null) addQueryParameter("pos", cursor)
            }
        }.build()
        val bytes = http.gifRequest(url, 512 * 1024)
        val payload = try { json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }
            catch (_: IllegalArgumentException) { null } ?: throw ChatFailure(Problem.Server)
        val rows = payload[if (giphy) "data" else "results"] as? JsonArray ?: throw ChatFailure(Problem.Server)
        val items = rows.take(15).mapNotNull { row ->
            val result = row as? JsonObject ?: return@mapNotNull null
            val images = result[if (giphy) "images" else "media_formats"] as? JsonObject ?: return@mapNotNull null
            fun link(type: String) = (images[type] as? JsonObject)?.string("url")?.takeIf { gifProvider(it) == provider }
            val preview = link(if (giphy) "fixed_height" else "tinygif") ?: return@mapNotNull null
            val insert = link(if (giphy) "downsized_medium" else "mediumgif") ?: return@mapNotNull null
            val title = result.string("content_description")?.takeIf { it.isNotBlank() } ?: result.string("title").orEmpty()
            GifItem(title.take(120).trim(), preview, insert)
        }
        if (items.isEmpty() && rows.isNotEmpty()) throw ChatFailure(Problem.Server)
        val next = if (giphy) {
            val pagination = payload["pagination"] as? JsonObject
            val offset = pagination?.number("offset")
            val count = pagination?.number("count")
            val total = pagination?.number("total_count")
            if (offset != null && offset == (cursor?.toLongOrNull() ?: 0L) && count != null && count in 1L..15L &&
                total != null && offset + count < total) (offset + count).toString() else null
        } else payload.string("next")?.takeIf { it.isNotBlank() && it != "0" && it.length <= 512 }
        GifPage(items, next)
    }

    override suspend fun preview(item: GifItem): ByteArray {
        if (gifProvider(item.preview) != provider) throw ChatFailure(Problem.Forbidden)
        return http.gifRequest(item.preview.toHttpUrl(), 2 * 1024 * 1024)
    }
}

// Never use Api.exchange: provider searches and CDN downloads must not receive Zulip credentials.
internal suspend fun OkHttpClient.gifRequest(url: HttpUrl, limit: Int) = publicBytes(Request.Builder().url(url).build(), limit)
