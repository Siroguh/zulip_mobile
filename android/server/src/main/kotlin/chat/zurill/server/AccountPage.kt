package chat.zurill.server

import chat.zurill.core.ChatFailure

/** A public Zulip web flow. No API credentials, login pad or callback. */
class AccountPage private constructor(val origin: String, private val path: String) {
    fun launchUrl() = origin + path

    companion object {
        const val cloud = "https://zulip.com"
        // Zulip confirmation keys are 15 bytes encoded as lowercase base32.
        private val invitationPattern = Regex("""https://([^/?#]+)(/join/[a-z2-7]{24}/|/accounts/do_confirm/[a-z2-7]{24})""")
        private val socialSignup = Regex("""/accounts/register/social/[a-zA-Z0-9_-]+(/[a-zA-Z0-9_-]+)?""")

        fun resemblesInvitation(input: String) = "/join/" in input || "/accounts/do_confirm/" in input

        // Check the raw input first: URL normalization must not hide a different path.
        private fun origin(input: String): String? {
            val host = input.trim().removePrefix("https://").removeSuffix("/")
            if (host.isEmpty() || host.endsWith(':') || host.any { it.isISOControl() || it.isWhitespace() || it in "/\\%?#@" }) return null
            return try { Account.origin("https://$host") } catch (_: ChatFailure) { null }
        }

        fun invitation(link: String): AccountPage? {
            if (link.length > 2048) return null
            val (host, path) = invitationPattern.matchEntire(link.trim())?.destructured ?: return null
            if (host != host.trim()) return null
            return AccountPage(origin(host) ?: return null, path)
        }

        fun join(address: String) = origin(address)?.let { AccountPage(it, "/register/") }
        fun find(address: String) = origin(address)?.let { AccountPage(it, "/accounts/find/") }
        fun create(address: String) = origin(address)?.let { AccountPage(it, "/new/") }
        internal fun reset(origin: String) = AccountPage(origin, "/accounts/password/reset/")

        internal fun signup(origin: String, url: String?): AccountPage? {
            val path = url?.removePrefix(origin) ?: return null
            if (path != "/accounts/login/start/sso/" && !socialSignup.matches(path)) return null
            return AccountPage(origin, path)
        }
    }
}
