package chat.zurill.android.account

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import chat.zurill.android.R
import java.util.UUID

internal enum class AlertSound {
    Blocked, Silent, Default, Custom;

    companion object {
        fun of(importance: Int, hasSound: Boolean, systemDefault: Boolean) = when {
            importance == NotificationManager.IMPORTANCE_NONE -> Blocked
            importance < NotificationManager.IMPORTANCE_DEFAULT || !hasSound -> Silent
            systemDefault -> Default
            else -> Custom
        }
    }
}

/** A null ID opens app permissions. A blocked channel must never fall back to another channel. */
internal data class AlertRoute(val id: String?, val sound: AlertSound) {
    val allowed get() = id != null && sound != AlertSound.Blocked
}

// Slots are random per login, stable across account switches and independent of credentials.
internal class AlertChannel(val slot: UUID, val demo: Boolean = false) {
    val id = (if (demo) LOCAL else ACCOUNT) + slot
    val code = slot.toString().take(6)
    val sample = if (LOCAL_WORKSPACES && demo) LOCAL_SAMPLE else "$slot:sample"

    fun route(appEnabled: Boolean, shared: AlertSound?, own: AlertSound?): AlertRoute = when {
        !appEnabled -> AlertRoute(null, AlertSound.Blocked)
        shared == AlertSound.Blocked -> AlertRoute(SHARED, AlertSound.Blocked)
        own != null -> AlertRoute(id, own)
        // Existing opt-ins can still receive alerts before the first visit to settings after upgrading.
        !demo && shared != null -> AlertRoute(SHARED, shared)
        else -> AlertRoute(null, AlertSound.Blocked)
    }

    companion object {
        const val SHARED = "direct-and-mentions"
        const val LOCAL_SAMPLE = "demo-sample"
        private const val ACCOUNT = "messages:"
        private const val LOCAL = "local-messages:"

        fun shouldClear(id: String?, tag: String, slot: UUID?): Boolean {
            if (id != SHARED && id?.startsWith(ACCOUNT) != true) return false
            if (LOCAL_WORKSPACES && tag == LOCAL_SAMPLE) return false
            return slot == null || tag == slot.toString() || tag.startsWith("$slot:") || tag == "test:$slot"
        }

        fun obsolete(id: String, retained: Set<String>) = id.startsWith(LOCAL) || id.startsWith(ACCOUNT) && id !in retained
    }
}

internal class AlertChannels(private val context: Context, private val manager: NotificationManager) {
    private fun NotificationChannel.soundChoice() = AlertSound.of(importance, sound != null, sound == Settings.System.DEFAULT_NOTIFICATION_URI)

    fun read(channel: AlertChannel): AlertRoute = channel.route(manager.areNotificationsEnabled(),
        manager.getNotificationChannel(AlertChannel.SHARED)?.soundChoice(),
        manager.getNotificationChannel(channel.id)?.soundChoice())

    /** Android owns the sound for the lifetime of the channel. Only initialize it once, carrying
     * forward existing restrictions. Never request a DND exception or copy a private tone to the demo. */
    fun prepare(channel: AlertChannel): AlertRoute {
        val shared = manager.getNotificationChannel(AlertChannel.SHARED)
        var current = manager.getNotificationChannel(channel.id)
        val name = context.getString(R.string.alert_account_channel, channel.code)
        if (current != null) {
            if (current.name.toString() != name) {
                current.name = name
                manager.createNotificationChannel(current)
            }
        } else if (shared?.soundChoice() != AlertSound.Blocked) {
            val created = NotificationChannel(channel.id, name, shared?.importance ?: NotificationManager.IMPORTANCE_DEFAULT)
            if (shared != null && !channel.demo) {
                created.setSound(shared.sound, shared.audioAttributes)
                created.setShowBadge(shared.canShowBadge())
                created.enableLights(shared.shouldShowLights())
                created.lightColor = shared.lightColor
                if (Build.VERSION.SDK_INT >= 35) created.vibrationEffect = shared.vibrationEffect
                else created.vibrationPattern = shared.vibrationPattern
                created.enableVibration(shared.shouldVibrate())
            } else if (shared?.soundChoice() == AlertSound.Silent) created.setSound(null, created.audioAttributes)
            manager.createNotificationChannel(created)
            current = checkNotNull(manager.getNotificationChannel(channel.id))
        }
        return channel.route(manager.areNotificationsEnabled(), shared?.soundChoice(), current?.soundChoice())
    }
}
