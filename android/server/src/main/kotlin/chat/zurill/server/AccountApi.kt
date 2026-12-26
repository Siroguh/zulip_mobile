package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal class StorageResponse(val result: String, val storage: Map<String, String>)

internal class AccountApi(private val api: Api, private val bot: Boolean) : AccountClient {
    override suspend fun myAccount() = api.get<ProfileUser>("users/me").profile(emptyList(), emptyMap())

    override suspend fun botStorage(): Map<String, String> {
        if (!bot) throw ChatFailure(Problem.Forbidden)
        val response = api.get<StorageResponse>("bot_storage")
        if (response.result != "success") throw ChatFailure(Problem.Server)
        return response.storage
    }

    override suspend fun writeBotEntry(key: String, value: String?) = withContext(Dispatchers.IO) {
        if (!bot || '\u0000' in key || value?.contains('\u0000') == true) throw ChatFailure(Problem.Forbidden)
        if (value == null) {
            // Omitting keys would delete the bot's entire store, even for an empty-string key.
            val keys = buildJsonArray { add(key) }
            api.form<JsonObject>("DELETE", "bot_storage", mapOf("keys" to keys.toString())).requireApplied()
        } else {
            val entry = buildJsonObject { put(key, value) }
            api.form<JsonObject>("PUT", "bot_storage", mapOf("storage" to entry.toString())).requireApplied()
        }
    }

    override suspend fun changeName(name: String): Profile {
        api.patchSettings(mapOf("full_name" to name))
        return myAccount()
    }

    override suspend fun requestEmail(email: String) = api.patchSettings(mapOf("email" to email))

    override suspend fun changePassword(current: String, replacement: String) =
        api.patchSettings(mapOf("old_password" to current, "new_password" to replacement))

    override suspend fun unlockPersonalKey(username: String?, password: String?): PersonalKey {
        val current = api.account ?: throw ChatFailure(Problem.Credentials)
        if (username != null || password != null) {
            if (username.isNullOrBlank() || password.isNullOrEmpty()) throw ChatFailure(Problem.Credentials)
            val anonymous = Api(api.http, api.origin, null)
            val server = anonymous.loginServer(api.origin)
            if (!server.password || server.requiresEmail && '@' !in username) throw ChatFailure(Problem.Credentials)
            val verified = anonymous.fetchKey(current.origin, username, password)
            if (!verified.email.equals(current.email, true) || verified.key != current.key || api.account !== current)
                throw ChatFailure(Problem.Credentials)
        }
        return PersonalKey(current.key)
    }

    override suspend fun regeneratePersonalKey(reviewed: PersonalKey): PersonalKey {
        val account = api.account?.takeIf { it.key == reviewed.value } ?: throw ChatFailure(Problem.Credentials)
        val key = PersonalKey(api.post("users/me/api_key/regenerate", emptyMap()).apiKey())
        if (key.value == reviewed.value) throw ChatFailure(Problem.Server)
        api.replaceKey(account, key)
        return key
    }

    override suspend fun deactivateSelf() {
        val response = api.form<JsonObject>("DELETE", "users/me", emptyMap())
        if (response.string("result") != "success") throw ChatFailure(Problem.Server)
    }
}
