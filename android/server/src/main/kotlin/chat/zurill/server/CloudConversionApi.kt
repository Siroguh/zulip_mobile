package chat.zurill.server

import chat.zurill.core.*
import java.util.UUID
import kotlinx.serialization.json.*

private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.integer() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()

private fun matchesOrigin(level: Int, expected: String, url: JsonElement?, uri: JsonElement?): Boolean {
    fun matches(value: JsonElement?) = value.text()?.removeSuffix("/") == expected
    return matches(if (level >= 257) url else uri) && (url == null || matches(url)) && (uri == null || matches(uri))
}

internal fun cloudExpiry(account: Account?, origin: String, me: Long, started: Long, level: Int, plan: Int,
    timestamp: Double?, deadline: JsonElement?, name: JsonElement?, url: JsonElement?, uri: JsonElement?,
    uuid: JsonElement?, created: JsonElement?): CloudExpiry? {
    if (account == null || account.origin != origin || !TemporaryOrganization.cloudOrigin(origin) || me <= 0 ||
        level < 94 || plan !in setOf(2, 3, 4, 10) || !matchesOrigin(level, origin, url, uri)) return null
    val seconds = deadline.integer()?.takeIf { it in 1..253402300799L } ?: return null
    val server = timestamp?.takeIf { it > 0 && it <= 253402300799.0 } ?: return null
    val organization = name.text()?.takeIf { it.isNotBlank() } ?: return null
    val birth = created.integer()?.takeIf { it in 1 until seconds && it <= server }
    if ((level >= 203 || created != null) && birth == null) return null
    val id = uuid.text()?.let { raw -> runCatching { UUID.fromString(raw) }.getOrNull()?.takeIf { it.toString() == raw } }
    if ((level >= 466 || uuid != null) && id == null) return null
    val realm = TemporaryOrganization(WorkspaceId(origin, me), account.signIn, organization, level, plan, seconds, birth, id)
    return CloudExpiry(realm, started + ((seconds - server) * 1000).toLong())
}

internal class CloudConversionApi(private val api: Api, private val me: Long) : CloudConversionClient {
    private fun authority(org: TemporaryOrganization): Account {
        val current = api.account
        if (current == null || current.signIn != org.signIn || current.origin != api.origin ||
            org.workspace != WorkspaceId(api.origin, me) || org.level < 104 || !TemporaryOrganization.cloudOrigin(api.origin))
            throw ChatFailure(Problem.Credentials)
        return current
    }

    override suspend fun cloudExpiry(): CloudExpiry? {
        val account = api.account ?: return null
        val started = System.nanoTime() / 1_000_000
        val data = api.post("register", mapOf("event_types" to "[]", "fetch_event_types" to "[\"realm\",\"presence\"]",
            "include_subscribers" to "false", "slim_presence" to "true"))
        val queue = data["queue_id"].text()?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
        try {
            data.requireApplied()
            fun number(key: String) = data[key].integer()?.takeIf { it in 1..Int.MAX_VALUE }?.toInt() ?: 0
            val time = (data["server_timestamp"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            return cloudExpiry(account, api.origin, me, started, number("zulip_feature_level"), number("realm_plan_type"), time,
                data["demo_organization_scheduled_deletion_date"], data["realm_name"], data["realm_url"], data["realm_uri"],
                data["realm_uuid"], data["realm_date_created"])
        } finally { api.releaseQueue(queue) }
    }

    override suspend fun cloudOwner(org: TemporaryOrganization): String? {
        authority(org)
        val user = api.get<JsonObject>("users/me")
        user.requireApplied()
        val current = authority(org)
        if (user["user_id"] != JsonPrimitive(me) || user["is_active"] != JsonPrimitive(true) ||
            user["is_bot"] != JsonPrimitive(false) || user["role"] != JsonPrimitive(100) || user["is_owner"] != JsonPrimitive(true) ||
            "is_admin" in user && user["is_admin"] != JsonPrimitive(true) ||
            "is_deleted" in user && user["is_deleted"] != JsonPrimitive(false) ||
            "is_imported_stub" in user && user["is_imported_stub"] != JsonPrimitive(false)) return null
        val email = user["delivery_email"].text() ?: return null
        if (!current.email.equals(user["email"].text(), true) && !current.email.equals(email, true)) return null
        return email.takeIf { it.isEmpty() || validNewEmail(it) }
    }

    override suspend fun subdomainAvailable(org: TemporaryOrganization, label: String): Boolean {
        authority(org)
        if (org.destination(label) == null) return false
        // Zulip's public endpoint returns success even for reserved or taken names.
        val data = Api(api.publicHttp, api.origin, null).get<JsonObject>("realm/subdomain/$label")
        data.requireApplied()
        authority(org)
        return data["msg"] == JsonPrimitive("available")
    }

    override suspend fun makePermanent(org: TemporaryOrganization, label: String) {
        val current = authority(org)
        val destination = org.destination(label) ?: throw ChatFailure(Problem.Address)
        // Bind this one request to the reviewed credentials even if the API key changes while dispatching.
        val data = Api(api.http, api.origin, current).form<JsonObject>("PATCH", "realm", mapOf("string_id" to label))
        data.requireApplied()
        if (!matchesOrigin(org.level, destination, data["realm_url"], data["realm_uri"])) throw ChatFailure(Problem.Server)
    }
}
