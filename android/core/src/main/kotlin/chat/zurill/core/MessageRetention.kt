package chat.zurill.core

sealed interface MessageRetention {
    data object Inherit : MessageRetention
    data object Forever : MessageRetention
    data class Days(val count: Int) : MessageRetention {
        init { require(count > 0) }
    }
}

data class RetentionPolicy(val organization: MessageRetention, val customizable: Boolean) {
    init { require(organization != MessageRetention.Inherit) }

    fun effective(value: MessageRetention) = if (value == MessageRetention.Inherit) organization else value

    fun shortens(before: MessageRetention, after: MessageRetention): Boolean {
        val next = effective(after) as? MessageRetention.Days ?: return false
        val current = effective(before) as? MessageRetention.Days ?: return true
        return next.count < current.count
    }
}
