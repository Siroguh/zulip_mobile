package chat.zurill.core

/** Preserve the loaded search window. Zulip decides membership and supplies the
 * highlights; a null result asks the caller to reconcile the whole window. */
internal suspend fun Workspace.updatedSearch(client: ChatClient, updates: List<MessageUpdate>): List<Message>? {
    val results = screen as? Screen.Results ?: return null
    val query = results.query
    if (results.inbox || query.followsMessage || loading || problem != null) return null
    val feed = Feed.Results(query)
    if (feed.needsDestination(updates)) return null
    val checked = mutableSetOf<Long>()
    val arrivals = mutableMapOf<Long, Message>()
    val movedAt = mutableMapOf<Long, Int>()
    fun include(id: Long) = (!more || id >= (messages.firstOrNull()?.id ?: Long.MAX_VALUE)) &&
        (!newer || id <= (messages.lastOrNull()?.id ?: 0L))
    fun uses(operator: String, operand: String) = query.terms.any { it.operator == operator && it.operand == operand }
    for ((index, update) in updates.withIndex()) {
        when (update) {
            is MessageUpdate.Delete -> {
                checked.removeAll(update.ids)
                update.ids.forEach(arrivals::remove)
                update.ids.forEach(movedAt::remove)
            }
            is MessageUpdate.Edit -> {
                val move = update.move
                if (move == null) {
                    if (include(update.id)) checked.add(update.id)
                } else for (id in move.ids) if (include(id)) {
                    checked.add(id)
                    movedAt[id] = index
                    move.rows[id]?.let { arrivals[id] = it }
                }
            }
            is MessageUpdate.New -> if (include(update.message.id)) {
                checked.add(update.message.id)
                arrivals[update.message.id] = update.message
            }
            is MessageUpdate.React -> if (uses("has", "reaction") && include(update.id)) checked.add(update.id)
            is MessageUpdate.Flags -> {
                val affectsMembership = when (update.flag) {
                    MessageUpdate.Flag.Read -> uses("is", "unread")
                    MessageUpdate.Flag.Starred -> uses("is", "starred")
                    else -> false
                }
                if (affectsMembership) {
                    if (update.all || update.ids.size > historyPageSize) return null
                    update.ids.filterTo(checked, ::include)
                }
            }
        }
        if (checked.size > historyPageSize) return null
    }
    val rows = messages.updated(feed, updates, tail = false)
    if (checked.isEmpty()) return rows.takeUnless { it.isEmpty() && (more || newer) }
    if (checked.any { it <= 0 }) return null
    val matches = client.searchMatches(feed, checked) ?: return null
    if (!checked.containsAll(matches.keys)) return null
    val missing = matches.keys.filterTo(mutableSetOf()) { it !in arrivals && rows.messageById(it) == null }
    if (missing.isNotEmpty()) {
        if (!client.supportsMessageIds) return null
        for (row in client.messagesById(missing.toSet())) {
            if (!missing.remove(row.id)) return null
            arrivals[row.id] = row
        }
        if (missing.isNotEmpty()) return null
    }
    val highlighted = query.terms.any { it.operator == "search" }
    fun Message.highlight(match: SearchMatch) = if (highlighted && this.match != match) copy(match = match) else this
    val added = arrivals.values.filter { it.id in matches && rows.messageById(it.id) == null }.sortedBy { it.id }.map { row ->
        // A hydrated row is already at its last destination. Replaying a previous
        // hop against it would reject the row as belonging to another topic.
        var next = row
        for (index in (movedAt[row.id] ?: 0) until updates.size) {
            val update = updates[index]
            next = if (update is MessageUpdate.Edit) update.applyTo(next) ?: return null else next.apply(update)
        }
        next.highlight(matches.getValue(row.id))
    }
    val retained = rows.mapNotNull { row ->
        if (row.id !in checked) row else matches[row.id]?.let { row.highlight(it) }
    }
    val next = when {
        added.isEmpty() -> retained
        retained.isEmpty() || added.first().id > retained.last().id -> retained + added
        else -> (retained + added).sortedBy { it.id }
    }
    // Keep a pagination anchor even if the last visible match disappeared.
    if (next.isEmpty() && (more || newer)) return null
    return next
}
