package chat.zurill.android.account

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import chat.zurill.core.ViewPin
import chat.zurill.core.WorkspaceId
import org.json.JSONArray
import java.util.UUID
import javax.crypto.SecretKey

/** One local record for the whole login. Only the random slot is visible to DataStore. */
internal class ViewPinRecords(slot: UUID, id: WorkspaceId, private val key: () -> SecretKey) {
    private val field = byteArrayPreferencesKey("view-pins:$slot")
    private val active = byteArrayPreferencesKey("drafts:$slot")
    private val binding = "${field.name}\n${id.origin}\n${id.userId}".toByteArray()

    fun encode(views: Map<String, List<ViewPin>>): ByteArray? {
        if (views.isEmpty()) return null
        val rows = JSONArray().put(1)
        for ((scope, pins) in views) {
            val row = JSONArray().put(scope)
            for (pin in pins) {
                val pair = JSONArray().put(pin.channelId)
                pin.topic?.let { pair.put(it) }
                row.put(pair)
            }
            rows.put(row)
        }
        return seal(key(), rows.toString().toByteArray(), binding)
    }

    fun read(data: Preferences): Map<String, List<ViewPin>> {
        val bytes = data[field] ?: return emptyMap()
        val rows = JSONArray(String(unsealWithKey(key(), bytes, binding), Charsets.UTF_8))
        require(rows.getInt(0) == 1)
        return buildMap {
            for (index in 1 until rows.length()) {
                val row = rows.getJSONArray(index)
                val scope = row.get(0) as String
                require(scope.isNotBlank() && scope !in this && row.length() > 1)
                put(scope, List(row.length() - 1) { i ->
                    val pair = row.getJSONArray(i + 1)
                    val channel = pair.getLong(0)
                    require(channel > 0 && pair.length() in 1..2)
                    ViewPin(channel, if (pair.length() == 2) pair.get(1) as String else null)
                })
            }
        }
    }

    fun write(data: MutablePreferences, bytes: ByteArray?) {
        // Check liveness inside the transaction so a delayed write can't undo sign-out.
        check(data.contains(active))
        if (bytes == null) data.remove(field) else data[field] = bytes
    }
}
