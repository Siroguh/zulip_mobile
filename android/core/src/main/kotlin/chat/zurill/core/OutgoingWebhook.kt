package chat.zurill.core

import java.net.URI

enum class WebhookFormat { Zulip, Slack }

data class WebhookConfig(val url: String, val format: WebhookFormat) {
    val valid get() = runCatching {
        val uri = URI(url.trim())
        uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535)
    }.getOrDefault(false)
    val normalized get() = copy(url = url.trim())
    override fun toString() = "WebhookConfig(format=$format)"
}

class WebhookService(val config: WebhookConfig, val token: String) {
    override fun toString() = "WebhookService([redacted])"
}

data class WebhookEditor(val service: WebhookService, val input: WebhookConfig = service.config, val conflict: Boolean = false) {
    val change get() = BotEdit.Webhook(service.config, input.normalized)
    fun refresh(latest: WebhookService): WebhookEditor = when {
        latest.config == service.config -> copy(service = latest)
        input.normalized == service.config || input.normalized == latest.config -> WebhookEditor(latest)
        else -> WebhookEditor(latest, input, conflict = true)
    }
}
