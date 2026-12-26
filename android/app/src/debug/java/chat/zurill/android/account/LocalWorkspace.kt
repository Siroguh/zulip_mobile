package chat.zurill.android.account

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import chat.zurill.android.R
import chat.zurill.android.ui.ActionButton
import chat.zurill.core.*
import chat.zurill.server.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.Base64

internal const val LOCAL_WORKSPACES = true
internal fun isLocalClient(client: ChatClient?) = client is DemoClient

@Composable
internal fun LocalSpectatorButton(enabled: Boolean, open: (SpectatorClient) -> Unit) {
    val assets = LocalContext.current.assets
    ActionButton(stringResource(R.string.spectator_demo), enabled, secondary = true) {
        open(DemoSpectator { name -> assets.open(name).bufferedReader().use { it.readText() } })
    }
}

@Composable
internal fun LocalWorkspaceButton(model: SessionModel, enabled: Boolean) {
    ActionButton(stringResource(R.string.demo), enabled, secondary = true) {
        model.openLocal { application, workspaces ->
            val client = withContext(Dispatchers.IO) {
                DemoClient(load = { name -> application.assets.open(name).bufferedReader().use { it.readText() } })
            }
            val offline = OfflineStorage(null, files = MemoryFiles()) { _, _ -> }
            workspaces.open("demo", client, offline = offline, writer = demoWriter())
        }
    }
}

internal fun verifyLocalPush() {
    val now = System.currentTimeMillis() / 1000
    val crypto = PushCrypto.android
    val key = DeviceKey.fresh(now, null)
    val nonce = ByteArray(24).also(SecureRandom()::nextBytes)
    val plain = """{"realm_url":"https://demo.example.org","user_id":1,"type":"test","time":$now}""".toByteArray()
    val ciphertext = ByteArray(plain.size + 16)
    check(crypto.sodium.crypto_secretbox_easy(ciphertext, plain, plain.size.toLong(), nonce, key.secret) == 0)
    val data = mapOf("push_key_id" to key.id.toString(), "encrypted_data" to Base64.getEncoder().encodeToString(nonce + ciphertext))
    val payload = PushPayload.open(data, WorkspaceId("https://demo.example.org", 1)) { id, box -> crypto.open(listOf(key), id, box) }
    check(payload is PushPayload.Test && payload.time == now)
}
