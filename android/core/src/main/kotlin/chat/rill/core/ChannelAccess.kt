package chat.rill.core

enum class ChannelAccess { Private, Organization, Web }
enum class TopicPolicy { Inherit, AllowEmpty, RequireName, GeneralOnly }

val ChannelInfo.access get() = when {
    webPublic -> ChannelAccess.Web
    channel.private -> ChannelAccess.Private
    else -> ChannelAccess.Organization
}

fun ChannelInfo.withAccess(value: ChannelAccess) = copy(
    channel = channel.copy(private = value == ChannelAccess.Private),
    webPublic = value == ChannelAccess.Web,
    sharedHistory = value != ChannelAccess.Private,
)

fun ChannelInfo.broadensAccess(before: ChannelInfo) = when {
    access == ChannelAccess.Web && before.access != ChannelAccess.Web -> true
    access == ChannelAccess.Organization && before.access == ChannelAccess.Private -> true
    else -> sharedHistory && !before.sharedHistory
}
