package chat.zurill.core

import java.net.URI

/** Zulip's Camo signature is checked by the server. Keep the exact supplied path, never
 * construct a proxy URL or use its decoded payload as a download destination. */
class LinkedMedia private constructor(val organization: String, val path: String, val href: String,
                                      val host: String, val kind: Kind) {
    enum class Kind { Image, VideoThumbnail, VideoFrame }

    companion object {
        const val BYTE_LIMIT = 8 * 1024 * 1024
        private val proxy = Regex("""/external_content/[a-f0-9]{40}/([a-f0-9]+)""")

        fun from(image: InlineImage, organization: String): LinkedMedia? {
            if (image.pending) return null
            return parse(image.src, image.original, organization, if (image.videoFrame) Kind.VideoFrame else Kind.Image)
        }

        fun from(card: Block.LinkPreview, organization: String): LinkedMedia? {
            if (!card.video) return null
            return parse(card.thumbnail, card.href, organization, Kind.VideoThumbnail)
        }

        private fun parse(src: String, href: String, organization: String, kind: Kind): LinkedMedia? {
            if (organization.isBlank() || src.length !in 1..4608) return null
            val path = src.removePrefix("https://$organization")
            val encoded = proxy.matchEntire(path)?.groupValues?.get(1) ?: return null
            if (encoded.length > 4096 || encoded.length % 2 != 0) return null
            val host = webHost(href) ?: return null
            if (kind == Kind.VideoThumbnail) {
                // YouTube and oEmbed thumbnails normally come from a different host than the player.
                val target = runCatching { encoded.hexToByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                    ?: return null
                if (webHost(target) == null) return null
            } else if (encoded != href.encodeToByteArray().toHexString()) return null
            return LinkedMedia(organization, path, href, host, kind)
        }

        private fun webHost(value: String): String? {
            if (value.length !in 1..2048) return null
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (uri.host == null || uri.scheme !in setOf("http", "https") || uri.rawUserInfo != null ||
                uri.rawAuthority.endsWith(':') || '%' in uri.rawAuthority || uri.port != -1 && uri.port !in 1..65535 ||
                uri.path.any { it == '\\' || it.isISOControl() }) return null
            return uri.host
        }
    }
}

/** A snippet or a draft without a destination still needs the account's preview policy. */
fun Workspace.canPreviewUploads(chat: Conversation?): Boolean {
    if (!mutesLoaded || !previews.images) return false
    return when (chat) {
        null -> true
        is Conversation.Direct -> chat.people.none { it.id in mutedUsers }
        is Conversation.Thread -> chat.visibility(policies, subscriptions) != TopicVisibility.Muted
    }
}

/** Revealing a muted author's text doesn't opt into media. */
fun Workspace.canPreviewLinkedMedia(message: Message) = message.id > 0 && !message.collapsed && !message.previewsHidden &&
    message.widget == null && message.sender.id !in mutedUsers && canPreviewUploads(message.conversation)

/** Forward and report dialogs keep snapshots. An edit, move or change of visibility
 * must not keep an old file loading after it leaves the transcript. */
fun Workspace.canPreviewReview(message: Message): Boolean {
    val latest = transcriptMessage(message.id) ?: return false
    return canPreviewLinkedMedia(message) && canPreviewLinkedMedia(latest) && latest.sender.id == message.sender.id &&
        latest.html == message.html && latest.match?.content == message.match?.content && latest.conversation.key == message.conversation.key
}
