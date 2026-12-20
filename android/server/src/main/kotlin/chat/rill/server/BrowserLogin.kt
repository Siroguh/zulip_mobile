package chat.rill.server

import chat.rill.core.ChatFailure
import chat.rill.core.Problem
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import okhttp3.HttpUrl

class LoginProvider internal constructor(val name: String, val label: String, internal val url: HttpUrl,
                                         val signup: AccountPage? = null)

class BrowserAccount internal constructor(val account: Account, val userId: Long)

/** One browser round trip. Only the initiating process holds the one-time pad. */
class BrowserLogin(private val server: LoginServer, val provider: LoginProvider, private val started: Long) : AutoCloseable {
    init { require(provider in server.providers) }
    private var pad: ByteArray? = ByteArray(32).also { SecureRandom().nextBytes(it) }

    fun launchUrl(): String = provider.url.newBuilder()
        .addQueryParameter("mobile_flow_otp", checkNotNull(pad).toHexString()).build().toString()

    override fun close() {
        pad?.fill(0)
        pad = null
    }

    /** Consume even a malformed callback. The realm and identity are assertions, not a
     * destination or proof of login. The caller must verify userId with users/me. */
    fun consume(callback: String, now: Long): BrowserAccount = try {
        val secret = requireNotNull(pad)
        require(now >= started && now - started < lifetimeMillis && callback.length <= 8192)
        val uri = URI(callback)
        require(uri.scheme == "zulip" && uri.rawAuthority == "login" && uri.rawPath in listOf("", "/") && uri.rawFragment == null)
        fun decode(s: String) = URLDecoder.decode(s, "UTF-8")
        val fields = mutableMapOf<String, String>()
        for (pair in requireNotNull(uri.rawQuery).split('&')) {
            require('=' in pair && fields.put(decode(pair.substringBefore('=')), decode(pair.substringAfter('='))) == null)
        }
        val realm = fields.getValue("realm")
        require(realm.startsWith("https://") && Account.origin(realm) == server.origin)
        val email = fields.getValue("email")
        require(email.none { it.isISOControl() || it.isWhitespace() })
        val id = fields.getValue("user_id").toLong()
        require(id > 0)
        val encrypted = fields.getValue("otp_encrypted_api_key")
        require(encrypted.length == 64)
        val bytes = encrypted.hexToByteArray()
        // Zulip's mobile OTP flow XORs the 32 ASCII API key bytes with the fresh pad.
        for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor secret[i].toInt()).toByte()
        try {
            require(bytes.all { it.toInt() in 33..126 })
            BrowserAccount(Account.create(server.origin, email, bytes.toString(Charsets.US_ASCII)), id)
        } finally { bytes.fill(0) }
    } catch (_: Exception) {
        throw ChatFailure(Problem.BrowserLogin)
    } finally { close() }

    companion object { const val lifetimeMillis = 10 * 60_000L }
}
