package chat.zurill.android.account

import chat.zurill.core.*
import chat.zurill.server.PushPayload
import com.goterl.lazysodium.SodiumJava
import org.junit.Assert.*
import org.junit.Test

class PushRecordTest {
    private val now = 1796983200L
    private val initial = PushRecord(82, listOf(DeviceKey.fresh(now, null)), InstantStatus.Active)
    private val target = AlertTarget(112, setOf(1, 3))
    private val incoming = PushPayload.Message(now, target)

    @Test fun `private push fields never enter saved records and clearing alerts does not replay a delivery`() {
        val preview = AlertDetails(true, true, true, lockScreen = true).forDelivery(false)
            .preview("Private sender", null, null, 2, "Private message")
        val message = PushPayload.Message(now, target, preview)
        val bytes = initial.apply(message, 0, now).encode()
        assertFalse(bytes.decodeToString().contains("Private"))
        val restored = PushRecord.decode(bytes)
        val record = requireNotNull(restored.alert)
        val token = record.notices.single().token
        val cleared = restored.copy(alert = record.clear(AlertRemoval(all = true), now * 1000))
        assertNull(cleared.alert!!.action(token, 0, now * 1000))
        assertSame(cleared, cleared.apply(message, 0, now))
        assertEquals(initial.settings, cleared.settings)
    }

    @Test fun `an authenticated test notification belongs only to its registered account`() {
        val sodium = SodiumJava()
        val crypto = PushCrypto(sodium)
        val key = initial.keys.single()
        val nonce = ByteArray(24) { it.toByte() }
        val plain = """{"realm_url":"https://demo.example.org","user_id":1,"type":"test","time":$now}""".toByteArray()
        val ciphertext = ByteArray(plain.size + 16)
        assertEquals(0, sodium.crypto_secretbox_easy(ciphertext, plain, plain.size.toLong(), nonce, key.secret))
        val data = mapOf("push_key_id" to key.id.toString(), "encrypted_data" to java.util.Base64.getEncoder().encodeToString(nonce + ciphertext))
        fun read(user: Long) = PushPayload.open(data, WorkspaceId("https://demo.example.org", user)) { id, box ->
            crypto.open(initial.keys, id, box)
        }
        assertEquals(now, (read(1) as PushPayload.Test).time)
        assertNull(read(2))
    }

    @Test fun `authenticated delivery survives rotation and ignores foreign or corrupted boxes`() {
        val sodium = SodiumJava()
        val crypto = PushCrypto(sodium)
        val first = initial.keys.single()
        val nonce = ByteArray(24) { it.toByte() }
        val plain = "synthetic notification".toByteArray()
        val box = ByteArray(plain.size + 16)
        assertEquals(0, sodium.crypto_secretbox_easy(box, plain, plain.size.toLong(), nonce, first.secret))
        assertSame(initial, initial.rotate(now + MONTH - 1))
        val next = PushRecord.decode(initial.rotate(now + MONTH).encode())
        assertEquals(2, next.keys.size)
        assertArrayEquals(plain, crypto.open(next.keys, first.id, nonce + box))
        assertNull(crypto.open(next.keys, next.keys.first().id, nonce + box))
        assertNull(crypto.open(next.rotate(now + MONTH * 2).keys, first.id, nonce + box))
        box[0] = box[0].inc()
        assertNull(crypto.open(next.keys, first.id, nonce + box))
        assertNull(crypto.open(next.keys, first.id, ByteArray(40)))
    }

    @Test fun `sealed registration opens only for intended synthetic bouncer`() {
        val sodium = SodiumJava()
        val crypto = PushCrypto(sodium)
        val recipient = ByteArray(32)
        val secret = ByteArray(32)
        assertEquals(0, sodium.crypto_box_keypair(recipient, secret))
        val plain = "synthetic token".toByteArray()
        val box = crypto.seal(plain, recipient)
        val output = ByteArray(plain.size)
        assertEquals(0, sodium.crypto_box_seal_open(output, box, box.size.toLong(), recipient, secret))
        assertArrayEquals(plain, output)
        assertNotEquals(0, sodium.crypto_box_seal_open(output, box, box.size.toLong(), PushCrypto.bouncer, secret))
    }

