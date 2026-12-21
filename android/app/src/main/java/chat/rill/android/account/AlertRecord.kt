package chat.rill.android.account

import chat.rill.core.AlertCursor
import chat.rill.core.AlertSettings
import chat.rill.core.AlertTarget
import org.json.JSONArray
import java.util.UUID

internal data class AlertRecord(val cursor: AlertCursor, val checked: Long, val token: UUID = UUID.randomUUID(),
                                val channels: Boolean = false) {
    fun settings() = AlertSettings(checked, channels)
    fun consumed() = copy(cursor = cursor.copy(target = null), token = UUID.randomUUID())

    fun encode(): ByteArray {
        val data = JSONArray().put(2).put(cursor.through).put(checked).put(token.toString()).put(channels)
        cursor.target?.let { target ->
            data.put(target.message).put(target.channel)
            target.participants?.let { data.put(JSONArray(it)) }
        }
        return data.toString().toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): AlertRecord {
            val data = JSONArray(String(bytes, Charsets.UTF_8))
            val version = data.getInt(0)
            require(version in 1..2)
            val channels = version == 2 && data.getBoolean(4)
            val index = if (version == 1) 4 else 5
            val target = if (data.length() <= index) null else {
                val people = data.optJSONArray(if (version == 1) 5 else 7)?.let { ids -> List(ids.length()) { ids.getLong(it) }.toSet() }
                AlertTarget(data.getLong(index), people, channel = version == 2 && data.getBoolean(6))
            }
            require(target?.channel != true || channels && target.participants == null)
            return AlertRecord(AlertCursor(data.getLong(1), target), data.getLong(2), UUID.fromString(data.getString(3)), channels)
        }
    }
}
