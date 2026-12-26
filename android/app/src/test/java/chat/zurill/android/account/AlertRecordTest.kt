package chat.zurill.android.account

import android.app.Notification
import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AlertRecordTest {
    private val dm = AlertTarget(112, setOf(1, 3))
    private val mention = AlertTarget(110, null, topic = AlertTarget.topic(20, "Private topic"))
    private val activity = AlertTarget(113, null, true, AlertTarget.topic(20, "Private TOPIC"))
    private val scope = AlertScope(true, true)
    private val cursor = AlertCursor(113, listOf(mention, dm, activity))
    private val record = AlertRecord(109, 100, scope).refresh(cursor, 0, 123)

    @Test fun `previous choices survive upgrade without granting lock screen access`() {
        val previous = AlertDetails(sender = true, message = true)
        for (row in listOf("[true,false,true]", "[true,false,true,\"true\"]", "[true,false,true,null]")) {
            assertEquals(previous, decodeAlertDetails(row.toByteArray()))
        }
        for (details in listOf(AlertDetails(), previous, previous.copy(lockScreen = true))) {
            assertEquals(details, decodeAlertDetails(details.encode()))
        }
    }

    @Test fun `without lock screen consent locked notifications and summaries never resolve the DM audience`() {
        val details = AlertDetails(true, true, true)
        val direct = details.preview("Sender", null, null, 3, "Excerpt")
        val topic = details.preview("Sender", "design", "Private topic", null, "Excerpt")
        for (preview in listOf(direct, topic, null)) {
            for ((summary, unlocked) in listOf(false to false, true to true, true to false)) {
                val content = alertContent("Generic", "Open", preview, summary, unlocked, details) { error("disclosed audience") }
                assertEquals(Notification.VISIBILITY_SECRET, content.visibility)
                assertEquals("Generic", content.title)
                assertEquals("Open", content.text)
            }
        }
        val dmContent = alertContent("Generic", "Open", direct, false, true, details) { "DM $it" }
        assertEquals(Notification.VISIBILITY_SECRET, dmContent.visibility)
        assertEquals("Sender · DM 3", dmContent.title)
        assertEquals("Excerpt", dmContent.text)
        val channel = alertContent("Generic", "Open", topic, false, true, details) { error("not a DM") }
        assertEquals("Sender · #design › Private topic", channel.title)
    }

    @Test fun `opted in children and generic summaries are private regardless of lock state`() {
        val details = AlertDetails(true, true, true, lockScreen = true)
        val preview = details.forDelivery(false).preview("Sender", null, null, 3, "Excerpt")
        for (unlocked in listOf(false, true)) {
            val child = alertContent("Generic", "Open", preview, false, unlocked, details) { "DM $it" }
            assertEquals(Notification.VISIBILITY_PRIVATE, child.visibility)
            assertEquals("Sender · DM 3", child.title)
            assertEquals("Excerpt", child.text)
            val summary = alertContent("Generic", "Open", preview, true, unlocked, details) { error("disclosed audience") }
            assertEquals(Notification.VISIBILITY_PRIVATE, summary.visibility)
            assertEquals("Generic", summary.title)
            assertEquals("Open", summary.text)
        }
        val sender = AlertDetails(sender = true, lockScreen = true)
        val partial = alertContent("Generic", "Open", preview, false, false, sender) { error("disclosed audience") }
        assertEquals("Sender", partial.title)
        assertEquals("Open", partial.text)
        val changed = details.forDelivery(false, sender)
        val stale = alertContent("Generic", "Open", preview, false, true, changed) { error("stale audience") }
        assertEquals(Notification.VISIBILITY_SECRET, stale.visibility)
        assertEquals("Generic", stale.title)
        assertEquals("Open", stale.text)
    }

    @Test fun `revoking consent invalidates tokens and concurrent checks even with no visible children`() {
        val cleared = record.clear(AlertRemoval(all = true), 124)
        assertEquals(record.settings(), cleared.settings())
        assertEquals(AlertCursor(113), cleared.forCheck(0, 125))
        for (notice in record.notices) {
            assertNull(cleared.action(notice.token, 0, 125))
            assertNull(cleared.consume(requireNotNull(notice.summaryToken), 0, 125))
        }
        assertNotEquals(cleared.revision, cleared.clear(AlertRemoval(all = true), 125).revision)
    }

    @Test fun `preview content never enters periodic storage or the next check`() {
        val preview = requireNotNull(AlertDetails(true, true, true).preview("Private sender", "design", "Private topic", null, "Private text"))
        val result = cursor.copy(previews = mapOf(mention to preview))
        val saved = AlertRecord(109, 100, scope).refresh(result, 0, 123).encode()
        assertFalse(saved.decodeToString().contains("Private"))
        assertEquals(cursor, AlertRecord.decode(saved).forCheck(0, 124))
        assertFalse(result.toString().contains("Private"))
    }

    @Test fun `only a current child can authorize an action and consumption survives a restart`() {
        val child = record.notices.last()
        assertEquals(child, record.action(child.token, 0, 124))
        assertNull(record.action(requireNotNull(child.summaryToken), 0, 124))
        assertNull(record.action(requireNotNull(child.tag), 0, 124))
        assertNull(record.action(child.token, 1, 124))
        assertNull(record.action(child.token, 0, child.posted + 86_400_000))
        assertFalse(child.copy(group = null).actionable)
        assertFalse(child.copy(target = activity.copy(topic = null)).actionable)
        val claimed = requireNotNull(record.consume(child.token, 0, 124)).second
        val restored = AlertRecord.decode(claimed.encode())
        assertNull(restored.action(child.token, 0, 125))
        assertNull(restored.consume(child.token, 0, 125))
        assertEquals(listOf(mention, dm), restored.notices.map { it.target })
    }

    @Test fun `confirmed read clears earlier siblings but never later arrivals or a different DM group`() {
        val newer = activity.copy(message = 114)
        val other = dm.copy(message = 111, participants = setOf(1, 3, 5))
        val saved = AlertRecord(109, 100, scope).refresh(AlertCursor(114, listOf(mention, other, dm, activity, newer)), 0, 123)
        val read = saved.clear(AlertRemoval(through = activity), 124)
        assertEquals(listOf(other, dm, newer), read.notices.map { it.target })
        assertEquals(listOf(other, newer), read.clear(AlertRemoval(through = dm), 125).notices.map { it.target })
        assertEquals(114L, read.through)
    }

    @Test fun `each previous version preserves scope cursor and the existing slot-only tap`() {
        val token = UUID.randomUUID()
        val slot = UUID.randomUUID()
        fun check(version: Int, tail: String, scope: AlertScope, target: AlertTarget?, since: Long = 0) {
            val saved = AlertRecord.decode("""[$version,113,123,"$token"$tail]""".toByteArray())
            val restored = AlertRecord.decode(saved.encode())
            assertEquals(saved, restored)
            assertEquals(AlertSettings(123, scope), restored.settings())
            assertEquals(AlertCursor(113, target), restored.forCheck(since, 125))
            assertEquals(AlertCursor(113), restored.forCheck(since + 1, 125))
            if (target == null) assertNull(restored.consume(token, since, 125)) else {
                assertEquals(slot.toString(), restored.notices.single().childTag(slot))
                val (opened, next) = requireNotNull(restored.consume(token, since, 125))
                assertEquals(target, opened)
                assertEquals(AlertCursor(113), next.forCheck(since, 125))
                assertNull(next.consume(token, since, 125))
                assertEquals(scope, next.scope)
            }
        }
        check(1, "", AlertScope(), null)
        check(1, ",110", AlertScope(), AlertTarget(110, null))
        check(1, ",112,[1,3]", AlertScope(), dm)
        check(2, ",true", AlertScope(true), null)
        check(2, ",true,112,false,[1,3]", AlertScope(true), dm)
        check(2, ",true,113,true", AlertScope(true), AlertTarget(113, null, true))
        check(3, ",false,true,113,true", AlertScope(words = true), AlertTarget(113, null, true))
        check(4, ",true,true,111,112,false,[1,3]", scope, dm, 111)
    }

    @Test fun `pause and consumption preserve the opted in scope and position for each kind of alert`() {
        for (selection in listOf(AlertScope(), AlertScope(channels = true), AlertScope(words = true), scope)) {
            val targets = cursor.targets.filter { !it.channel || selection.includesChannels }
            val saved = AlertRecord(109, 100, selection).refresh(AlertCursor(113, targets), 123, 123)
            var restored = AlertRecord.decode(saved.encode())
            assertEquals(saved, restored)
            for (since in listOf(0L, 120L, 124L)) assertEquals(AlertCursor(113), restored.forCheck(since, 125))
            for (item in saved.notices) {
                restored = requireNotNull(restored.consume(item.token, 123, 125)).second
                assertNull(restored.consume(item.token, 123, 125))
                assertEquals(selection, restored.settings().scope)
            }
            assertEquals(AlertCursor(113), restored.forCheck(123, 125))
        }
    }

    @Test fun `stable account-scoped groups keep per-message taps private across checks and restart`() {
        val bytes = record.encode()
        assertFalse(bytes.decodeToString().contains("Private", ignoreCase = true))
        val restored = AlertRecord.decode(bytes)
        assertEquals(record, restored)
        val (first, direct, latest) = restored.notices
        val slot = UUID.randomUUID()
        assertNotNull(first.groupTag(slot))
        assertEquals(first.groupTag(slot), latest.groupTag(slot))
        assertNotEquals(first.groupTag(slot), direct.groupTag(slot))
        assertNotEquals(first.groupTag(slot), first.groupTag(UUID.randomUUID()))
        assertNotEquals(first.childTag(slot), latest.childTag(slot))
        assertFalse(first.childTag(slot).contains(first.token.toString()))
        assertEquals(3, restored.notices.map { it.token }.distinct().size)
        val checked = restored.refresh(cursor, 0, 200)
        assertEquals(restored.notices, checked.notices)
        val (opened, next) = requireNotNull(checked.consume(latest.token, 0, 201))
        assertEquals(activity, opened)
        assertEquals(listOf(first, direct), next.notices)
        assertNull(next.consume(latest.token, 0, 201))
        assertEquals(dm, next.consume(direct.token, 0, 201)?.first)
        val summary = requireNotNull(latest.summaryToken)
        assertNotEquals(latest.token, summary)
        assertEquals(activity, checked.consume(summary, 0, 201)?.first)
        assertNull(next.consume(summary, 0, 201))
        assertEquals(listOf(direct), checked.consume(summary, 0, 201, dismissGroup = true)?.second?.notices)
        assertEquals(listOf(direct, latest), checked.consume(requireNotNull(first.summaryToken), 0, 201, dismissGroup = true)?.second?.notices)
    }

    @Test fun `late deliveries can outlive a higher message ID without redirecting an expired child tap`() {
        val latest = record.notices.last()
        val late = mention.copy(message = 111)
        val saved = record.refresh(AlertCursor(113, listOf(late, activity)), 0, 200, incoming = late)
        val expiry = latest.posted + 86_400_000L
        val summary = requireNotNull(latest.summaryToken)
        assertEquals(activity, saved.consume(summary, 0, expiry - 1)?.first)
        assertNull(saved.consume(latest.token, 0, expiry))
        assertEquals(late, saved.consume(summary, 0, expiry)?.first)
        assertNull(saved.consume(summary, 0, expiry + 100))
    }

    @Test fun `reads deletions and expired taps leave unrelated alerts and the high water mark alone`() {
        val first = record.notices.first()
        val last = record.notices.last()
        val next = record.clear(AlertRemoval(setOf(113, 112)), 130)
        assertEquals(listOf(first), next.notices)
        assertEquals(113L, next.through)
        assertNull(next.consume(last.token, 0, 131))
        assertEquals(listOf(dm), record.clear(AlertRemoval(topic = mention.topic), 130).notices.map { it.target })
        assertTrue(record.clear(AlertRemoval(all = true), 130).notices.isEmpty())
        assertSame(record, record.clear(AlertRemoval(setOf(109)), 130))
        assertNotEquals(record, record.clear(AlertRemoval(setOf(114)), 130))
        val more = next.refresh(AlertCursor(114, listOf(mention, activity.copy(message = 114))), 0, 150)
        assertEquals(first.group, more.notices.last().group)
        val expiry = 123 + 86_400_000L
        assertEquals(1L, first.remaining(expiry - 1))
        assertNull(more.consume(first.token, 0, expiry))
        assertEquals(114L, more.forCheck(0, expiry).targets.single().message)
        assertNull(more.consume(first.token, 0, 122))
        assertNull(more.consume(first.token, 1, 150))
        assertTrue(more.forCheck(1, 150).targets.isEmpty())
        assertTrue(more.copy(resumedAt = 123).forCheck(120, 150).targets.isEmpty())
        assertEquals(scope, more.settings().scope)
    }

    @Test fun `bounded batches retain newest messages and never re-alert evicted ids`() {
        val batch = AlertCursor(200, (101L..200L).map { dm.copy(message = it) })
        val saved = AlertRecord(100, 100).refresh(batch, 0, 200)
        assertEquals(AlertRecord.LIMIT, saved.notices.size)
        assertEquals(200L, saved.notices.last().target.message)
        assertEquals(1, saved.notices.map { it.group }.distinct().size)
        assertEquals(saved.notices, saved.refresh(batch, 0, 201).notices)
    }
}
