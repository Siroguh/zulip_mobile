package chat.rill.server

import chat.rill.core.ChatFailure
import chat.rill.core.Problem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Verify the asserted user ID with users/me before saving either credential. */
class LoginAccount internal constructor(val account: Account, val userId: Long)

class LoginServer internal constructor(
    val origin: String,
    val name: String?,
    val password: Boolean,
    val requiresEmail: Boolean,
    val providers: List<LoginProvider> = emptyList(),
    val registration: AccountPage? = null,
    val resetPassword: AccountPage? = null,
    val jwtEndpoint: Boolean = false,
) {
    // Zulip does not advertise per-realm JWT configuration. Only check the compact
    // format locally; the organization validates the signature and claims.
    fun acceptsJwt(token: String) = jwtEndpoint && compactJwt.matches(token)

    companion object {
        private val compactJwt = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
        fun manual(address: String) = LoginServer(Account.origin(address), null, password = false, requiresEmail = true)
    }
}

@Serializable
private class ServerSettings(
    @SerialName("zulip_version") val version: String,
    @SerialName("zulip_feature_level") val level: Int = 0,
    @SerialName("is_incompatible") val incompatible: Boolean = false,
    @SerialName("realm_name") val name: String? = null,
    @SerialName("realm_url") val url: String? = null,
    @SerialName("realm_uri") val uri: String? = null,
    @SerialName("email_auth_enabled") val email: Boolean? = null,
    @SerialName("require_email_format_usernames") val requiresEmail: Boolean? = null,
    @SerialName("authentication_methods") val methods: Map<String, Boolean> = emptyMap(),
    @SerialName("external_authentication_methods") val providers: List<ExternalMethod> = emptyList(),
)

@Serializable private class ExternalMethod(
    val name: String = "",
    @SerialName("display_name") val label: String = "",
    @SerialName("login_url") val login: String? = null,
    @SerialName("signup_url") val signup: String? = null,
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
    val localPassword = settings.email ?: (settings.methods["email"] == true)
    val password = settings.methods["password"] ?: (localPassword || ldap)
    // The advertised canonical URL is metadata, never a new destination for credentials.
    val base = origin.toHttpUrl()
    val providers = settings.providers.mapNotNull { method ->
        val path = method.login?.takeIf { it.isNotBlank() && '\\' !in it && it.none(Char::isISOControl) } ?: return@mapNotNull null
        val url = base.resolve(path) ?: return@mapNotNull null
        if (!url.isHttps || url.host != base.host || url.port != base.port || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || "mobile_flow_otp" in url.queryParameterNames || url.encodedPath == "/" ||
            method.name.isBlank() || method.label.isBlank() || method.label.any(Char::isISOControl)) return@mapNotNull null
        LoginProvider(method.name, method.label, url, AccountPage.signup(origin, method.signup))
    }.distinctBy { it.name }
    return LoginServer(origin, settings.name, password, settings.requiresEmail ?: !ldap, providers,
        registration = AccountPage.join(origin), resetPassword = if (password && localPassword) AccountPage.reset(origin) else null,
        jwtEndpoint = settings.level >= 160)
}

internal suspend fun Api.exchangeJwt(token: String): LoginAccount {
    val response = post("jwt/fetch_api_key", mapOf("token" to token, "include_profile" to "true"))
    response.requireApplied()
    fun field(key: String) = (response[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.isNotBlank() && it.none { c -> c.isISOControl() || c.isWhitespace() } } ?: throw ChatFailure(Problem.Server)
    val user = response["user"] as? JsonObject ?: throw ChatFailure(Problem.Server)
    val id = (user["user_id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
        ?: throw ChatFailure(Problem.Server)
    return LoginAccount(Account.create(origin, field("email"), field("api_key")), id)
}

internal suspend fun Api.fetchKey(origin: String, username: String, password: String): Account {
    val response = form<LoginResponse>("POST", "fetch_api_key", mapOf("username" to username, "password" to password))
    return Account.create(origin, response.email, response.key)
}
