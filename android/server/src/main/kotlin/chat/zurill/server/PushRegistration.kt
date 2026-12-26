package chat.zurill.server

import chat.zurill.core.*
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*

private fun ByteArray.base64() = Base64.getEncoder().encodeToString(this)

/** Only this sealed representation is accepted by the HTTP layer. */
class PushToken private constructor(val id: String, internal val publicKey: String, internal val sealed: String) {
    companion object {
        fun id(token: String): String {
            require(token.isNotBlank() && token.length <= 4096 && token.all { it in '!'..'~' })
            return MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).copyOf(8).base64()
        }

        fun seal(token: String, timestamp: Long, publicKey: ByteArray, encrypt: (ByteArray, ByteArray) -> ByteArray): PushToken {
            val id = id(token)
            require(timestamp > 0 && publicKey.size == 32)
            val payload = buildJsonObject {
                put("token", token)
                put("token_kind", "fcm")
                put("timestamp", timestamp)
            }.toString().toByteArray()
            val encrypted = try { encrypt(payload, publicKey) } finally { payload.fill(0) }
            require(encrypted.size == payload.size + 48)
            return PushToken(id, publicKey.base64(), encrypted.base64())
        }
    }
}

class PushKey(val id: Long, internal val bytes: ByteArray) {
    init { require(id in 0..0xffffffffL && bytes.size == 32) }
}

/** One freshly verified account snapshot. Never infer ownership from a matching FCM token. */
class PushRegistration internal constructor(private val api: Api, val devices: List<PushDevice>, private val removing: Boolean) {
    private var created: Long? = null

    suspend fun create(): Long {
        check(!removing && created == null)
        val data = api.post("register_client_device", emptyMap())
        data.requireApplied()
        val id = (data["device_id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        if (id == null || id <= 0 || devices.any { it.id == id }) throw ChatFailure(Problem.Server)
        created = id
        return id
    }

    suspend fun register(deviceId: Long, key: PushKey?, token: PushToken?) {
        check(!removing && (key != null || token != null))
        val device = devices.singleOrNull { it.id == deviceId }
        require(device != null || deviceId == created)
        require(device?.hasKey == true || key != null && token != null)
        require(token == null || device?.pending != true || device.issue != null)
        val fields = mutableMapOf("device_id" to deviceId.toString())
        if (key != null) {
            fields["push_key_id"] = key.id.toString()
            fields["push_key"] = (byteArrayOf(0x31) + key.bytes).base64()
        }
        if (token != null) {
            fields["token_kind"] = "fcm"
            fields["token_id"] = token.id
            fields["bouncer_public_key"] = token.publicKey
            fields["encrypted_push_registration"] = token.sealed
        }
        api.post("mobile_push/register", fields).requireApplied()
    }

    suspend fun remove(deviceId: Long) {
        check(removing)
        require(deviceId > 0)
        if (devices.none { it.id == deviceId }) return
        api.post("remove_client_device", mapOf("device_id" to deviceId.toString())).requireApplied()
    }
}
