package chat.rill.android.account

import chat.rill.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Local format, encrypted together with destination metadata before it reaches DataStore. */
internal object DraftRecords {
    fun encode(drafts: List<LocalDraft>): ByteArray {
        val rows = JSONArray()
        for (draft in drafts) {
            val row = JSONObject().put("text", draft.text)
            when (val chat = draft.chat) {
                is Conversation.Thread -> row.put("channel", chat.channel.id).put("name", chat.channel.name)
                    .put("private", chat.channel.private).put("topic", chat.topic)
                is Conversation.Direct -> row.put("people", JSONArray().apply {
                    chat.people.forEach { put(JSONArray().put(it.id).put(it.name)) }
                })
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

    fun decode(bytes: ByteArray, me: Person): List<LocalDraft> {
        val rows = JSONArray(String(bytes, Charsets.UTF_8))
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val chat = if (row.has("channel")) {
                val channel = Channel(row.getLong("channel"), row.getString("name"), row.getBoolean("private"))
                Conversation.Thread(channel, row.getString("topic"))
            } else {
                val people = row.getJSONArray("people")
                Conversation.Direct.of(List(people.length()) {
                    val person = people.getJSONArray(it)
                    Person(person.getLong(0), person.getString(1))
                }, me)
            }
            val retry = if (row.has("request")) SendAttempt(UUID.fromString(row.getString("request")),
                if (row.has("request_topic")) row.getString("request_topic") else null,
                row.optLong("started", 0), row.optBoolean("uncertain", true),
                if (row.has("queue")) row.getString("queue") else null) else null
            val failure = Problem.entries.find { it.name == row.optString("failure") }
            val parked = if (row.has("parked")) UUID.fromString(row.getString("parked")) else null
            val move = row.optJSONObject("moved")?.let { TopicMove(chat.key, it.getLong("channel"), it.getString("topic"),
                it.getLong("anchor"), MoveRange.valueOf(it.getString("range"))) }
            val schedule = if (parked != null && row.has("schedule")) row.getLong("schedule") else null
            LocalDraft(chat, row.getString("text"), retry, failure, parked = parked, redirect = move, unconfirmedSchedule = schedule)
        }
    }
}
