package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

/** Saving replaces a whole provider map. Never offer an editor built from a partial map. */
internal fun JsonObject.signInMethods(level: Int): SignInMethods? {
    val rows = this["realm_authentication_methods"] as? JsonObject ?: return null
    if (rows.isEmpty()) return null
    fun flag(value: JsonElement?) = (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    return SignInMethods(rows.mapValues { (key, value) ->
        if (key.isBlank()) return null
        if (level < 241) SignInMethod(flag(value) ?: return null, available = true)
        else {
            val method = value as? JsonObject ?: return null
            val reason = (method["unavailable_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            SignInMethod(flag(method["enabled"]) ?: return null, flag(method["available"]) ?: return null, reason)
        }
    })
}

internal suspend fun Api.setSignInMethods(enabled: Map<String, Boolean>) {
    require(enabled.values.any { it } && enabled.keys.none { it.isBlank() })
    updateOrganization(mapOf("authentication_methods" to json.encodeToString(enabled)))
}
