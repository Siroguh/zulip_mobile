package chat.rill.android.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import chat.rill.server.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.session by preferencesDataStore("session")
private const val ALIAS = "chat.rill.session.v1"
private const val TRANSFORMATION = "AES/GCM/NoPadding"

internal class AccountVault(private val context: Context) {
    private val encrypted = byteArrayPreferencesKey("account")

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    suspend fun save(account: Account) = withContext(Dispatchers.IO) {
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: run {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        val bytes = JSONArray().put(account.origin).put(account.email).put(account.key).toString().toByteArray()
        val sealed = cipher.iv + cipher.doFinal(bytes)
        context.session.edit { it[encrypted] = sealed }
    }

    suspend fun load(): Account? = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[encrypted] ?: return@withContext null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(ALIAS, null), GCMParameterSpec(128, bytes, 0, 12))
        val values = JSONArray(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        Account.create(values.getString(0), values.getString(1), values.getString(2))
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        context.session.edit { it.remove(encrypted) }
        keyStore().deleteEntry(ALIAS)
    }
}
