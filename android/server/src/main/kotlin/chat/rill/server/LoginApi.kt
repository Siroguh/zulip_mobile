package chat.rill.server

import chat.rill.core.ChatFailure
import chat.rill.core.Problem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

class LoginServer internal constructor(
    val origin: String,
    val name: String?,
    val password: Boolean,
    val requiresEmail: Boolean,
    val providers: List<LoginProvider> = emptyList(),
) {
    companion object {
        fun manual(address: String) = LoginServer(Account.origin(address), null, password = false, requiresEmail = true)
    }
}

@Serializable
private class ServerSettings(
    @SerialName("zulip_version") val version: String,
    @SerialName("is_incompatible") val incompatible: Boolean = false,
    @SerialName("realm_name") val name: String? = null,
    @SerialName("realm_url") val url: String? = null,
    @SerialName("realm_uri") val uri: String? = null,
    @SerialName("email_auth_enabled") val email: Boolean = false,
    @SerialName("require_email_format_usernames") val requiresEmail: Boolean? = null,
    @SerialName("authentication_methods") val methods: Map<String, Boolean> = emptyMap(),
    @SerialName("external_authentication_methods") val providers: List<ExternalMethod> = emptyList(),
)

@Serializable private class ExternalMethod(
    val name: String = "",
    @SerialName("display_name") val label: String = "",
    @SerialName("login_url") val login: String? = null,
)

@Serializable
private class LoginResponse(val email: String, @SerialName("api_key") val key: String)

internal suspend fun Api.loginServer(origin: String): LoginServer {
    val settings = get<ServerSettings>("server_settings")
    if (settings.incompatible || settings.version.isBlank()) throw ChatFailure(Problem.Server)
    if (settings.name.isNullOrBlank() && settings.url.isNullOrBlank() && settings.uri.isNullOrBlank()) {
        throw ChatFailure(Problem.Address)
    }
    val ldap = settings.methods["ldap"] == true
    val password = settings.methods["password"] ?: (settings.email || settings.methods["email"] == true || ldap)
    // The advertised canonical URL is metadata, never a new destination for credentials.
    val base = origin.toHttpUrl()
    val providers = settings.providers.mapNotNull { method ->
        val path = method.login?.takeIf { it.isNotBlank() && '\\' !in it && it.none(Char::isISOControl) } ?: return@mapNotNull null
        val url = base.resolve(path) ?: return@mapNotNull null
        if (!url.isHttps || url.host != base.host || url.port != base.port || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || "mobile_flow_otp" in url.queryParameterNames || url.encodedPath == "/" ||
            method.name.isBlank() || method.label.isBlank() || method.label.any(Char::isISOControl)) return@mapNotNull null
        LoginProvider(method.name, method.label, url)
    }.distinctBy { it.name }
    return LoginServer(origin, settings.name, password, settings.requiresEmail ?: !ldap, providers)
}

internal suspend fun Api.fetchKey(origin: String, username: String, password: String): Account {
    val response = form<LoginResponse>("POST", "fetch_api_key", mapOf("username" to username, "password" to password))
    return Account.create(origin, response.email, response.key)
}
