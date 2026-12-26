package chat.zurill.android.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import chat.zurill.core.*
import chat.zurill.server.Account
import chat.zurill.server.OpenCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import java.time.ZoneId
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.session by preferencesDataStore("session")
private const val ALIAS = "chat.zurill.session.v1"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private val writerLock = Mutex()

internal fun seal(key: SecretKey, bytes: ByteArray, binding: ByteArray? = null): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    if (binding != null) cipher.updateAAD(binding)
    return cipher.iv + cipher.doFinal(bytes)
}

internal fun unsealWithKey(key: SecretKey, bytes: ByteArray, binding: ByteArray?): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
    if (binding != null) cipher.updateAAD(binding)
    return cipher.doFinal(bytes, 12, bytes.size - 12)
}

internal class StoredAccount(val account: Account, val userId: Long?, val slot: UUID? = null) {
    val id = userId?.let { WorkspaceId(account.origin, it) }
}

internal fun AlertDetails.encode(): ByteArray = JSONArray().put(sender).put(destination).put(message).put(lockScreen)
    .toString().toByteArray()

internal fun decodeAlertDetails(bytes: ByteArray): AlertDetails {
    val row = JSONArray(String(bytes, Charsets.UTF_8))
    // Older accounts have only the three field choices. Never coerce a string into consent.
    require(row.length() in 3..4)
    return AlertDetails(row.get(0) as Boolean, row.get(1) as Boolean, row.get(2) as Boolean, row.opt(3) == true)
}

