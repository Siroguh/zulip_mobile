package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import okhttp3.MultipartBody
import okhttp3.Request

internal fun JsonObject.organizationImages(level: Int): Map<OrganizationImage, ImageSetting> {
    fun stringField(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val plan = (get("realm_plan_type") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val logos = plan in setOf(1, 3, 4, 10) && (get("zulip_plan_is_not_limited") ?: JsonPrimitive(true)) == JsonPrimitive(true)
    val suffix = if (level >= 72) "_mib" else ""
    fun limit(name: String) = (get("max_${name}_file_size$suffix") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
    return buildMap {
        fun read(kind: OrganizationImage, name: String, default: String, max: Int?) {
            if (max == null) return
            val url = when (stringField("realm_${name}_source")) {
                default -> null
                "U" -> stringField("realm_${name}_url")?.takeIf { it.isNotBlank() } ?: return
                else -> return
            }
            put(kind, ImageSetting(max, url))
        }
        read(OrganizationImage.Icon, "icon", "G", limit("icon"))
        if (logos) {
            read(OrganizationImage.LightLogo, "logo", "D", limit("logo"))
            read(OrganizationImage.DarkLogo, "night_logo", "D", limit("logo"))
        }
    }
}

internal suspend fun Api.setOrganizationImage(kind: OrganizationImage, png: ByteArray?) {
    val icon = kind == OrganizationImage.Icon
    val path = if (icon) "realm/icon" else "realm/logo"
    val fields = if (icon) emptyMap() else mapOf("night" to (kind == OrganizationImage.DarkLogo).toString())
    val response = if (png == null) form<JsonObject>("DELETE", path, emptyMap(), query = fields) else {
        require(png.isNotEmpty())
        val file = Upload(if (icon) "icon.png" else "logo.png", "image/png", png.size.toLong()) { png.inputStream() }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((key, value) in fields) body.addFormDataPart(key, value)
        body.addFormDataPart("file", file.name, StreamBody(file))
        execute<JsonObject>(Request.Builder().url(base + path).post(OneShotBody(body.build())))
    }
    response.requireApplied()
}