    @Test fun `removing erases keys and routes and a paused or replayed push stays silent`() {
        assertSame(initial, initial.apply(incoming, now * 1000, now))
        assertSame(initial, initial.apply(incoming, 0, now + 86401))
        val active = PushRecord.decode(initial.apply(incoming, 0, now).encode())
        assertEquals(target, active.alert?.notices?.single()?.target)
        assertSame(active, active.apply(incoming, 0, now))
        assertSame(active.alert, active.apply(PushPayload.Remove(setOf(111)), 0, now).alert)
        val early = PushRecord.decode(active.apply(PushPayload.Remove(setOf(115)), 0, now).encode())
        assertEquals(target, early.alert?.notices?.single()?.target)
        assertSame(early, early.apply(PushPayload.Message(now, target.copy(message = 115)), 0, now))
        val removed = active.apply(PushPayload.Remove(setOf(112)), 0, now)
        assertTrue(removed.alert!!.notices.isEmpty())
        assertSame(removed, removed.apply(incoming, 0, now))
        val disabled = PushRecord.decode(active.removing().encode())
        assertEquals(82L, disabled.device)
        assertNull(disabled.alert)
        assertTrue(disabled.keys.isEmpty())
        assertSame(disabled, disabled.apply(incoming, 0, now))
        val tested = initial.apply(PushPayload.Test(now), 0, now)
        assertNull(active.settings.lastTest)
        assertEquals(now, PushRecord.decode(tested.encode()).settings.lastTest)
        assertNull(tested.removing().settings.lastTest)
        assertSame(tested, tested.apply(PushPayload.Test(now), 0, now))
    }

    @Test fun `out of order push removes just the selected alerts and never replays seen messages`() {
        val topic = AlertTarget(115, null, true, AlertTarget.topic(20, ""))
        val latest = target.copy(message = 116)
        val first = initial.apply(PushPayload.Message(now, latest), 0, now)
        val active = first.apply(PushPayload.Message(now, topic), 0, now).apply(incoming, 0, now)
        val saved = PushRecord.decode(active.rotate(now + MONTH).encode())
        val notices = saved.alert!!.notices
        assertEquals(listOf(target, topic, latest), notices.map { it.target })
        assertEquals(notices.first().group, notices.last().group)
        assertNotEquals(notices.first().group, notices[1].group)
        val removed = saved.apply(PushPayload.Remove(setOf(116, 115, 111)), 0, now)
        assertEquals(listOf(notices.first()), removed.alert!!.notices)
        for (id in listOf(111L, 112L, 115L, 116L)) {
            assertSame(removed, removed.apply(PushPayload.Message(now, target.copy(message = id)), 0, now))
        }
        val local = removed.clear(AlertRemoval(setOf(112, 120)), now * 1000)
        assertTrue(local.alert!!.notices.isEmpty())
        assertSame(local, local.apply(PushPayload.Message(now, target.copy(message = 120)), 0, now))
        val resumed = saved.apply(PushPayload.Message(now + 2, target.copy(message = 121)), now * 1000, now + 2)
        assertEquals(121L, resumed.alert!!.notices.single().target.message)
        val busy = PushRecord.decode(local.apply(PushPayload.Remove((130L..300L).toSet()), 0, now).encode())
        assertEquals(100, busy.seen.size)
        assertSame(busy, busy.apply(incoming, 0, now))
    }

    @Test fun `legacy push records keep their tap and reject old deliveries after migration`() {
        val token = java.util.UUID.randomUUID()
        val legacy = org.json.JSONArray(initial.encode().decodeToString()).put(0, 1).put(4, org.json.JSONArray(listOf(115)))
            .put(6, """[4,112,${now * 1000},"$token",true,false,0,112,false,[1,3]]""")
        val record = PushRecord.decode(legacy.toString().toByteArray())
        val migrated = PushRecord.decode(record.encode())
        assertEquals(target, migrated.alert!!.consume(token, 0, now * 1000)?.first)
        assertSame(migrated, migrated.apply(incoming, 0, now))
        assertSame(migrated, migrated.apply(PushPayload.Message(now, target.copy(message = 115)), 0, now))
    }
}
