package chat.zurill.core

enum class Announcement(val level: Int) { Channels(241), Users(241), Updates(242) }

data class NoticeChannel(val channel: Channel, val webPublic: Boolean = false)

/** A missing key is unsupported; an explicit null means announcements are off.
 * Only the open settings screen holds the organization's private channel names. */
data class AutomatedNotices(
    val destinations: Map<Announcement, Long?>,
    val events: Boolean?,
    val channels: List<NoticeChannel>? = null,
) {
    companion object { const val EVENTS_LEVEL = 434 }

    fun current(kind: Announcement) = channels?.find { it.channel.id == destinations[kind] }

    internal fun supported(level: Int): AutomatedNotices? {
        val available = destinations.filter { (kind, id) -> level >= kind.level && (id == null || id > 0) }
        val flag = events.takeIf { level >= EVENTS_LEVEL }
        return if (available.isEmpty() && flag == null) null else AutomatedNotices(available, flag)
    }

    internal fun accepts(kind: Announcement, next: NoticeChannel?) = channels != null && kind in destinations &&
        destinations[kind] != next?.channel?.id && (next == null || next in channels)
}
