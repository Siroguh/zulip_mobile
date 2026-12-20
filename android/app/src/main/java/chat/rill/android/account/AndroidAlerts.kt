package chat.rill.android.account

import android.Manifest
import android.app.*
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import chat.rill.android.MainActivity
import chat.rill.android.R
import chat.rill.core.*
import chat.rill.server.Zulip
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal class AndroidAlerts(private val context: Context) {
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private val vault = AccountVault(context)

    companion object {
        const val ACTION = "chat.rill.android.OPEN_ALERT"
        const val CHANNEL = "direct-and-mentions"
        private const val JOB = 7341
        private const val MESSAGE = 1
        private val writes = Mutex()
    }

    fun channel() {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.alert_channel),
            NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun allowed() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun schedule() {
        if (jobs.getPendingJob(JOB) != null) return
        val job = JobInfo.Builder(JOB, ComponentName(context, AlertJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(15 * 60_000L).build()
        check(jobs.schedule(job) == JobScheduler.RESULT_SUCCESS)
    }

    private fun post(tag: String, record: AlertRecord?) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !allowed())
            throw ChatFailure(Problem.Forbidden)
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        val title = when {
            record == null -> R.string.alert_sample
            record.cursor.target?.participants != null -> R.string.alert_dm
            else -> R.string.alert_mention
        }
        // Only a random, revocable reference leaves private storage. No account or message data in intents.
        if (record != null) intent.setAction(ACTION).setIdentifier(record.token.toString())
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val notification = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ms_chat_bubble)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(if (record == null) R.string.alert_sample_text else R.string.alert_open))
            .setCategory(Notification.CATEGORY_MESSAGE).setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(if (record == null) 60_000L else 86_400_000L).build()
        manager.notify(tag, MESSAGE, notification)
    }

    fun sample() = post("sample", null)

    suspend fun restore() = writes.withLock {
        if (vault.hasAlerts()) schedule() else if (jobs.getPendingJob(JOB) != null) jobs.cancel(JOB)
    }

    suspend fun removed(slots: List<UUID>) = writes.withLock {
        for (slot in slots) manager.cancel(slot.toString(), MESSAGE)
        if (!vault.hasAlerts()) jobs.cancel(JOB)
    }

    suspend fun perform(slot: UUID, action: AlertAction): Long? {
        val entry = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
        if (action == AlertAction.Disable) return writes.withLock {
            vault.saveAlerts(entry, null)
            manager.cancel(slot.toString(), MESSAGE)
            if (!vault.hasAlerts()) jobs.cancel(JOB)
            null
        }
        val before = vault.alerts(entry)
        if (action == AlertAction.Load || action == AlertAction.Enable && before != null) return before?.checked
        if (action == AlertAction.Check && before == null) return null
        if (!allowed()) throw ChatFailure(Problem.Forbidden)
        val cursor = withContext(Dispatchers.IO) {
            Zulip().backgroundAlerts(entry.account, requireNotNull(entry.userId), before?.cursor)
        }
        return writes.withLock {
            val current = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
            if (current.account.key != entry.account.key) throw ChatFailure(Problem.Credentials)
            val saved = vault.alerts(current)
            if (saved != before) return@withLock saved?.checked
            if (!allowed()) throw ChatFailure(Problem.Forbidden)
            val changed = before?.cursor?.target != cursor.target
            val now = System.currentTimeMillis()
            val next = if (before == null || changed) AlertRecord(cursor, now) else before.copy(cursor = cursor, checked = now)
            schedule()
            // Once the token is durable, finish publishing even if Android stops the job.
            withContext(NonCancellable) {
                vault.saveAlerts(current, next)
                if (changed) try {
                    if (cursor.target == null) manager.cancel(slot.toString(), MESSAGE)
                    else post(slot.toString(), next)
                } catch (e: Exception) {
                    // A permission change or failed post must not silently advance the cursor.
                    vault.saveAlerts(current, before)
                    throw e
                }
            }
            now
        }
    }

    suspend fun consume(token: UUID): Pair<UUID, AlertTarget>? = writes.withLock {
        for (entry in vault.load()) {
            val record = vault.alerts(entry)?.takeIf { it.token == token } ?: continue
            val target = record.cursor.target ?: continue
            vault.saveAlerts(entry, AlertRecord(record.cursor.copy(target = null), record.checked))
            return@withLock requireNotNull(entry.slot) to target
        }
        null
    }
}
