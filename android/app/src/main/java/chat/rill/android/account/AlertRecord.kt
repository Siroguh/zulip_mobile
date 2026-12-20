package chat.rill.android.account

import chat.rill.core.AlertCursor
import chat.rill.core.AlertTarget
import org.json.JSONArray
import java.util.UUID

internal data class AlertRecord(val cursor: AlertCursor, val checked: Long, val token: UUID = UUID.randomUUID()) {
    fun encode(): ByteArray {
        val data = JSONArray().put(1).put(cursor.through).put(checked).put(token.toString())
        cursor.target?.let { target ->
            data.put(target.message)
            target.participants?.let { data.put(JSONArray(it)) }
        }
        return data.toString().toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): AlertRecord {
            val data = JSONArray(String(bytes, Charsets.UTF_8))
            require(data.getInt(0) == 1)
            val people = data.optJSONArray(5)?.let { ids -> List(ids.length()) { ids.getLong(it) }.toSet() }
            val target = if (data.length() > 4) AlertTarget(data.getLong(4), people) else null
            return AlertRecord(AlertCursor(data.getLong(1), target), data.getLong(2), UUID.fromString(data.getString(3)))
        }
    }
}
