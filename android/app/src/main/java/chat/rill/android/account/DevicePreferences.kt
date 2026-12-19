package chat.rill.android.account

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import chat.rill.core.ReadPolicyStorage
import chat.rill.core.Setting
import kotlinx.coroutines.flow.first

private val Context.device by preferencesDataStore("device")

internal class DevicePreferences(private val context: Context) : ReadPolicyStorage {
    private val read = intPreferencesKey("read_on_scroll")

    override suspend fun load(): Setting.Read {
        val code = context.device.data.first()[read] ?: return Setting.Read.Always
        return Setting.Read.entries.find { it.code == code } ?: Setting.Read.Never
    }

    override suspend fun save(policy: Setting.Read) {
        context.device.edit { it[read] = policy.code }
    }
}
