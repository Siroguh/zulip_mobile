package chat.zurill.core

/** Use the same search for preview and execution. Negating followed alone also matches DMs. */
enum class TopicRead(val query: Search) {
    Muted(Search("is:unread is:muted")),
    Unfollowed(Search("is:unread -is:followed -is:dm")),
}

fun Workspace.topicReads(level: Int): List<TopicRead> {
    if (!mutesLoaded || level < 155 || screen.navigationView == null) return emptyList()
    if (screen.navigationView == BuiltInView.Inbox && !inboxFilter.canMarkAll) return emptyList()
    return TopicRead.entries.filter { it.query.issue(level) == null }
}
