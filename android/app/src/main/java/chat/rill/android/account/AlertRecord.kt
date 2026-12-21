package chat.rill.android.account

import chat.rill.core.AlertCursor
import chat.rill.core.AlertScope
import chat.rill.core.AlertSettings
import chat.rill.core.AlertTarget
import org.json.JSONArray
import java.util.UUID

internal data class AlertRecord(val cursor: AlertCursor, val checked: Long, val token: UUID = UUID.randomUUID(),
                                val scope: AlertScope = AlertScope(), val resumedAt: Long = 0) {
    fun settings() = AlertSettings(checked, scope)
    fun consumed() = copy(cursor = cursor.copy(target = null), token = UUID.randomUUID())

    // The device clock may have moved backwards since the last successful check.
    fun forCheck(since: Long) = if (resumedAt != since) cursor.copy(target = null) else cursor

    fun encode(): ByteArray {
        val data = JSONArray().put(4).put(cursor.through).put(checked).put(token.toString()).put(scope.channels).put(scope.words).put(resumedAt)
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
            require(version in 1..4)
            val scope = AlertScope(channels = version >= 2 && data.getBoolean(4), words = version >= 3 && data.getBoolean(5))
            val resumedAt = if (version >= 4) data.getLong(6) else 0L
            val index = version + 3
            val target = if (data.length() <= index) null else {
                val people = data.optJSONArray(index + if (version == 1) 1 else 2)?.let { ids -> List(ids.length()) { ids.getLong(it) }.toSet() }
                AlertTarget(data.getLong(index), people, channel = version >= 2 && data.getBoolean(index + 1))
            }
            require(target?.channel != true || scope.includesChannels && target.participants == null)
            return AlertRecord(AlertCursor(data.getLong(1), target), data.getLong(2), UUID.fromString(data.getString(3)), scope, resumedAt)
        }
    }
}
