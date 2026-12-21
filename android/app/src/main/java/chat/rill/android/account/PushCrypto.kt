package chat.rill.android.account

import com.goterl.lazysodium.Sodium
import com.goterl.lazysodium.SodiumAndroid
import chat.rill.core.WorkspaceId
import chat.rill.server.PushPayload
import java.security.SecureRandom
import java.util.Base64

internal class PushCrypto(private val sodium: Sodium) {
    fun demo(now: Long): Boolean {
        val key = DeviceKey.fresh(now, null)
        val nonce = ByteArray(24).also(SecureRandom()::nextBytes)
        val plain = """{"realm_url":"https://demo.example.org","user_id":1,"type":"test","time":$now}""".toByteArray()
        val ciphertext = ByteArray(plain.size + 16)
        check(sodium.crypto_secretbox_easy(ciphertext, plain, plain.size.toLong(), nonce, key.secret) == 0)
        val data = mapOf("push_key_id" to key.id.toString(), "encrypted_data" to Base64.getEncoder().encodeToString(nonce + ciphertext))
        val payload = PushPayload.open(data, WorkspaceId("https://demo.example.org", 1)) { id, box -> open(listOf(key), id, box) }
        return payload is PushPayload.Test && payload.time == now
    }

    fun seal(plain: ByteArray, publicKey: ByteArray): ByteArray {
        require(publicKey.size == 32)
        val box = ByteArray(plain.size + 48)
        check(sodium.crypto_box_seal(box, plain, plain.size.toLong(), publicKey) == 0)
        return box
    }

    fun open(keys: List<DeviceKey>, id: Long, box: ByteArray): ByteArray? {
        val key = keys.singleOrNull { it.id == id } ?: return null
        if (box.size !in 41..4096) return null
        val nonce = box.copyOf(24)
        val ciphertext = box.copyOfRange(24, box.size)
        val plain = ByteArray(ciphertext.size - 16)
        return plain.takeIf { sodium.crypto_secretbox_open_easy(it, ciphertext, ciphertext.size.toLong(), nonce, key.secret) == 0 }
    }

    companion object {
        // Zulip push bouncer, 2026-02-24. Pin in the app, never accept a key from the realm.
        val bouncer get() = Base64.getDecoder().decode("mm4F/3WLqECY637NulC5j/ZeHkmpwmtlfIxwt8MfREM=")
        val android by lazy { PushCrypto(SodiumAndroid()) }
    }
}
