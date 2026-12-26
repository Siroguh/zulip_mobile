package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class DemoGifs(private val files: MutableMap<String, Upload>) : GifSource {
    override val provider = object : GifCatalog { override val label = "Demo" }
    private val items = listOf("Hello", "Celebrate", "Love", "Rocket", "Applause", "Cat", "Great", "Party").map { title ->
        val name = "${title.lowercase()}.gif"
        val url = "/user_uploads/1/demo/gifs/$name"
        files[url] = Upload(name, "image/gif", null) { requireNotNull(javaClass.getResourceAsStream("/demo/$name")) }
        GifItem(title, url, url)
    }

    override suspend fun search(query: String, language: String, cursor: String?): GifPage {
        val matches = items.filter { it.title.contains(query, true) }.drop(cursor?.toIntOrNull() ?: 0)
        return GifPage(matches.take(6), "6".takeIf { matches.size > 6 })
    }

    override suspend fun preview(item: GifItem): ByteArray = withContext(Dispatchers.IO) {
        if (item !in items) throw ChatFailure(Problem.Forbidden)
        files.getValue(item.preview).open().use { it.readBytes() }
    }
}
