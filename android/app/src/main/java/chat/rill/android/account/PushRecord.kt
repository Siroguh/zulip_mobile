package chat.rill.android.account

import chat.rill.core.*
import chat.rill.server.PushPayload
import org.json.JSONArray
import java.security.SecureRandom
import java.util.Base64

internal const val MONTH = 30 * 86400L

internal class DeviceKey(val id: Long, val secret: ByteArray, val created: Long) {
    init { require(id in 0..0xffffffffL && secret.size == 32 && created > 0) }

    companion object {
        private val random = SecureRandom()
        fun fresh(now: Long, previous: DeviceKey?): DeviceKey {
            var id: Long
            do { id = random.nextInt().toLong() and 0xffffffffL } while (id == previous?.id)
            return DeviceKey(id, ByteArray(32).also(random::nextBytes), now)
        }
    }
}

/** Push keys never leave this account slot except on registration with its own Zulip server. */
internal data class PushRecord(val device: Long, val keys: List<DeviceKey>, val status: InstantStatus,
                               val alert: AlertRecord? = null, val lastTest: Long = 0, val removed: Set<Long> = emptySet()) {
    init {
        require(device > 0 && keys.size <= 2 && keys.isEmpty() == (status == InstantStatus.Removing))
        require(keys.distinctBy { it.id }.size == keys.size && (keys.isNotEmpty() || alert == null))
    }

    val settings get() = InstantAlerts(device, status, lastTest.takeIf { it > 0 })
    fun removing() = PushRecord(device, emptyList(), InstantStatus.Removing)

    fun rotate(now: Long): PushRecord {
        val latest = keys.first()
        return if (now - latest.created >= MONTH) copy(keys = listOf(DeviceKey.fresh(now, latest), latest),
            status = InstantStatus.Unconfirmed) else this
    }

    fun apply(payload: PushPayload, since: Long, now: Long): PushRecord {
        fun timely(time: Long) = time in (now - 86400)..(now + 300) && time > since / 1000
        if (keys.isEmpty()) return this
        return when (payload) {
            is PushPayload.Test -> if (timely(payload.time) && payload.time > lastTest) copy(lastTest = payload.time) else this
            is PushPayload.Remove -> {
                // FCM does not guarantee delivery order. A removal may beat the message.
                val cleared = if (alert?.cursor?.target?.message in payload.ids) alert?.consumed() else alert
                val ahead = (removed + payload.ids).filter { it > (alert?.cursor?.through ?: 0) }.sortedDescending().take(100).toSet()
                if (cleared === alert && ahead == removed) this else copy(alert = cleared, removed = ahead)
            }
            is PushPayload.Message -> {
                val target = payload.target
                if (!timely(payload.time) || target.message in removed || target.message <= (alert?.cursor?.through ?: 0)) this
                else copy(alert = AlertRecord(AlertCursor(target.message, target), now * 1000,
                    scope = AlertScope(channels = true), resumedAt = since), removed = removed.filterTo(mutableSetOf()) { it > target.message })
            }
        }
    }

    fun encode(): ByteArray {
        val values = JSONArray()
        for (key in keys) values.put(JSONArray().put(key.id).put(Base64.getEncoder().encodeToString(key.secret)).put(key.created))
        return JSONArray().put(1).put(device).put(values).put(status.name).put(JSONArray(removed)).put(lastTest)
            .put(alert?.encode()?.decodeToString()).toString().toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): PushRecord {
            val row = JSONArray(bytes.decodeToString())
            require(row.getInt(0) == 1)
            val keys = row.getJSONArray(2)
            val removed = row.getJSONArray(4)
            require(removed.length() <= 100)
            return PushRecord(row.getLong(1), List(keys.length()) { index ->
                val key = keys.getJSONArray(index)
                DeviceKey(key.getLong(0), Base64.getDecoder().decode(key.getString(1)), key.getLong(2))
            }, InstantStatus.valueOf(row.getString(3)),
                if (row.isNull(6)) null else AlertRecord.decode(row.getString(6).toByteArray()), row.getLong(5),
                List(removed.length()) { removed.getLong(it) }.toSet())
        }
    }
}
