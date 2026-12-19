package chat.rill.android.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import chat.rill.core.WorkspaceId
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

internal class StoredAccount(val account: Account, val userId: Long?) {
    val id = userId?.let { WorkspaceId(account.origin, it) }
}

internal class AccountVault(private val context: Context) {
    private val encrypted = byteArrayPreferencesKey("account")

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** A single encrypted write also commits which account to open on launch (first). */
    suspend fun save(accounts: List<StoredAccount>) = withContext(Dispatchers.IO) {
        if (accounts.isEmpty()) {
            context.session.edit { it.remove(encrypted) }
            keyStore().deleteEntry(ALIAS)
            return@withContext
        }
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: run {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        val rows = JSONArray()
        for (entry in accounts) {
            val account = entry.account
            rows.put(JSONArray().put(account.origin).put(account.email).put(account.key).put(requireNotNull(entry.userId)))
        }
        val bytes = rows.toString().toByteArray()
        val sealed = cipher.iv + cipher.doFinal(bytes)
        context.session.edit { it[encrypted] = sealed }
        Unit
    }

    suspend fun load(): List<StoredAccount> = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[encrypted] ?: return@withContext emptyList()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(ALIAS, null), GCMParameterSpec(128, bytes, 0, 12))
        val values = JSONArray(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        fun account(row: JSONArray) = Account.create(row.getString(0), row.getString(1), row.getString(2))
        // The original vault stored just [origin, email, key]. Bind it to the verified user on restore.
        if (values.get(0) is String) return@withContext listOf(StoredAccount(account(values), null))
        List(values.length()) { index ->
            val row = values.getJSONArray(index)
            StoredAccount(account(row), row.getLong(3))
        }
    }
}
