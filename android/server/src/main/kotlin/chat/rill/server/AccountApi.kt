package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.JsonObject

internal class AccountApi(private val api: Api) : AccountClient {
    override suspend fun myAccount() = api.get<ProfileUser>("users/me").profile(emptyList(), emptyMap())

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
