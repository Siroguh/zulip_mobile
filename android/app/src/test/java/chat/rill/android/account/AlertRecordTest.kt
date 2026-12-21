package chat.rill.android.account

import chat.rill.core.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AlertRecordTest {
    @Test fun `a pause invalidates older targets across accounts without losing cursor or scope`() {
        for (scope in listOf(AlertScope(), AlertScope(true, true))) {
            val saved = AlertRecord(AlertCursor(113, AlertTarget(112, setOf(1, 3))), 123, scope = scope)
            assertSame(saved.cursor, saved.forCheck(0))
            assertEquals(AlertCursor(113), saved.forCheck(122))
            assertEquals(AlertCursor(113), saved.forCheck(123))
            assertEquals(AlertCursor(113), saved.forCheck(124))
            val current = AlertRecord.decode(saved.copy(resumedAt = 123).encode())
            assertSame(current.cursor, current.forCheck(123))
            assertEquals(AlertCursor(113), current.forCheck(120))
            assertEquals(scope, saved.settings().scope)
        }
    }

    @Test fun `word checks from version three keep their scope and target until the first pause`() {
        val token = UUID.randomUUID()
        val record = AlertRecord.decode("""[3,113,123,"$token",false,true,113,true]""".toByteArray())
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(113, null, channel = true)), 123, token, AlertScope(words = true)), record)
        assertSame(record.cursor, record.forCheck(0))
        assertNull(record.forCheck(100).target)
    }

    @Test fun `existing opt ins stay limited to DMs and mentions and retain their original notification tokens`() {
        val token = UUID.randomUUID()
        fun read(tail: String) = AlertRecord.decode("""[1,113,123,"$token"$tail]""".toByteArray())
        assertEquals(AlertRecord(AlertCursor(113), 123, token), read(""))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(110, null)), 123, token), read(",110"))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(112, setOf(1, 3))), 123, token), read(",112,[1,3]"))
    }

    @Test fun `channel opt ins from version two do not enable word checks or invalidate outstanding alerts`() {
        val token = UUID.randomUUID()
        fun read(tail: String) = AlertRecord.decode("""[2,113,123,"$token",true$tail]""".toByteArray())
        val scope = AlertScope(channels = true)
        assertEquals(AlertRecord(AlertCursor(113), 123, token, scope), read(""))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(112, setOf(1, 3))), 123, token, scope), read(",112,false,[1,3]"))
        assertEquals(AlertRecord(AlertCursor(113, AlertTarget(113, null, channel = true)), 123, token, scope), read(",113,true"))
    }

    @Test fun `remember the chosen scope after checking and opening each kind of alert`() {
        val dm = AlertTarget(112, setOf(1, 3))
        for (scope in listOf(AlertScope(channels = true), AlertScope(words = true), AlertScope(true, true)))
        for (target in listOf(null, dm, AlertTarget(110, null), AlertTarget(113, null, channel = true))) {
            val saved = AlertRecord(AlertCursor(113, target), 123, scope = scope)
            val restored = AlertRecord.decode(saved.encode())
            assertEquals(saved, restored)
            val cleared = restored.consumed()
            assertNotEquals(saved.token, cleared.token)
            assertNull(cleared.cursor.target)
            assertEquals(113L, cleared.cursor.through)
            assertEquals(scope, cleared.settings().scope)
        }
    }
}
