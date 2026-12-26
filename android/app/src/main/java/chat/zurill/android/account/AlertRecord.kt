package chat.zurill.android.account

import chat.zurill.core.*
import org.json.JSONArray
import java.util.UUID

/** Tags are visible to Android. Keep the one-shot capability independent of both tags. */
internal data class AlertNotice(val target: AlertTarget, val posted: Long, val group: UUID?,
                                val token: UUID = UUID.randomUUID(), val tag: UUID? = UUID.randomUUID(),
                                val summaryToken: UUID? = group?.let { UUID.randomUUID() }) {
    fun remaining(now: Long) = if (now < posted) 0L else 86_400_000L - (now - posted)
    fun childTag(slot: UUID) = if (tag == null) slot.toString() else "$slot:$tag"
    fun groupTag(slot: UUID) = group?.let { "$slot:$it" }
    val actionable get() = group != null && tag != null && (target.participants != null || target.topic != null)
}

internal data class AlertRecord(val through: Long, val checked: Long, val scope: AlertScope = AlertScope(),
                                val resumedAt: Long = 0, val notices: List<AlertNotice> = emptyList(),
                                val revision: UUID = UUID.randomUUID()) {
    init {
        require(notices.size <= LIMIT && notices.distinctBy { it.target.message }.size == notices.size)
        require(notices.all { it.target.message <= through && (!it.target.channel || scope.includesChannels) })
    }

    fun settings() = AlertSettings(checked, scope)

    fun live(since: Long, now: Long) = if (resumedAt != since) emptyList() else notices.filter { it.remaining(now) > 0 }

    fun forCheck(since: Long, now: Long) = AlertCursor(through, live(since, now).map { it.target })

    // Summary and legacy tokens are for navigation only. Never fall back to a sibling.
    fun action(token: UUID, since: Long, now: Long) = live(since, now).singleOrNull { it.actionable && it.token == token }

    fun consume(token: UUID, since: Long, now: Long, dismissGroup: Boolean = false): Pair<AlertTarget, AlertRecord>? {
        val active = live(since, now)
        // A later delivery can have an older ID. The summary may outlive its newest
        // message, but an expired individual tap must never open a different one.
        val summary = notices.singleOrNull { it.summaryToken == token }
        val notice = if (summary != null) {
            if (!dismissGroup && notices.last { it.group == summary.group } != summary) return null
            active.lastOrNull { it.group == summary.group && it.target.message <= summary.target.message }
        } else if (!dismissGroup) active.singleOrNull { it.token == token } else null
        if (notice == null) return null
        val remaining = active.filterNot {
            it == notice || dismissGroup && it.group == notice.group && it.target.message <= notice.target.message
        }
        return notice.target to copy(notices = remaining)
    }

    /** A check never renews an old timeout or recreates a tap that has been consumed.
     * Leave room under Android's per-app notification limit for summaries and tests. */
    fun refresh(cursor: AlertCursor, since: Long, now: Long, incoming: AlertTarget? = null): AlertRecord {
        val previous = live(since, now).associateBy { it.target.message }
        val groups = mutableMapOf<String, UUID>()
        for (notice in previous.values) notice.group?.let { groups[notice.target.conversation] = it }
        val next = cursor.targets.takeLast(LIMIT).mapNotNull { target ->
            val saved = previous[target.message]
            if (saved != null) saved.copy(target = target)
            else if (target.message <= through && target != incoming) null
            else AlertNotice(target, now, groups.getOrPut(target.conversation) { UUID.randomUUID() })
        }
        return copy(through = cursor.through, checked = now, resumedAt = since, notices = next)
    }

    fun clear(removal: AlertRemoval, now: Long): AlertRecord {
        val remaining = notices.filter { it.remaining(now) > 0 && !removal.matches(it.target) }
        // A request already in flight may have observed an unread message we haven't posted yet.
        val invalidate = removal.all || removal.topic != null || removal.through != null || removal.ids.any { it > through }
        return if (!invalidate && remaining == notices) this else copy(notices = remaining, revision = UUID.randomUUID())
    }

    fun encode(): ByteArray {
        val rows = JSONArray()
        for (notice in notices) {
            val target = notice.target
            rows.put(JSONArray().put(target.message).put(target.channel).put(target.participants?.let { JSONArray(it) })
                .put(target.topic).put(notice.posted).put(notice.token.toString()).put(notice.tag?.toString())
                .put(notice.group?.toString()).put(notice.summaryToken?.toString()))
        }
        return JSONArray().put(5).put(through).put(checked).put(revision.toString()).put(scope.channels).put(scope.words)
            .put(resumedAt).put(rows).toString().toByteArray()
    }

    companion object {
        const val LIMIT = 20

        fun decode(bytes: ByteArray): AlertRecord {
            val data = JSONArray(String(bytes, Charsets.UTF_8))
            val version = data.getInt(0)
            require(version in 1..5)
            val scope = AlertScope(channels = version >= 2 && data.getBoolean(4), words = version >= 3 && data.getBoolean(5))
            val resumedAt = if (version >= 4) data.getLong(6) else 0L
            val checked = data.getLong(2)
            val revision = UUID.fromString(data.getString(3))
            fun JSONArray.people(index: Int) = optJSONArray(index)?.let { ids -> List(ids.length()) { ids.getLong(it) }.toSet() }
            fun JSONArray.uuid(index: Int) = if (isNull(index)) null else UUID.fromString(getString(index))
            val notices = if (version == 5) {
                val rows = data.getJSONArray(7)
                require(rows.length() <= LIMIT)
                List(rows.length()) { index ->
                    val row = rows.getJSONArray(index)
                    val target = AlertTarget(row.getLong(0), row.people(2), row.getBoolean(1), row.opt(3) as? String)
                    AlertNotice(target, row.getLong(4), row.uuid(7), UUID.fromString(row.getString(5)), row.uuid(6), row.uuid(8))
                }
            } else {
                // Versions 1–4 used the slot alone as the Android tag. Keep the original
                // tap valid until opened, cleared or expired; never repost it on upgrade.
                val index = version + 3
                if (data.length() <= index) emptyList() else {
                    val people = data.people(index + if (version == 1) 1 else 2)
                    val target = AlertTarget(data.getLong(index), people, channel = version >= 2 && data.getBoolean(index + 1))
                    listOf(AlertNotice(target, checked, null, revision, null))
                }
            }
            return AlertRecord(data.getLong(1), checked, scope, resumedAt, notices, revision)
        }
    }
}
