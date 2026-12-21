package chat.rill.android.account

import chat.rill.core.OfflineCopy
import chat.rill.core.OfflineRow
import chat.rill.core.OfflineSize
import chat.rill.core.Person
import chat.rill.core.ReadingPlace
import chat.rill.core.Tab
import org.json.JSONArray

/** Local format, encrypted and bound to the verified account slot by AccountVault. */
internal object OfflineRecords {
    fun encode(copy: OfflineCopy): ByteArray {
        val rows = JSONArray()
        for (row in copy.rows) rows.put(JSONArray().put(row.id).put(row.key).put(row.title).put(row.sender)
            .put(row.timestamp).put(row.text).put(row.unread))
        val destinations = JSONArray()
        for (chat in copy.destinations.values) destinations.put(DraftRecords.destination(chat))
        val place = copy.place
        val position = JSONArray().put(place.tab.name).put(place.channel ?: 0L).put(place.message ?: 0L)
        return JSONArray().put(4).put(copy.savedAt).put(rows).put(destinations).put(copy.olderCount).put(position).toString().toByteArray()
    }

    fun decode(bytes: ByteArray, size: OfflineSize, me: Person): OfflineCopy {
        val data = JSONArray(String(bytes, Charsets.UTF_8))
        val version = data.getInt(0)
        require(version in 1..4)
        val rows = data.getJSONArray(2)
        val older = if (version >= 3) data.getInt(4) else 0
        require(older in 0..OfflineCopy.olderLimit && rows.length() - older in 0..size.limit)
        val messages = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            OfflineRow(row.getLong(0), row.getString(1), row.getString(2), row.getString(3), row.getLong(4),
                row.getString(5), row.getBoolean(6))
        }
        // Keep older copies readable. Never reconstruct a destination from a display label.
        if (version == 1) return OfflineCopy(data.getLong(1), messages)
        val chats = data.getJSONArray(3)
        val destinations = List(chats.length()) { DraftRecords.destination(chats.getJSONObject(it), me) }.associateBy { it.key }
        require(destinations.size == chats.length() && destinations.keys == messages.map { it.key }.toSet())
        require(messages.zipWithNext().all { (a, b) -> a.id < b.id })
        val copy = OfflineCopy(data.getLong(1), messages, destinations, older)
        val position = data.optJSONArray(5)?.takeIf { version == 4 } ?: return copy
        val tab = Tab.entries.find { it.name == position.optString(0) } ?: return copy
        val place = ReadingPlace(tab, position.optLong(1).takeIf { it > 0 }, position.optLong(2).takeIf { it > 0 })
        return if (place.validIn(copy)) copy.copy(place = place) else copy
    }
}
