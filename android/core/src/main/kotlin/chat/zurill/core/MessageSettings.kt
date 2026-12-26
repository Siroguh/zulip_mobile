package chat.zurill.core

enum class MessageLimit { Edit, Delete, Within, Across }

/** A complete snapshot. A null duration means there is no time limit. */
data class MessageSettings(val editing: Boolean, val history: HistoryAccess, val seconds: Map<MessageLimit, Int?>) {
    fun applying(change: MessageSetting, level: Int): MessageSettings? {
        if (level < 162 || !seconds.keys.containsAll(MessageLimit.entries)) return null
        val next = when (change) {
            is MessageSetting.Editing -> copy(editing = change.enabled)
            is MessageSetting.History -> {
                if (level < 358 && change.access == HistoryAccess.Moves) return null
                copy(history = change.access)
            }
            is MessageSetting.Limit -> {
                if (change.seconds != null && change.seconds <= 0 || !editing && change.field == MessageLimit.Edit) return null
                copy(seconds = seconds + (change.field to change.seconds))
            }
        }
        return next.takeUnless { it == this }
    }
}

sealed interface MessageSetting {
    data class Editing(val enabled: Boolean) : MessageSetting
    data class History(val access: HistoryAccess) : MessageSetting
    data class Limit(val field: MessageLimit, val seconds: Int?) : MessageSetting
}
