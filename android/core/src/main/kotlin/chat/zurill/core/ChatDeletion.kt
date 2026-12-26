package chat.zurill.core

/** A confirmation authorizes one destination on one visit, including when a list is the source. */
data class ChatDeletion(val chat: Conversation, val anchor: Long, val visit: Long, val version: Long)

internal fun TopicDeletion.forVisit(visit: Long) = ChatDeletion(thread, anchor, visit, version)

// Direct conversations can be reconstructed from the unread index with new object identities.
private fun Conversation.matchesReview(reviewed: Conversation) = when (this) {
    is Conversation.Direct -> reviewed is Conversation.Direct && people == reviewed.people
    is Conversation.Thread -> this == reviewed
}

internal fun ChatDeletion.visible(state: Workspace, me: Person, directs: DirectConversations,
                                  preferences: PreferenceState, folders: FolderState): Boolean {
    if (anchor <= 0 || state.visit != visit || state.permissionVersion != version || chat.key in state.topicMoves) return false
    when (chat) {
        is Conversation.Thread -> if (chat.channel.id <= 0 || state.topicRules.canonical(chat.topic) != chat.topic ||
            state.subscriptions[chat.channel.id]?.let { it.channel != chat.channel } == true) return false
        is Conversation.Direct -> if (!state.mutesLoaded || state.messageRules.level < 155 ||
            chat.people.any { it.id <= 0 || it.id in state.mutedUsers }) return false
    }
    return when (val screen = state.screen) {
        is Screen.Thread -> screen.chat.matchesReview(chat) && state.messages.lastOrNull()?.let {
            it.id == anchor && it.conversation.key == chat.key
        } == true
        is Screen.Topics -> chat is Conversation.Thread && screen.channel == chat.channel && state.topics.any {
            it.lastMessageId == anchor && it.name == chat.topic && state.topicFilter.matches(it,
                state.policies[chat.key] ?: TopicVisibility.Default, state.topicRules.emptyLabel.orEmpty())
        }
        is Screen.Home -> {
            if (screen.tab == Tab.Channels || screen.tab == Tab.Direct && chat !is Conversation.Direct) return false
            val browser = directs.state.value
            if (screen.tab == Tab.Direct && browser != null && chat is Conversation.Direct) {
                val index = directs.index.value
                return index.latest(chat, me.id) == anchor && index.resolve(me, browser.names, state.mutedUsers).any { it.matchesReview(chat) }
            }
            val latest = state.messages.lastOrNull { it.conversation.key == chat.key } ?: return false
            if (latest.id != anchor || !latest.conversation.matchesReview(chat)) return false
            val filter = if (screen.tab == Tab.Recent) state.recentFilter else RecentFilter(query = state.directFilter)
            if (!filter.active && filter.query.isBlank()) chat.visibility(state.policies, state.subscriptions) != TopicVisibility.Muted
            else ConversationSummaries(state, me.id, state.topicRules.emptyLabel.orEmpty()).search(filter).rows.any { it.latest.id == anchor }
        }
        is Screen.Results -> {
            if (!screen.inbox) return false
            val filter = state.inboxFilter
            val row = state.inbox(me, filter.topics == RecentTopics.All)?.conversations?.get(chat.key)
                ?: state.inboxPage().find { it.chat.key == chat.key } ?: return false
            if (!row.chat.matchesReview(chat) || row.last != anchor) return false
            if (chat is Conversation.Thread && filter.query.isBlank()) {
                if (chat.channel.id in filter.foldedChannels) return false
                val folder = state.subscriptions[chat.channel.id]?.folder
                if (folder in filter.foldedFolders && preferences.enabled(Preference.InboxFolders) == true &&
                    folders.active.any { it.id == folder }) return false
            }
            !InboxSummaries(state, listOf(row), preferences, state.topicRules.emptyLabel.orEmpty()).sections(filter).empty
        }
        else -> false
    }
}
