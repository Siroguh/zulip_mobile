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
import chat.rill.server.PushPayload
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal class AndroidAlerts(private val context: Context) {
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private val vault = AccountVault(context)
    private val device = DevicePreferences(context)

    companion object {
        const val ACTION = "chat.rill.android.OPEN_ALERT"
        const val CHANNEL = "direct-and-mentions"
        private const val JOB = 7341
        private const val MESSAGE = 1
        internal val writes = Mutex()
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

    private fun post(tag: String, record: AlertRecord?, sampleChannel: Boolean = false) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !allowed())
            throw ChatFailure(Problem.Forbidden)
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        val title = when {
            sampleChannel -> R.string.alert_channel_sample
            record == null -> R.string.alert_sample
            record.cursor.target?.participants != null -> R.string.alert_dm
            record.cursor.target?.channel == true -> R.string.alert_activity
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

    private fun sampleTag(demo: Boolean) = if (demo) "demo-sample" else "sample"

    suspend fun sample(channel: Boolean, demo: Boolean) = writes.withLock {
        if (device.alertsSince(demo) == null) return@withLock false
        if (demo) try {
            check(withContext(Dispatchers.IO) { PushCrypto.android.demo(System.currentTimeMillis() / 1000) })
        } catch (_: LinkageError) { throw ChatFailure(Problem.Server) }
        post(sampleTag(demo), null, channel)
        true
    }

    fun pauseControl(scope: CoroutineScope, demo: Boolean) = AlertPause(scope, { device.alertsSince(demo) == null }) { paused ->
        writes.withLock {
            if (paused) {
                manager.cancel(sampleTag(demo), MESSAGE)
                if (!demo) clearMessages()
            }
            device.pauseAlerts(demo, paused)
        }
    }

    private fun clearMessages() {
        for (notice in manager.activeNotifications) {
            if (notice.id == MESSAGE && notice.notification.channelId == CHANNEL && notice.tag != sampleTag(true))
                manager.cancel(notice.tag, MESSAGE)
        }
    }

    suspend fun paused() = device.alertsSince() == null

    suspend fun restore() = writes.withLock {
        if (paused()) clearMessages()
        if (vault.hasAlerts()) schedule() else if (jobs.getPendingJob(JOB) != null) jobs.cancel(JOB)
    }

    suspend fun removed(slots: List<UUID>) = writes.withLock {
        for (slot in slots) {
            manager.cancel(slot.toString(), MESSAGE)
            manager.cancel("test:$slot", MESSAGE)
        }
        if (!vault.hasAlerts()) jobs.cancel(JOB)
    }

    suspend fun perform(slot: UUID, action: AlertAction): AlertSettings {
        val entry = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
        if (action is AlertAction.Instant) {
            val issue = try {
                PushSync(context).update(slot, action)
                null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { (e as? ChatFailure)?.problem ?: Problem.Storage }
            val current = perform(slot, AlertAction.Load)
            return current.copy(problem = issue, registrationRemoved = issue == null &&
                action is AlertAction.CheckRegistration && current.instant == null)
        }
        val instant = vault.push(entry)?.settings
        return background(entry, slot, action).copy(instant = instant)
    }

    private suspend fun background(entry: StoredAccount, slot: UUID, action: AlertAction): AlertSettings {
        if (action == AlertAction.Disable) return writes.withLock {
            vault.saveAlerts(entry, null)
            manager.cancel(slot.toString(), MESSAGE)
            if (!vault.hasAlerts()) jobs.cancel(JOB)
            AlertSettings()
        }
        val before = vault.alerts(entry)
        if (action == AlertAction.Load || action is AlertAction.Configure && before?.scope == action.scope)
            return before?.settings() ?: AlertSettings()
        if (action == AlertAction.Check && before == null) return AlertSettings()
        val since = device.alertsSince() ?: return before?.settings() ?: AlertSettings()
        if (!allowed()) throw ChatFailure(Problem.Forbidden)
        val scope = (action as? AlertAction.Configure)?.scope ?: requireNotNull(before).scope
        // A scope change starts now, even on servers without max_message_id. Old unread
        // channel messages must not become new notifications when the option is checked.
        val cursor = withContext(Dispatchers.IO) {
            val check = before.takeIf { action == AlertAction.Check }
            Zulip().backgroundAlerts(entry.account, requireNotNull(entry.userId), check?.forCheck(since), scope,
                resumedAt = if (check != null && check.resumedAt != since) since / 1000 else null)
        }
        return writes.withLock {
            val current = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
            if (current.account.key != entry.account.key) throw ChatFailure(Problem.Credentials)
            if (vault.push(current)?.keys?.isNotEmpty() == true) throw ChatFailure(Problem.Forbidden)
            val saved = vault.alerts(current)
            // A pause, even one already lifted, supersedes an in-flight check.
            if (saved != before || device.alertsSince() != since) return@withLock saved?.settings() ?: AlertSettings()
            if (!allowed()) throw ChatFailure(Problem.Forbidden)
            val changed = before?.cursor?.target != cursor.target
            val now = System.currentTimeMillis()
            val next = if (before == null || changed || before.scope != scope || before.resumedAt != since)
                AlertRecord(cursor, now, scope = scope, resumedAt = since)
                else before.copy(cursor = cursor, checked = now)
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
            next.settings()
        }
    }

    suspend fun stopPush(entry: StoredAccount, record: PushRecord?) = writes.withLock {
        vault.savePush(entry, record)
        manager.cancel(entry.slot.toString(), MESSAGE)
        manager.cancel("test:${entry.slot}", MESSAGE)
    }

    suspend fun receive(data: Map<String, String>) = writes.withLock {
        val since = device.alertsSince() ?: return@withLock
        val key = data["push_key_id"]?.toLongOrNull() ?: return@withLock
        for (entry in vault.load()) {
            val record = vault.push(entry) ?: continue
            if (record.keys.none { it.id == key }) continue
            val payload = PushPayload.open(data, requireNotNull(entry.id)) { id, box ->
                PushCrypto.android.open(record.keys, id, box)
            } ?: continue
            val next = record.apply(payload, since, System.currentTimeMillis() / 1000)
            if (next === record) return@withLock
            val tag = requireNotNull(entry.slot).toString()
            vault.savePush(entry, next)
            when (payload) {
                is PushPayload.Remove -> if (next.alert !== record.alert) manager.cancel(tag, MESSAGE)
                is PushPayload.Test -> if (allowed()) post("test:$tag", null)
                is PushPayload.Message -> if (allowed()) post(tag, requireNotNull(next.alert))
            }
            return@withLock
        }
    }

    suspend fun consume(token: UUID): Pair<UUID, AlertTarget>? = writes.withLock {
        val since = device.alertsSince() ?: return@withLock null
        for (entry in vault.load()) {
            val push = vault.push(entry)
            val delivered = push?.alert
            if (delivered != null && delivered.token == token && delivered.resumedAt == since) {
                val target = delivered.cursor.target ?: continue
                vault.savePush(entry, push.copy(alert = delivered.consumed()))
                return@withLock requireNotNull(entry.slot) to target
            }
            val record = vault.alerts(entry)?.takeIf { it.token == token && it.resumedAt == since } ?: continue
            val target = record.cursor.target ?: continue
            vault.saveAlerts(entry, record.consumed())
            return@withLock requireNotNull(entry.slot) to target
        }
        null
    }
}