internal class AccountVault(private val context: Context) {
    private val encrypted = byteArrayPreferencesKey("account")
    private val offlineRoot get() = File(context.noBackupFilesDir, "offline-files")
    private val writerRoot get() = File(context.noBackupFilesDir, "writer-files")

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** A single encrypted write also commits which account to open on launch (first). */
    suspend fun save(accounts: List<StoredAccount>) = withContext(Dispatchers.IO) {
        if (accounts.isEmpty()) {
            context.session.edit { it.clear() }
            offlineRoot.deleteRecursively()
            writerLock.withLock { writerRoot.deleteRecursively() }
            keyStore().deleteEntry(ALIAS)
            return@withContext
        }
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: run {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val rows = JSONArray()
        for (entry in accounts) {
            val account = entry.account
            val row = JSONArray().put(account.origin).put(account.email).put(account.key).put(requireNotNull(entry.userId))
            entry.slot?.let { row.put(it.toString()) }
            rows.put(row)
        }
        val sealed = seal(key, rows.toString().toByteArray())
        val active = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("drafts:$it") }
        val copies = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("recent:$it") }
        val sizes = accounts.mapNotNull { it.slot }.map { intPreferencesKey("recent-size:$it") }
        val alerts = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("alerts:$it") }
        val direct = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("direct:$it") }
        val details = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("alert-details:$it") }
        val push = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("push:$it") }
        val writers = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("writer:$it") }
        val places = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("place:$it") }
        val pins = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("view-pins:$it") }
        val zones = accounts.mapNotNull { it.slot }.map { byteArrayPreferencesKey("zone-dismissal:$it") }
        context.session.edit { data ->
            data[encrypted] = sealed
            // Removing an account and its local drafts is one transaction. Each new login
            // gets a fresh slot, so a finishing write cannot resurrect a signed-out draft.
            data.asMap().keys.filter { it.name.startsWith("drafts:") && it !in active }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("recent:") && it !in copies }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("recent-size:") && it !in sizes }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("alerts:") && it !in alerts }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("direct:") && it !in direct }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("alert-details:") && it !in details }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("push:") && it !in push }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("writer:") && it !in writers }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("place:") && it !in places }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("view-pins:") && it !in pins }.forEach { data.remove(it) }
            data.asMap().keys.filter { it.name.startsWith("zone-dismissal:") && it !in zones }.forEach { data.remove(it) }
            active.forEach { if (!data.contains(it)) data[it] = byteArrayOf() }
        }
        val retained = accounts.mapNotNull { it.slot?.toString() }.toSet()
        offlineRoot.listFiles()?.filter { it.name !in retained }?.forEach { it.deleteRecursively() }
        writerLock.withLock { writerRoot.listFiles()?.filter { it.name !in retained }?.forEach { it.deleteRecursively() } }
        Unit
    }

    private fun unseal(bytes: ByteArray, binding: ByteArray? = null) =
        unsealWithKey(keyStore().getKey(ALIAS, null) as SecretKey, bytes, binding)

    suspend fun drafts(entry: StoredAccount, me: Person): DraftStorage = withContext(Dispatchers.IO) {
        require(entry.userId == me.id)
        val slot = byteArrayPreferencesKey("drafts:${requireNotNull(entry.slot)}")
        val binding = "${slot.name}\n${entry.account.origin}\n${me.id}".toByteArray()
        val bytes = requireNotNull(context.session.data.first()[slot])
        val restored = if (bytes.isEmpty()) emptyList() else DraftRecords.decode(unseal(bytes, binding), me)
        DraftStorage(restored) { snapshot ->
            withContext(Dispatchers.IO) {
                val value = if (snapshot.isEmpty()) byteArrayOf() else {
                    val key = keyStore().getKey(ALIAS, null) as SecretKey
                    seal(key, DraftRecords.encode(snapshot), binding)
                }
                context.session.edit { if (it.contains(slot)) it[slot] = value }
                Unit
            }
        }
    }

    suspend fun writer(entry: StoredAccount): WriterStorage = withContext(Dispatchers.IO) {
        val slot = byteArrayPreferencesKey("writer:${requireNotNull(entry.slot)}")
        val active = byteArrayPreferencesKey("drafts:${entry.slot}")
        val binding = "${slot.name}\n${entry.account.origin}\n${requireNotNull(entry.userId)}"
        val records = WriterRecords(File(writerRoot, entry.slot.toString()), binding, keyStore().getKey(ALIAS, null) as SecretKey)
        writerLock.withLock {
            val data = context.session.data.first()
            check(data.contains(active))
            var saved = data[slot]
            val (connection, request) = records.restore(saved)
            WriterStorage(OpenCode(), connection, request) { server, pending ->
                withContext(Dispatchers.IO) {
                    writerLock.withLock {
                        check(context.session.data.first().contains(active))
                        records.save(server, pending) { value ->
                            context.session.edit {
                                check(it.contains(active) && it[slot].contentEquals(saved))
                                if (value == null) it.remove(slot) else it[slot] = value
                            }
                            saved = value
                        }
                    }
                }
            }
        }
    }

    /** Retain only the last dismissed pair, encrypted and bound to this login. */
    suspend fun zoneDismissal(entry: StoredAccount): ZoneDismissalStorage = withContext(Dispatchers.IO) {
        val slot = byteArrayPreferencesKey("zone-dismissal:${requireNotNull(entry.slot)}")
        val active = byteArrayPreferencesKey("drafts:${entry.slot}")
        val binding = "${slot.name}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()
        val initial = context.session.data.first()[slot]?.let {
            try {
                val pair = JSONArray(String(unseal(it, binding), Charsets.UTF_8))
                ZoneSuggestion(ZoneId.of(pair.getString(0)), ZoneId.of(pair.getString(1)))
            } catch (_: Exception) { null }
        }
        ZoneDismissalStorage(initial) { dismissed ->
            withContext(Dispatchers.IO) {
                val pair = JSONArray().put(dismissed.profile.id).put(dismissed.device.id)
                val bytes = seal(keyStore().getKey(ALIAS, null) as SecretKey, pair.toString().toByteArray(), binding)
                context.session.edit { if (it.contains(active)) it[slot] = bytes }
                Unit
            }
        }
    }

    suspend fun viewPins(entry: StoredAccount): ViewPinStorage = withContext(Dispatchers.IO) {
        val records = ViewPinRecords(requireNotNull(entry.slot), requireNotNull(entry.id)) {
            keyStore().getKey(ALIAS, null) as SecretKey
        }
        val data = context.session.data.first()
        val initial = try { records.read(data) } catch (_: Exception) { null }
        ViewPinStorage(initial) { views ->
            withContext(Dispatchers.IO) {
                val value = records.encode(views)
                context.session.edit { records.write(it, value) }
                Unit
            }
        }
    }

    suspend fun forgetFeed(entry: StoredAccount) {
        context.session.edit { it.remove(byteArrayPreferencesKey("place:${requireNotNull(entry.slot)}")) }
    }

    suspend fun feed(entry: StoredAccount): FeedStorage = withContext(Dispatchers.IO) {
        val slot = byteArrayPreferencesKey("place:${requireNotNull(entry.slot)}")
        val active = byteArrayPreferencesKey("drafts:${entry.slot}")
        val binding = "${slot.name}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()
        val initial = context.session.data.first()[slot]?.let {
            try { FeedRecord.decode(unseal(it, binding)) } catch (_: Exception) { null }
        }
        FeedStorage(initial) { place ->
            withContext(Dispatchers.IO) {
                val value = place?.let(FeedRecord::encode)?.let { seal(keyStore().getKey(ALIAS, null) as SecretKey, it, binding) }
                context.session.edit {
                    if (it.contains(active)) {
                        if (value == null) it.remove(slot) else it[slot] = value
                    }
                }
                Unit
            }
        }
    }

    // Older copies had a fixed 75-message window and no separate size preference.
    private fun offlineSize(limit: Int?) = OfflineSize.entries.find { it.limit == limit } ?: OfflineSize.Small

    /** Keep binary data out of DataStore: a bookmark or draft write must not rewrite megabytes. */
    fun offlineFiles(entry: StoredAccount): OfflineFiles {
        val slot = requireNotNull(entry.slot)
        val active = byteArrayPreferencesKey("drafts:$slot")
        val directory = File(offlineRoot, slot.toString())
        fun binding(blob: OfflineBlob) = "file:$slot\n${entry.account.origin}\n${requireNotNull(entry.userId)}\n${blob.id}\n${blob.size}".toByteArray()
        return object : OfflineFiles {
            override suspend fun put(blob: OfflineBlob, bytes: ByteArray) = withContext(Dispatchers.IO) {
                require(bytes.size == blob.size && context.session.data.first().contains(active))
                val value = seal(keyStore().getKey(ALIAS, null) as SecretKey, bytes, binding(blob))
                val file = File(directory, blob.id.toString())
                directory.mkdirs()
                // The new UUID is unreachable until the encrypted manifest commits.
                check(file.createNewFile())
                try {
                    file.outputStream().use { it.write(value); it.fd.sync() }
                    check(context.session.data.first().contains(active))
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
            }

            override suspend fun read(blob: OfflineBlob) = withContext(Dispatchers.IO) {
                val file = File(directory, blob.id.toString())
                require(file.length() == blob.size + 28L && context.session.data.first().contains(active))
                unseal(file.readBytes(), binding(blob)).also { require(it.size == blob.size) }
            }

            override suspend fun retain(ids: Set<UUID>) = withContext(Dispatchers.IO) {
                val names = ids.mapTo(mutableSetOf()) { it.toString() }
                directory.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
                if (ids.isEmpty()) directory.delete()
                Unit
            }
        }
    }

    // Absent: disabled. Empty: enabled but awaiting a fresh, authorized Recent page.
    suspend fun offline(entry: StoredAccount): OfflineStorage = withContext(Dispatchers.IO) {
        val slot = byteArrayPreferencesKey("recent:${requireNotNull(entry.slot)}")
        val active = byteArrayPreferencesKey("drafts:${entry.slot}")
        val binding = "${slot.name}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()
        val sizeKey = intPreferencesKey("recent-size:${entry.slot}")
        val saved = context.session.data.first()
        val files = offlineFiles(entry)
        val hasFiles = File(offlineRoot, entry.slot.toString()).isDirectory
        OfflineStorage(offlineSize(saved[sizeKey]).takeIf { saved.contains(slot) }, restore = { cached(entry) },
            files = files, hasFiles = hasFiles) { size, copy ->
            withContext(Dispatchers.IO) {
                val value = if (copy == null) byteArrayOf() else {
                    val key = keyStore().getKey(ALIAS, null) as SecretKey
                    seal(key, OfflineRecords.encode(copy), binding)
                }
                context.session.edit { data ->
                    if (data.contains(active)) {
                        if (size == null) {
                            data.remove(slot)
                            data.remove(sizeKey)
                        } else {
                            data[slot] = value
                            data[sizeKey] = size.limit
                        }
                    }
                }
                Unit
            }
        }
    }

    suspend fun cached(entry: StoredAccount): OfflineCopy? = withContext(Dispatchers.IO) {
        val slot = byteArrayPreferencesKey("recent:${requireNotNull(entry.slot)}")
        val saved = context.session.data.first()
        val bytes = saved[slot]?.takeIf { it.isNotEmpty() } ?: return@withContext null
        val size = offlineSize(saved[intPreferencesKey("recent-size:${entry.slot}")])
        val binding = "${slot.name}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()
        val copy = try { OfflineRecords.decode(unseal(bytes, binding), size, Person(requireNotNull(entry.userId), "")) }
            catch (_: Exception) { null }
        if (copy != null && copy.available(System.currentTimeMillis() / 1000)) return@withContext copy
        context.session.edit {
            if (it[slot].contentEquals(bytes)) {
                it[slot] = byteArrayOf()
                File(offlineRoot, entry.slot.toString()).deleteRecursively()
            }
        }
        null
    }

    suspend fun hasAlerts() = context.session.data.first().asMap().keys.any { it.name.startsWith("alerts:") }

    // Separate from the cursor: enabling or stopping the listener must never reset
    // delivery history, and a periodic write must never restore a withdrawn opt-in.
    private fun directBinding(entry: StoredAccount) =
        "direct:${requireNotNull(entry.slot)}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()

    suspend fun enableDirect(entry: StoredAccount) = withContext(Dispatchers.IO) {
        val bytes = seal(keyStore().getKey(ALIAS, null) as SecretKey, byteArrayOf(1), directBinding(entry))
        context.session.edit {
            check(it.contains(byteArrayPreferencesKey("alerts:${entry.slot}")))
            it[byteArrayPreferencesKey("direct:${entry.slot}")] = bytes
        }
        Unit
    }

    suspend fun directAccounts(only: UUID? = null): List<StoredAccount> = withContext(Dispatchers.IO) {
        val data = context.session.data.first()
        if (data.asMap().keys.none { it.name.startsWith("direct:") }) return@withContext emptyList()
        load().filter { entry ->
            val slot = entry.slot ?: return@filter false
            if (only != null && slot != only) return@filter false
            val bytes = data[byteArrayPreferencesKey("direct:$slot")] ?: return@filter false
            if (!data.contains(byteArrayPreferencesKey("alerts:$slot"))) return@filter false
            try { unseal(bytes, directBinding(entry)).contentEquals(byteArrayOf(1)) }
            catch (_: Exception) { false }
        }
    }

    suspend fun disableDirect(slot: UUID?) {
        context.session.edit { data ->
            if (slot != null) data.remove(byteArrayPreferencesKey("direct:$slot"))
            else data.asMap().keys.filter { it.name.startsWith("direct:") }.forEach { data.remove(it) }
        }
    }

    suspend fun hasPush() = context.session.data.first().asMap().keys.any { it.name.startsWith("push:") }

    // Independent of the push registration and periodic cursor, including while both are off.
    private fun detailsBinding(entry: StoredAccount) =
        "alert-details:${requireNotNull(entry.slot)}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()

    suspend fun alertDetails(entry: StoredAccount): AlertDetails = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[byteArrayPreferencesKey("alert-details:${entry.slot}")]
            ?: return@withContext AlertDetails()
        try {
            decodeAlertDetails(unseal(bytes, detailsBinding(entry)))
        } catch (_: Exception) { AlertDetails() }
    }

    suspend fun saveAlertDetails(entry: StoredAccount, details: AlertDetails) = withContext(Dispatchers.IO) {
        val key = byteArrayPreferencesKey("alert-details:${requireNotNull(entry.slot)}")
        val bytes = seal(keyStore().getKey(ALIAS, null) as SecretKey, details.encode(), detailsBinding(entry))
        context.session.edit {
            check(it.contains(byteArrayPreferencesKey("drafts:${entry.slot}")))
            it[key] = bytes
        }
        Unit
    }

    private fun pushBinding(entry: StoredAccount) =
        "push:${requireNotNull(entry.slot)}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()

    suspend fun push(entry: StoredAccount): PushRecord? = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[byteArrayPreferencesKey("push:${entry.slot}")] ?: return@withContext null
        val plain = unseal(bytes, pushBinding(entry))
        try { PushRecord.decode(plain) } finally { plain.fill(0) }
    }

    suspend fun savePush(entry: StoredAccount, record: PushRecord?) = withContext(Dispatchers.IO) {
        val key = byteArrayPreferencesKey("push:${requireNotNull(entry.slot)}")
        val bytes = record?.encode()?.let {
            try { seal(keyStore().getKey(ALIAS, null) as SecretKey, it, pushBinding(entry)) } finally { it.fill(0) }
        }
        context.session.edit {
            check(it.contains(byteArrayPreferencesKey("drafts:${entry.slot}")))
            if (bytes == null) it.remove(key) else it[key] = bytes
        }
        Unit
    }

    private fun alertBinding(entry: StoredAccount) =
        "alerts:${requireNotNull(entry.slot)}\n${entry.account.origin}\n${requireNotNull(entry.userId)}".toByteArray()

    suspend fun alerts(entry: StoredAccount): AlertRecord? = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[byteArrayPreferencesKey("alerts:${entry.slot}")] ?: return@withContext null
        AlertRecord.decode(unseal(bytes, alertBinding(entry)))
    }

    suspend fun saveAlerts(entry: StoredAccount, record: AlertRecord?) = withContext(Dispatchers.IO) {
        val key = byteArrayPreferencesKey("alerts:${requireNotNull(entry.slot)}")
        val bytes = record?.let { seal(keyStore().getKey(ALIAS, null) as SecretKey, it.encode(), alertBinding(entry)) }
        context.session.edit {
            check(it.contains(byteArrayPreferencesKey("drafts:${entry.slot}")))
            if (bytes == null) {
                it.remove(key)
                it.remove(byteArrayPreferencesKey("direct:${entry.slot}"))
            } else it[key] = bytes
        }
        Unit
    }

    suspend fun load(): List<StoredAccount> = withContext(Dispatchers.IO) {
        val bytes = context.session.data.first()[encrypted] ?: return@withContext emptyList()
        val values = JSONArray(String(unseal(bytes), Charsets.UTF_8))
        fun account(row: JSONArray) = Account.create(row.getString(0), row.getString(1), row.getString(2))
        // The original vault stored just [origin, email, key]. Bind it to the verified user on restore.
        if (values.get(0) is String) return@withContext listOf(StoredAccount(account(values), null))
        List(values.length()) { index ->
            val row = values.getJSONArray(index)
            StoredAccount(account(row), row.getLong(3), if (row.length() > 4) UUID.fromString(row.getString(4)) else null)
        }
    }
}
