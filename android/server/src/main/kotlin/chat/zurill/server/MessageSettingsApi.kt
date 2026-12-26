package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

private val MessageLimit.property get() = when (this) {
    MessageLimit.Edit -> "message_content_edit_limit_seconds"
    MessageLimit.Delete -> "message_content_delete_limit_seconds"
    MessageLimit.Within -> "move_messages_within_stream_limit_seconds"
    MessageLimit.Across -> "move_messages_between_streams_limit_seconds"
}

internal fun JsonObject.messageSettings(level: Int): MessageSettings? {
    if (level < 162) return null
    val editing = when (this["realm_allow_message_editing"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> return null
    }
    val history = if (level >= 358) when (this["realm_message_edit_history_visibility_policy"]) {
        JsonPrimitive("all") -> HistoryAccess.All
        JsonPrimitive("moves") -> HistoryAccess.Moves
        JsonPrimitive("none") -> HistoryAccess.None
        else -> return null
    } else when (this["realm_allow_edit_history"]) {
        JsonPrimitive(true) -> HistoryAccess.All
        JsonPrimitive(false) -> HistoryAccess.None
        else -> return null
    }
    val seconds = MessageLimit.entries.associateWith { limit ->
        val value = this["realm_${limit.property}"] as? JsonPrimitive ?: return null
        if (value == JsonNull) null else value.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 } ?: return null
    }
    return MessageSettings(editing, history, seconds)
}

internal suspend fun Api.setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int) {
    requireNotNull(before.applying(change, level))
    val setting = when (change) {
        is MessageSetting.Editing -> "allow_message_editing" to change.enabled.toString()
        is MessageSetting.History -> if (level >= 358) "message_edit_history_visibility_policy" to change.access.name.lowercase()
            else "allow_edit_history" to (change.access == HistoryAccess.All).toString()
        is MessageSetting.Limit -> change.field.property to (change.seconds?.toString() ?: "\"unlimited\"")
    }
    updateOrganization(mapOf(setting))
}
