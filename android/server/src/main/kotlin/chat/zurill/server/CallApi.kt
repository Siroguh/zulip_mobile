package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

internal val callEvents = listOf("has_zoom_token", "has_webex_token", "has_google_meet_token")

private enum class Service(val id: Int, val key: String, val provider: CallProvider?, val level: Int = 1) {
    Disabled(0, "disabled", null), Jitsi(1, "jitsi_meet", CallProvider.Jitsi), Zoom(3, "zoom", CallProvider.Zoom),
    BigBlueButton(4, "big_blue_button", CallProvider.BigBlueButton), ZoomServer(5, "zoom_server_to_server", CallProvider.ZoomServer, 353),
    Constructor(6, "constructor_groups", CallProvider.Constructor, 460), Nextcloud(7, "nextcloud_talk", CallProvider.Nextcloud, 465),
    Webex(8, "webex", CallProvider.Webex, 493), Google(9, "google_meet", CallProvider.GoogleMeet, 514);

    companion object {
        fun find(id: Int?, level: Int) = entries.find { it.id == id && level >= it.level }
    }
}

internal fun JsonObject.callPolicy(level: Int): CallPolicy? {
    if (level < CallPolicy.LEVEL) return null
    fun JsonElement?.number() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    fun JsonElement?.url() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(CallPolicy::validJitsi)
    val selected = Service.find(this["realm_video_chat_provider"].number(), level) ?: return null
    val choices = this["realm_available_video_chat_providers"] as? JsonObject ?: return null
    val available = mutableSetOf<CallProvider?>()
    val seen = mutableSetOf<Int>()
    for ((key, item) in choices) {
        val id = (item as? JsonObject)?.get("id").number() ?: return null
        if (id < 0 || !seen.add(id)) return null
        val service = Service.find(id, level) ?: continue
        if (key != service.key) return null
        available.add(service.provider)
    }
    if (selected.provider !in available || CallProvider.Zoom in available && CallProvider.ZoomServer in available) return null
    if (level < CallPolicy.CUSTOM_JITSI_LEVEL) {
        val legacy = this["jitsi_server_url"] ?: return null
        return CallPolicy(selected.provider, available, if (legacy == JsonNull) null else legacy.url() ?: return null,
            customJitsi = null, canCustomize = false)
    }
    val default = this["server_jitsi_server_url"] ?: return null
    val custom = this["realm_jitsi_server_url"] ?: return null
    return CallPolicy(selected.provider, available, if (default == JsonNull) null else default.url() ?: return null,
        if (custom == JsonNull) null else custom.url() ?: return null)
}

internal fun CallPolicy.fields(next: CallPolicy): Map<String, String> {
    require(allows(next))
    return buildMap {
        if (next.provider != provider) put("video_chat_provider", Service.entries.single { it.provider == next.provider }.id.toString())
        if (next.customJitsi != customJitsi) put("jitsi_server_url", JsonPrimitive(next.customJitsi ?: "default").toString())
    }
}

internal class CallSettings(private val level: Int, var provider: Int?, var custom: String?,
                            private val default: String?, zoom: Boolean, webex: Boolean, google: Boolean) {
    private val tokens = mutableMapOf("has_zoom_token" to zoom, "has_webex_token" to webex, "has_google_meet_token" to google)

    fun token(event: JsonObject) {
        val type = event.string("type") ?: return
        if (type in tokens) tokens[type] = (event["value"] as? JsonPrimitive)?.booleanOrNull ?: return
    }

    private fun oauth(provider: CallProvider, path: String) = CallOptions(provider, voice = provider == CallProvider.Zoom,
        authorization = "/calls/$path/register", connected = tokens["has_${path}_token"] == true)

    fun options(): CallOptions? = when (Service.find(provider, level)) {
        Service.Jitsi -> (custom ?: default)?.let(::callUrl)?.let { CallOptions(CallProvider.Jitsi, voice = true, jitsi = it.toString()) }
        Service.Zoom -> oauth(CallProvider.Zoom, "zoom")
        Service.BigBlueButton -> CallOptions(CallProvider.BigBlueButton, voice = level >= 337)
        Service.ZoomServer -> CallOptions(CallProvider.ZoomServer, voice = true)
        Service.Constructor -> CallOptions(CallProvider.Constructor)
        Service.Nextcloud -> CallOptions(CallProvider.Nextcloud)
        Service.Webex -> oauth(CallProvider.Webex, "webex")
        Service.Google -> oauth(CallProvider.GoogleMeet, "google_meet")
        Service.Disabled, null -> null
    }
}

private fun callUrl(value: String) = value.toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.username.isEmpty() && it.password.isEmpty() && value.none { c -> c == '\\' || c.isISOControl() }
}

internal fun jitsiLink(options: CallOptions, voice: Boolean): String {
    val base = options.jitsi?.let(::callUrl) ?: throw ChatFailure(Problem.Server)
    return base.newBuilder().addPathSegment(UUID.randomUUID().toString())
        .fragment("config.startWithVideoMuted=$voice").build().toString()
}

internal suspend fun Api.createCall(options: CallOptions, name: String, voice: Boolean): String {
    if (!options.connected || (voice && !options.voice) || (options.provider.named && name.isBlank())) {
        throw ChatFailure(Problem.Forbidden)
    }
    val result = when (options.provider) {
        CallProvider.Jitsi -> return jitsiLink(options, voice)
        CallProvider.BigBlueButton -> get<JsonObject>("calls/bigbluebutton/create", buildMap {
            put("meeting_name", name)
            if (options.voice) put("voice_only", voice.toString())
        })
        CallProvider.Nextcloud -> post("calls/nextcloud_talk/create", mapOf("room_name" to name))
        CallProvider.Constructor -> post("calls/constructorgroups/create", emptyMap())
        CallProvider.Zoom, CallProvider.ZoomServer -> post("calls/zoom/create", mapOf("is_video_call" to (!voice).toString()))
        CallProvider.Webex -> post("calls/webex/create", emptyMap())
        CallProvider.GoogleMeet -> post("calls/google_meet/create", emptyMap())
    }
    val url = result.string("url") ?: throw ChatFailure(Problem.Server)
    if (options.provider == CallProvider.BigBlueButton) {
        if (!url.startsWith("/calls/bigbluebutton/join?") || url.any { it.isISOControl() || it == '\\' }) throw ChatFailure(Problem.Server)
        return base.removeSuffix("/api/v1/") + url
    }
    return callUrl(url)?.toString() ?: throw ChatFailure(Problem.Server)
}
