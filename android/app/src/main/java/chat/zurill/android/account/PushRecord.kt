package chat.zurill.android.account

import chat.zurill.core.*
import chat.zurill.server.PushPayload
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
                               val alert: AlertRecord? = null, val lastTest: Long = 0, val seen: Set<Long> = emptySet(),
                               val floor: Long = 0) {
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

    // FCM may reorder both messages and removals. Remember individual IDs across
    // dismissals and key rotation, rejecting everything below the bounded window.
    private fun remember(ids: Set<Long>): PushRecord {
        val ordered = (seen + ids).filter { it > floor }.sortedDescending()
        val retained = ordered.take(100).toSet()
        val cutoff = ordered.getOrNull(100) ?: floor
        return if (retained == seen && cutoff == floor) this else copy(seen = retained, floor = cutoff)
    }

    fun clear(removal: AlertRemoval, now: Long): PushRecord {
        if (keys.isEmpty()) return this
        val cleared = alert?.clear(removal, now)
        val next = if (cleared?.notices == alert?.notices) this else copy(alert = cleared)
        return next.remember(removal.ids)
    }

    fun apply(payload: PushPayload, since: Long, now: Long): PushRecord {
        fun timely(time: Long) = time in (now - 86400)..(now + 300) && time > since / 1000
        if (keys.isEmpty()) return this
        return when (payload) {
            is PushPayload.Test -> if (timely(payload.time) && payload.time > lastTest) copy(lastTest = payload.time) else this
            is PushPayload.Remove -> clear(AlertRemoval(payload.ids), now * 1000)
            is PushPayload.Message -> {
                val target = payload.target
                if (!timely(payload.time) || target.message in seen || target.message <= floor) return this
                val current = alert ?: AlertRecord(0, now * 1000, AlertScope(channels = true))
                val active = current.forCheck(since, now * 1000)
                val cursor = AlertCursor(maxOf(current.through, target.message), (active.targets + target).sortedBy { it.message })
                remember(setOf(target.message)).copy(alert = current.refresh(cursor, since, now * 1000, target))
            }
        }
    }

    fun encode(): ByteArray {
        val values = JSONArray()
        for (key in keys) values.put(JSONArray().put(key.id).put(Base64.getEncoder().encodeToString(key.secret)).put(key.created))
        return JSONArray().put(2).put(device).put(values).put(status.name).put(JSONArray(seen)).put(lastTest)
            .put(alert?.encode()?.decodeToString()).put(floor).toString().toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): PushRecord {
            val row = JSONArray(bytes.decodeToString())
            val version = row.getInt(0)
            require(version in 1..2)
            val keys = row.getJSONArray(2)
            val seen = row.getJSONArray(4)
            require(seen.length() <= 100)
            val alert = if (row.isNull(6)) null else AlertRecord.decode(row.getString(6).toByteArray())
            return PushRecord(row.getLong(1), List(keys.length()) { index ->
                val key = keys.getJSONArray(index)
                DeviceKey(key.getLong(0), Base64.getDecoder().decode(key.getString(1)), key.getLong(2))
            }, InstantStatus.valueOf(row.getString(3)), alert, row.getLong(5),
                List(seen.length()) { seen.getLong(it) }.toSet(), if (version == 1) alert?.through ?: 0 else row.getLong(7))
        }
    }
}
