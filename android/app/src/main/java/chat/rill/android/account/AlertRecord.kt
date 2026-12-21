package chat.rill.android.account

import chat.rill.core.AlertCursor
import chat.rill.core.AlertScope
import chat.rill.core.AlertSettings
import chat.rill.core.AlertTarget
import org.json.JSONArray
import java.util.UUID

internal data class AlertRecord(val cursor: AlertCursor, val checked: Long, val token: UUID = UUID.randomUUID(),
                                val scope: AlertScope = AlertScope()) {
    fun settings() = AlertSettings(checked, scope)
    fun consumed() = copy(cursor = cursor.copy(target = null), token = UUID.randomUUID())

    fun encode(): ByteArray {
        val data = JSONArray().put(3).put(cursor.through).put(checked).put(token.toString()).put(scope.channels).put(scope.words)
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
            require(version in 1..3)
            val scope = AlertScope(channels = version >= 2 && data.getBoolean(4), words = version >= 3 && data.getBoolean(5))
            val index = when (version) { 1 -> 4; 2 -> 5; else -> 6 }
            val target = if (data.length() <= index) null else {
                val people = data.optJSONArray(index + if (version == 1) 1 else 2)?.let { ids -> List(ids.length()) { ids.getLong(it) }.toSet() }
                AlertTarget(data.getLong(index), people, channel = version >= 2 && data.getBoolean(index + 1))
            }
            require(target?.channel != true || scope.includesChannels && target.participants == null)
            return AlertRecord(AlertCursor(data.getLong(1), target), data.getLong(2), UUID.fromString(data.getString(3)), scope)
        }
    }
}
