package chat.zurill.android.account

import chat.zurill.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Local format, encrypted together with destination metadata before it reaches DataStore. */
internal object DraftRecords {
    fun destination(chat: Conversation) = when (chat) {
        is Conversation.Thread -> JSONObject().put("channel", chat.channel.id).put("name", chat.channel.name)
            .put("private", chat.channel.private).put("topic", chat.topic)
        is Conversation.Direct -> JSONObject().put("people", JSONArray().apply {
            chat.people.forEach { put(JSONArray().put(it.id).put(it.name)) }
        })
    }

    fun destination(row: JSONObject, me: Person): Conversation {
        if (row.has("channel")) {
            val channel = Channel(row.getLong("channel"), row.getString("name"), row.getBoolean("private"))
            return Conversation.Thread(channel, row.getString("topic"))
        }
        val people = row.getJSONArray("people")
        val recipients = List(people.length()) {
            val person = people.getJSONArray(it)
            Person(person.getLong(0), person.getString(1))
        }
        // Offline startup has the verified user ID but may not have a fresh profile.
        val self = if (me.name.isEmpty()) recipients.firstOrNull { it.id == me.id } ?: me else me
        return Conversation.Direct.of(recipients, self)
    }

    fun encode(drafts: List<LocalDraft>): ByteArray {
        val rows = JSONArray()
        for (draft in drafts) {
            val row = destination(draft.chat).put("text", draft.text)
            if (draft.offline) row.put("offline", true)
            draft.sync?.let { link ->
                row.put("sync", JSONObject().put("token", link.token.toString())
                    .put("base", link.base?.record()).put("pending", link.pending?.record()))
            }
            draft.parked?.let { row.put("parked", it.toString()) }
            draft.unconfirmedSchedule?.let { row.put("schedule", it) }
            draft.redirect?.let { row.put("moved", JSONObject().put("channel", it.channel).put("topic", it.topic)
                .put("anchor", it.anchor).put("range", it.range.name)) }
            draft.retry?.let { row.put("request", it.id.toString()).put("request_topic", it.topic)
                .put("queue", it.queue).put("started", it.started).put("uncertain", draft.sending || it.uncertain) }
            // After a process death there is no request to await and no proof of delivery.
            (if (draft.sending) Problem.Send else draft.problem)?.let { row.put("failure", it.name) }
            rows.put(row)
        }
        return rows.toString().toByteArray()
    }

    private fun DraftVersion.record() = JSONObject().put("id", id).put("text", text).put("timestamp", timestamp).put("topic", topic)

    private fun JSONObject.version() = DraftVersion(if (has("id")) getLong("id") else null,
        getString("text"), getLong("timestamp"), opt("topic") as? String)

    fun decode(bytes: ByteArray, me: Person): List<LocalDraft> {
        val rows = JSONArray(String(bytes, Charsets.UTF_8))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val chat = destination(row, me)
            val retry = if (row.has("request")) SendAttempt(UUID.fromString(row.getString("request")),
                if (row.has("request_topic")) row.getString("request_topic") else null,
                row.optLong("started", 0), row.optBoolean("uncertain", true),
                if (row.has("queue")) row.getString("queue") else null) else null
            val failure = Problem.entries.find { it.name == row.optString("failure") }
            val parked = if (row.has("parked")) UUID.fromString(row.getString("parked")) else null
            val move = row.optJSONObject("moved")?.let { TopicMove(chat.key, it.getLong("channel"), it.getString("topic"),
                it.getLong("anchor"), MoveRange.valueOf(it.getString("range"))) }
            val schedule = if (parked != null && row.has("schedule")) row.getLong("schedule") else null
            val sync = row.optJSONObject("sync")?.let {
                DraftLink(UUID.fromString(it.getString("token")), it.optJSONObject("base")?.version(), it.optJSONObject("pending")?.version())
            }
            LocalDraft(chat, row.getString("text"), retry, failure, parked = parked, redirect = move,
                unconfirmedSchedule = schedule, offline = row.optBoolean("offline"), sync = sync)
        }
    }
}
