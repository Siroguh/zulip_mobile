package chat.zurill.core

import java.net.URI

/** Null is the explicit “None” choice. Selecting another service keeps the Jitsi override. */
data class CallPolicy(val provider: CallProvider?, val available: Set<CallProvider?>,
                      val defaultJitsi: String?, val customJitsi: String?, val canCustomize: Boolean = true) {
    val jitsi get() = customJitsi ?: defaultJitsi
    val jitsiUnavailable get() = !canCustomize && defaultJitsi == null

    fun allows(next: CallPolicy): Boolean = next != this && next.provider in available &&
        next == copy(provider = next.provider, customJitsi = next.customJitsi) &&
        (canCustomize || next.customJitsi == null) &&
        (if (next.provider == CallProvider.Jitsi) next.jitsi?.let(::validJitsi) == true else customJitsi == next.customJitsi)

    companion object {
        const val LEVEL = 25 // Zulip 3.0
        const val CUSTOM_JITSI_LEVEL = 212

        fun validJitsi(url: String): Boolean {
            if (url.length !in 1..200 || url.any { it.isWhitespace() || it.isISOControl() }) return false
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            return uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null &&
                uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535) && !uri.rawAuthority.endsWith(':')
        }
    }
}
