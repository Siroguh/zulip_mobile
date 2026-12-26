package chat.zurill.core

sealed interface StarScope {
    data object Account : StarScope
    data class Topic(val chat: Conversation.Thread) : StarScope

    val feed get() = Feed.Results(Search("is:starred", (this as? Topic)?.chat))
}

data class StarReview(val scope: StarScope, val visit: Long, val total: Int?)

/** Only an exact Starred view or a single topic can start a bulk unstar. */
fun Workspace.starReview(level: Int): StarReview? {
    if (level < 155 || !mutesLoaded || starring || starCount == 0) return null
    val scope = when (val route = screen) {
        is Screen.Thread -> StarScope.Topic(route.chat as? Conversation.Thread ?: return null)
        is Screen.Results -> {
            if (route.inbox || route.query.text.trim() != "is:starred") return null
            when (val chat = route.query.scope) {
                null -> StarScope.Account
                is Conversation.Thread -> StarScope.Topic(chat)
                is Conversation.Direct -> return null
            }
        }
        else -> return null
    }
    if ((scope != StarScope.Account || starCount == null) && !more && !newer && messages.none { it.starred }) return null
    return StarReview(scope, visit, starCount)
}
