package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

internal val callEvents = listOf("has_zoom_token", "has_webex_token", "has_google_meet_token")

internal class CallSettings(private val level: Int, var provider: Int?, var custom: String?,
                            private val default: String?, zoom: Boolean, webex: Boolean, google: Boolean) {
    private val tokens = mutableMapOf("has_zoom_token" to zoom, "has_webex_token" to webex, "has_google_meet_token" to google)

    fun token(event: JsonObject) {
        val type = event.string("type") ?: return
        if (type in tokens) tokens[type] = (event["value"] as? JsonPrimitive)?.booleanOrNull ?: return
    }

    private fun oauth(provider: CallProvider, path: String) = CallOptions(provider, voice = provider == CallProvider.Zoom,
        authorization = "/calls/$path/register", connected = tokens["has_${path}_token"] == true)

    fun options(): CallOptions? = when (provider) {
        1 -> (custom ?: default)?.let(::callUrl)?.let { CallOptions(CallProvider.Jitsi, voice = true, jitsi = it.toString()) }
        3 -> oauth(CallProvider.Zoom, "zoom")
        4 -> CallOptions(CallProvider.BigBlueButton, voice = level >= 337)
        5 -> CallOptions(CallProvider.ZoomServer, voice = true).takeIf { level >= 353 }
        6 -> CallOptions(CallProvider.Constructor).takeIf { level >= 460 }
        7 -> CallOptions(CallProvider.Nextcloud).takeIf { level >= 465 }
        8 -> oauth(CallProvider.Webex, "webex").takeIf { level >= 493 }
        9 -> oauth(CallProvider.GoogleMeet, "google_meet").takeIf { level >= 514 }
        else -> null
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
