package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable internal data class ViewList(@SerialName("navigation_views") val items: List<ViewWire>)
@Serializable internal data class ViewWire(val fragment: String, @SerialName("is_pinned") val pinned: Boolean, val name: String? = null) {
    fun view() = NavigationView(fragment, pinned, name)
}

internal class ViewApi(private val api: Api) : ViewClient {
    override suspend fun views() = api.get<ViewList>("navigation_views").items.map(ViewWire::view)

    // The web fragment is a slash-separated path, with its own escaping inside each component.
    private fun path(fragment: String): String {
        val parts = fragment.split('/')
        if (fragment.isBlank() || parts.any { it == "." || it == ".." }) throw ChatFailure(Problem.Server)
        val url = api.base.toHttpUrl().newBuilder().addPathSegment("navigation_views")
        parts.forEach { url.addPathSegment(it) }
        return url.build().toString().removePrefix(api.base)
    }

    override suspend fun saveView(before: NavigationView?, after: NavigationView) {
        val fields = buildMap {
            if (before == null) put("fragment", after.fragment)
            if (before?.pinned != after.pinned) put("is_pinned", after.pinned.toString())
            val name = after.name
            if (after.builtIn == null && name != null && name != before?.name) put("name", name)
        }
        if (before == null) api.post("navigation_views", fields)
        else api.form<JsonObject>("PATCH", path(before.fragment), fields)
    }

    override suspend fun removeView(fragment: String) {
        api.form<JsonObject>("DELETE", path(fragment), emptyMap())
    }
}

internal class DemoViews(load: (String) -> String) : ViewClient {
    private var items = json.decodeFromString<ViewList>(load("navigation-views.json")).items.map(ViewWire::view)
    override suspend fun views() = items
    override suspend fun saveView(before: NavigationView?, after: NavigationView) {
        if (before == null && items.any { it.fragment == after.fragment }) throw ChatFailure(Problem.Server)
        items = items.filterNot { it.fragment == after.fragment } + after
    }
    override suspend fun removeView(fragment: String) { items = items.filterNot { it.fragment == fragment } }
}
