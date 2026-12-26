package chat.zurill.core

import java.net.URI
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Preserve every configured entry for administration, including unsupported templates. */
data class Playground(val id: Long, val name: String, val language: String, val template: String) {
    private val parsed by lazy {
        if (template.length > LinkTemplate.MAX_URL) null else LinkTemplate.parse(template)?.takeIf {
            it.names == setOf("code") && !it.usesPrefixes
        }
    }

    // Code must never supply any part of the authority. Check the actual expansion again before launch.
    val origin: String? by lazy {
        val sample = parsed?.expand(mapOf("code" to "sample")) ?: return@lazy null
        val origin = sample.httpsOrigin() ?: return@lazy null
        origin.takeIf { template.startsWith(it) && template.getOrNull(it.length) in listOf('/', '?', '#', '{') }
    }

    fun url(block: Block.Code): String? {
        if (block.language != language || block.text.isBlank() || origin == null) return null
        return parsed?.expand(mapOf("code" to block.text))?.takeIf { it.httpsOrigin() == origin }
    }
}

internal fun String.httpsOrigin(): String? {
    val uri = runCatching { URI(this) }.getOrNull() ?: return null
    val authority = uri.rawAuthority ?: return null
    if (!uri.scheme.equals("https", true) || uri.host == null || uri.rawUserInfo != null || authority.endsWith(':') ||
        '%' in authority || uri.port != -1 && uri.port !in 1..65535) return null
    return "${uri.scheme}://$authority"
}

/** A review is bound to the exact selected integration, not just its name or ID. */
class Playgrounds internal constructor() {
    private val current = MutableStateFlow(emptyList<Playground>())
    val items = current.asStateFlow()

    internal fun apply(changes: Set<Change>) {
        val snapshot = changes.filterIsInstance<Change.Playgrounds>().singleOrNull()
        if (snapshot != null || Change.Registered in changes || Change.Disconnected in changes)
            current.value = snapshot?.items.orEmpty()
    }

    fun url(reviewed: Playground, block: Block.Code): String? = reviewed.takeIf { it in current.value }?.url(block)
}
