package chat.rill.android.account

import chat.rill.core.OfflineCopy
import chat.rill.core.OfflineRow
import chat.rill.core.OfflineSize
import org.json.JSONArray

/** Local format, encrypted and bound to the verified account slot by AccountVault. */
internal object OfflineRecords {
    fun encode(copy: OfflineCopy): ByteArray {
        val rows = JSONArray()
        for (row in copy.rows) rows.put(JSONArray().put(row.id).put(row.key).put(row.title).put(row.sender)
            .put(row.timestamp).put(row.text).put(row.unread))
        return JSONArray().put(1).put(copy.savedAt).put(rows).toString().toByteArray()
    }

    fun decode(bytes: ByteArray, size: OfflineSize): OfflineCopy {
        val data = JSONArray(String(bytes, Charsets.UTF_8))
        require(data.getInt(0) == 1)
        val rows = data.getJSONArray(2)
        require(rows.length() <= size.limit)
        return OfflineCopy(data.getLong(1), List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            OfflineRow(row.getLong(0), row.getString(1), row.getString(2), row.getString(3), row.getLong(4),
                row.getString(5), row.getBoolean(6))
        })
    }
}
