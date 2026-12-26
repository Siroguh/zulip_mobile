package chat.zurill.android.account

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.widget.Toast
import chat.zurill.android.R
import chat.zurill.core.AlertCommand
import kotlinx.coroutines.*
import java.util.UUID

internal fun Context.unlocked() = getSystemService(KeyguardManager::class.java)?.let {
    !it.isDeviceLocked && !it.isKeyguardLocked
} == true

class AlertCommandReceiver : BroadcastReceiver() {
    companion object {
        private const val REPLY = "chat.zurill.android.REPLY_ALERT"
        private const val READ = "chat.zurill.android.READ_ALERT"
        private const val INPUT = "reply"

        fun action(context: Context, token: UUID, reply: Boolean): Notification.Action {
            val intent = Intent(context, AlertCommandReceiver::class.java).setIdentifier(token.toString())
                .setAction(if (reply) REPLY else READ)
            // Only the explicit reply intent accepts Android's RemoteInput clip.
            val mutable = if (reply) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
            val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
            val label = context.getString(if (reply) R.string.reply else R.string.mark_read)
            val icon = Icon.createWithResource(context, if (reply) R.drawable.ms_chat_bubble else R.drawable.ms_inbox)
            val builder = Notification.Action.Builder(icon, label, pending).setAuthenticationRequired(true)
                .setSemanticAction(if (reply) Notification.Action.SEMANTIC_ACTION_REPLY else Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setAllowGeneratedReplies(false)
            if (reply) builder.addRemoteInput(RemoteInput.Builder(INPUT).setLabel(label).build())
            return builder.build()
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!context.unlocked()) return
        val token = runCatching { UUID.fromString(intent.identifier ?: return) }.getOrNull() ?: return
        val command = when (intent.action) {
            READ -> AlertCommand.Read
            REPLY -> {
                val text = runCatching { RemoteInput.getResultsFromIntent(intent)?.getCharSequence(INPUT)?.toString() }.getOrNull()
                AlertCommand.Reply(text.orEmpty())
            }
            else -> return
        }
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val status = try {
                    // Leave room for non-cancellable queue cleanup within the broadcast deadline.
                    withTimeout(6000) { AndroidAlerts(app).act(token, command) }
                    if (command == AlertCommand.Read) R.string.alert_read_done else R.string.alert_reply_sent
                } catch (_: Exception) {
                    if (command == AlertCommand.Read) R.string.alert_read_failed else R.string.alert_reply_failed
                }
                if (app.unlocked()) Toast.makeText(app, status, Toast.LENGTH_LONG).show()
            } finally { pending.finish() }
        }
    }
}
