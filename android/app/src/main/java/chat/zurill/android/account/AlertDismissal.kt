package chat.zurill.android.account

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.*
import java.util.UUID

/** Swiping a notification revokes its local tap without marking anything read. */
class AlertDismissal : BroadcastReceiver() {
    companion object {
        const val CHILD = "chat.zurill.android.DISMISS_ALERT"
        const val GROUP = "chat.zurill.android.DISMISS_GROUP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CHILD && intent.action != GROUP) return
        val token = runCatching { UUID.fromString(intent.identifier ?: return) }.getOrNull() ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeout(7000) { AndroidAlerts(context.applicationContext).consume(token, dismissGroup = intent.action == GROUP) }
            } catch (_: Exception) { /* No retry or logging of intent data. */ }
            finally { pending.finish() }
        }
    }
}
