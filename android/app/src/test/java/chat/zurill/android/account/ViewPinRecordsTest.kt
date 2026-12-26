package chat.zurill.android.account

import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.UUID
import javax.crypto.KeyGenerator

class ViewPinRecordsTest {
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val slot = UUID.randomUUID()
    private val id = WorkspaceId("https://chat.example.org", 1)
    private val active = byteArrayPreferencesKey("drafts:$slot")
    private val field = byteArrayPreferencesKey("view-pins:$slot")
    private val records = ViewPinRecords(slot, id) { key }
    private val views = mapOf(
        Screen.Results(Search("private query")).pinScope() to listOf(ViewPin(12, "private topic ✨"), ViewPin(12, ""), ViewPin(12)),
        Screen.Home(Tab.Recent).pinScope() to listOf(ViewPin(12), ViewPin(15, "a:b\"c")))

    @Test fun `encrypted pins round trip in order and cannot transfer between logins`() {
        val data = mutablePreferencesOf().apply { this[active] = byteArrayOf() }
        assertTrue(records.read(data).isEmpty())
        val bytes = requireNotNull(records.encode(views))
        assertFalse(String(bytes).contains("private"))
        records.write(data, bytes)
        assertEquals(views, records.read(data))
        assertEquals(setOf(active, field), data.asMap().keys)
        assertThrows(GeneralSecurityException::class.java) { ViewPinRecords(slot, id.copy(userId = 2)) { key }.read(data) }
        val other = UUID.randomUUID()
        data[byteArrayPreferencesKey("view-pins:$other")] = bytes
        assertThrows(GeneralSecurityException::class.java) { ViewPinRecords(other, id) { key }.read(data) }
        records.write(data, records.encode(emptyMap()))
        assertFalse(data.contains(field))
    }

    @Test fun `a write prepared before sign out cannot recreate the removed record`() {
        val bytes = records.encode(views)
        val removed = mutablePreferencesOf()
        assertThrows(IllegalStateException::class.java) { records.write(removed, bytes) }
        assertFalse(removed.contains(field))
    }
}
