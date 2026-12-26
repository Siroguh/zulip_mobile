package chat.zurill.android.account

import com.goterl.lazysodium.Sodium
import com.goterl.lazysodium.SodiumAndroid
import java.util.Base64

internal class PushCrypto(internal val sodium: Sodium) {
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
