package chat.rill.android.account

import chat.rill.core.*
import chat.rill.server.PushPayload
import com.goterl.lazysodium.SodiumJava
import org.junit.Assert.*
import org.junit.Test

class PushRecordTest {
    private val now = 1796983200L
    private val initial = PushRecord(82, listOf(DeviceKey.fresh(now, null)), InstantStatus.Active)
    private val target = AlertTarget(112, setOf(1, 3))
    private val incoming = PushPayload.Message(now, target)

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
        assertEquals(target, active.alert?.cursor?.target)
        assertSame(active, active.apply(incoming, 0, now))
        assertSame(active, active.apply(PushPayload.Remove(setOf(111)), 0, now))
        val early = PushRecord.decode(active.apply(PushPayload.Remove(setOf(115)), 0, now).encode())
        assertEquals(target, early.alert?.cursor?.target)
        assertSame(early, early.apply(PushPayload.Message(now, target.copy(message = 115)), 0, now))
        val removed = active.apply(PushPayload.Remove(setOf(112)), 0, now)
        assertNull(removed.alert?.cursor?.target)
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
}
