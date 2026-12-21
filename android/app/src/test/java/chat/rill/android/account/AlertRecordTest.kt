package chat.rill.android.account

import chat.rill.core.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AlertRecordTest {
    @Test fun `existing opt ins stay limited to DMs and mentions and retain their original notification tokens`() {
        val token = UUID.randomUUID()
        fun read(tail: String) = AlertRecord.decode("""[1,113,123,"$token"$tail]""".toByteArray())
        assertEquals(AlertRecord(AlertCursor(113), 123, token), read(""))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(110, null)), 123, token), read(",110"))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(112, setOf(1, 3))), 123, token), read(",112,[1,3]"))
    }

    @Test fun `remember the chosen scope after checking and opening each kind of alert`() {
        val dm = AlertTarget(112, setOf(1, 3))
        for (target in listOf(null, dm, AlertTarget(110, null), AlertTarget(113, null, channel = true))) {
            val saved = AlertRecord(AlertCursor(113, target), 123, channels = true)
            val restored = AlertRecord.decode(saved.encode())
            assertEquals(saved, restored)
            val cleared = restored.consumed()
            assertNotEquals(saved.token, cleared.token)
            assertNull(cleared.cursor.target)
            assertEquals(113L, cleared.cursor.through)
            assertTrue(cleared.channels)
        }
    }
}
