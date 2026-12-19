package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

private val Preference.property get() = when (this) {
    Preference.ChannelFolders -> "web_left_sidebar_show_channel_folders"
    Preference.InboxFolders -> "web_inbox_show_channel_folders"
}

private fun Preference.decode(value: JsonElement?): Setting? = (value as? JsonPrimitive)?.booleanOrNull?.let(Setting::Toggle)

internal fun JsonObject.preferences() = Preference.entries.mapNotNull { key ->
    key.decode(get(key.property))?.let { key to it }
}.toMap()

internal fun List<JsonObject>.preferenceUpdates() = mapNotNull { event ->
    if (event.string("type") != "user_settings" || event.string("op") != "update") return@mapNotNull null
    val property = event.string("property")
    val key = Preference.entries.find { it.property == property } ?: return@mapNotNull null
    key.decode(event["value"])?.let { key to it }
}.toMap()

internal suspend fun Api.setPreference(key: Preference, value: Setting) {
    val encoded = when (value) {
        is Setting.Toggle -> value.enabled.toString()
    }
    val result = form<JsonObject>("PATCH", "settings", mapOf(key.property to encoded))
    if (!result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
}
