package chat.rill.server

import chat.rill.core.*

internal class AccountApi(private val api: Api) : AccountClient {
    override suspend fun myAccount() = api.get<ProfileUser>("users/me").profile(emptyList(), emptyMap())

    override suspend fun changeName(name: String): Profile {
        api.patchSettings(mapOf("full_name" to name))
        return myAccount()
    }

    override suspend fun requestEmail(email: String) = api.patchSettings(mapOf("email" to email))

    override suspend fun changePassword(current: String, replacement: String) =
        api.patchSettings(mapOf("old_password" to current, "new_password" to replacement))
}
