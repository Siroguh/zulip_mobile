package chat.zurill.android.account

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import chat.zurill.core.ReadPolicyStorage
import chat.zurill.core.Landing
import chat.zurill.core.MessageTypography
import chat.zurill.core.ReadingOptions
import chat.zurill.core.Setting
import kotlinx.coroutines.flow.first

private val Context.device by preferencesDataStore("device")

internal class DevicePreferences(private val context: Context) : ReadPolicyStorage {
    private val read = intPreferencesKey("read_on_scroll")
    private val landing = intPreferencesKey("feed_landing")
    private val theme = intPreferencesKey("color_theme")
    private val messageSize = intPreferencesKey("message_size_percent")
    private val messageSpacing = intPreferencesKey("message_spacing_percent")
    private val inAppBrowser = booleanPreferencesKey("in_app_browser")
    private val autoplayImages = booleanPreferencesKey("autoplay_images")

    private fun alertsKey(demo: Boolean) = longPreferencesKey(if (LOCAL_WORKSPACES && demo) "demo_alerts_since" else "alerts_since")

    /** Null while paused, zero before the first pause, otherwise the resume time in milliseconds. */
    suspend fun alertsSince(demo: Boolean = false): Long? =
        (context.device.data.first()[alertsKey(demo)] ?: 0L).takeIf { it >= 0 }

    suspend fun pauseAlerts(demo: Boolean, paused: Boolean) {
        context.device.edit { it[alertsKey(demo)] = if (paused) -1L else System.currentTimeMillis() }
    }

    private fun guideKey(demo: Boolean) = booleanPreferencesKey(if (LOCAL_WORKSPACES && demo) "demo_guide_dismissed" else "guide_dismissed")

    suspend fun showGuide(demo: Boolean) = context.device.data.first()[guideKey(demo)] != true

    suspend fun dismissGuide(demo: Boolean) {
        context.device.edit { it[guideKey(demo)] = true }
    }

    override suspend fun load(): ReadingOptions {
        val values = context.device.data.first()
        val code = values[read] ?: Setting.Read.Always.code
        return ReadingOptions(Setting.Read.entries.find { it.code == code } ?: Setting.Read.Never,
            Landing.entries.find { it.code == values[landing] } ?: Landing.Newest,
            Setting.Theme.entries.find { it.code == values[theme] } ?: Setting.Theme.System,
            inAppBrowser = values[inAppBrowser] == true, autoplayImages = values[autoplayImages] == true,
            messageTypography = MessageTypography.restore(values[messageSize], values[messageSpacing]))
    }

    override suspend fun save(options: ReadingOptions) {
        context.device.edit {
            it[read] = options.policy.code
            it[landing] = options.landing.code
            it[theme] = options.theme.code
            it[messageSize] = options.messageTypography.size
            it[messageSpacing] = options.messageTypography.spacing
            it[inAppBrowser] = options.inAppBrowser
            it[autoplayImages] = options.autoplayImages
        }
    }
}
