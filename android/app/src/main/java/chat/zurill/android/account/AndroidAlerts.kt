package chat.zurill.android.account

import android.Manifest
import android.app.*
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import chat.zurill.android.MainActivity
import chat.zurill.android.R
import chat.zurill.core.*
import chat.zurill.server.Zulip
import chat.zurill.server.PushPayload
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** A new event can arrive just after the periodic unread snapshot. Queue its check
 * behind that snapshot's commit, without blocking other accounts or local writes. */
internal class AlertChecks {
    private class Pending(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val pending = mutableMapOf<UUID, Pending>()

    suspend fun <T> run(slot: UUID, check: suspend () -> T): T {
        val entry = synchronized(pending) { pending.getOrPut(slot) { Pending() }.also { it.users++ } }
        try { return entry.mutex.withLock { check() } }
        finally { synchronized(pending) { if (--entry.users == 0) pending.remove(slot) } }
    }
}

internal class AndroidAlerts(private val context: Context) {
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    val channels = AlertChannels(context, manager)
    private val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private val vault = AccountVault(context)
    private val device = DevicePreferences(context)
    private val backgroundApi by lazy { Zulip() }

    companion object {
        const val ACTION = "chat.zurill.android.OPEN_ALERT"
        private const val JOB = 7341
        private const val MESSAGE = 1
        private const val SUMMARY = 2
        private val checks = AlertChecks()
        internal val writes = Mutex()
        internal val changed = MutableSharedFlow<UUID>(extraBufferCapacity = AlertRecord.LIMIT)
    }

    fun allowed(slot: UUID) = channels.read(AlertChannel(slot)).allowed

    private fun schedule() {
        if (jobs.getPendingJob(JOB) != null) return
        val job = JobInfo.Builder(JOB, ComponentName(context, AlertJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(15 * 60_000L).build()
        check(jobs.schedule(job) == JobScheduler.RESULT_SUCCESS)
    }

    private fun post(channel: AlertChannel, tag: String, notice: AlertNotice?, details: AlertDetails,
                     sampleChannel: Boolean = false, group: String? = null,
                     summary: Boolean = false, silent: Boolean = false, timeout: Long = 60_000L,
                     preview: AlertPreview? = null) {
        val route = channels.read(channel)
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !route.allowed)
            throw ChatFailure(Problem.Forbidden)
        val channelId = requireNotNull(route.id)
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        val title = when {
            sampleChannel -> R.string.alert_channel_sample
            notice == null -> R.string.alert_sample
            notice.target.participants != null -> R.string.alert_dm
            notice.target.channel -> R.string.alert_activity
            else -> R.string.alert_mention
        }
        // Only a random, revocable reference leaves private storage. No account or message data in intents.
        val token = if (summary) requireNotNull(notice?.summaryToken) else notice?.token
        if (token != null) intent.setAction(ACTION).setIdentifier(token.toString())
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        val open = PendingIntent.getActivity(context, 0, intent, flags)
        val genericTitle = context.getString(title)
        val genericText = context.getString(when {
            notice == null -> R.string.alert_sample_text
            summary -> R.string.alert_open
            else -> R.string.alert_open_message
        })
        // Build the public version separately so it can never inherit private
        // extras, contextual actions, a reply input or a conversation identifier.
        val redacted = Notification.Builder(context, channelId).setSmallIcon(R.drawable.mark)
            .setContentTitle(context.getString(if (notice == null) R.string.alert_sample else R.string.alert_public))
            .setAllowSystemGeneratedContextualActions(false).build()
        val content = alertContent(genericTitle, genericText, preview, summary, context.unlocked(), details) { size ->
            if (size > 2) context.getString(R.string.alert_group_direct, size) else context.getString(R.string.alert_direct)
        }
        val notification = Notification.Builder(context, channelId).setSmallIcon(R.drawable.mark)
            .setContentTitle(if (notice == null && content.title != genericTitle)
                context.getString(R.string.alert_sample_title, content.title) else content.title)
            .setContentText(content.text).setPublicVersion(redacted).setAllowSystemGeneratedContextualActions(false)
            .setCategory(Notification.CATEGORY_MESSAGE).setVisibility(content.visibility)
            .setContentIntent(open).setAutoCancel(!summary).setTimeoutAfter(timeout)
        if (content.text != genericText) notification.setStyle(Notification.BigTextStyle().bigText(content.text))
        if (notice != null) {
            val dismiss = Intent(context, AlertDismissal::class.java).setIdentifier(token.toString())
                .setAction(if (summary) AlertDismissal.GROUP else AlertDismissal.CHILD)
            notification.setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismiss, flags))
                .setGroup(group).setGroupSummary(summary).setWhen(notice.posted).setOnlyAlertOnce(true)
                .setGroupAlertBehavior(if (silent && !summary) Notification.GROUP_ALERT_SUMMARY else Notification.GROUP_ALERT_CHILDREN)
            if (!summary && notice.actionable) notification
                .addAction(AlertCommandReceiver.action(context, notice.token, reply = true))
                .addAction(AlertCommandReceiver.action(context, notice.token, reply = false))
        }
        manager.notify(tag, if (summary) SUMMARY else MESSAGE, notification.build())
    }

    /** Cancelling a summary also cancels its children. Update it in place until the
     * last child is gone, even when the user has just opened the newest message. */
    private fun publish(slot: UUID, before: AlertRecord?, after: AlertRecord?, details: AlertDetails,
                        previews: Map<AlertTarget, AlertPreview> = emptyMap()) {
        val channel = AlertChannel(slot)
        val old = before?.notices.orEmpty()
        val next = after?.notices.orEmpty()
        val added = next.filter { notice -> old.none { it.token == notice.token } }
        val previous = old.associateBy { it.group }
        val groups = next.groupBy { it.group }
        val now = System.currentTimeMillis()
        for (notice in old) if (next.none { it.token == notice.token }) manager.cancel(notice.childTag(slot), MESSAGE)
        for ((key, notice) in previous) if (key != null && key !in groups) manager.cancel(notice.groupTag(slot), SUMMARY)
        for (notice in added.asReversed()) {
            val timeout = notice.remaining(now)
            if (timeout > 0) post(channel, notice.childTag(slot), notice, details, group = notice.groupTag(slot),
                silent = notice != added.last(), timeout = timeout, preview = previews[notice.target])
        }
        val visible by lazy { manager.activeNotifications.filter { it.id == MESSAGE }.mapTo(mutableSetOf()) { it.tag } }
        for ((key, members) in groups) {
            val newest = members.last()
            val group = newest.groupTag(slot) ?: continue // Legacy slot-only notification.
            // A swipe of the whole group can deliver its child delete intents first.
            if (members.none { it in added } && (previous[key] == newest || members.none { it.childTag(slot) in visible })) continue
            val timeout = members.maxOf { it.remaining(now) }
            if (timeout > 0 && allowed(slot)) post(channel, group, newest, details, group = group, summary = true, timeout = timeout)
        }
    }

    suspend fun sample(owner: AlertChannel, channel: Boolean, requested: AlertDetails, alerts: BackgroundAlerts?) = writes.withLock {
        if (device.alertsSince(owner.demo) == null) return@withLock false
        if (LOCAL_WORKSPACES && owner.demo) try {
            withContext(Dispatchers.IO) { verifyLocalPush() }
        } catch (_: LinkageError) { throw ChatFailure(Problem.Server) }
        // A permission prompt or another delivery can delay the sample past a privacy change.
        if (!owner.demo) {
            val entry = vault.load().singleOrNull { it.slot == owner.slot } ?: return@withLock false
            if (vault.alertDetails(entry) != requested) return@withLock false
        }
        val state = alerts?.state?.value
        if (state?.busy == true || state?.details != requested) return@withLock false
        val details = requested.forDelivery(context.unlocked())
        val preview = details.preview(context.getString(R.string.alert_sample_sender), context.getString(R.string.alert_sample_channel),
            context.getString(R.string.alert_sample_topic), if (channel) null else 2, context.getString(R.string.alert_sample_message))
        post(owner, owner.sample, null, details, channel, preview = preview)
        true
    }

    fun localControl(scope: CoroutineScope): BackgroundAlerts {
        var details = AlertDetails()
        return BackgroundAlerts(scope) { action ->
            writes.withLock {
                if (action is AlertAction.Details) {
                    if (LOCAL_WORKSPACES && action.details.hidesAnyOf(details)) manager.cancel(AlertChannel.LOCAL_SAMPLE, MESSAGE)
                    details = action.details
                }
                AlertSettings(details = details)
            }
        }
    }

    fun pauseControl(scope: CoroutineScope, demo: Boolean) = AlertPause(scope, { device.alertsSince(demo) == null }) { paused ->
        writes.withLock {
            if (paused) {
                if (LOCAL_WORKSPACES && demo) manager.cancel(AlertChannel.LOCAL_SAMPLE, MESSAGE) else clearMessages()
            }
            device.pauseAlerts(demo, paused)
            if (!demo) DirectAlerts.pause(context, paused)
        }
    }

    private fun clearMessages(slot: UUID? = null) {
        for (notice in manager.activeNotifications) {
            val tag = notice.tag ?: continue
            if (AlertChannel.shouldClear(notice.notification.channelId, tag, slot))
                manager.cancel(tag, notice.id)
        }
    }

    suspend fun paused() = device.alertsSince() == null

    suspend fun restore(slots: List<UUID>) = writes.withLock {
        if (paused()) clearMessages()
        if (vault.hasAlerts()) schedule() else if (jobs.getPendingJob(JOB) != null) jobs.cancel(JOB)
        // The process may have stopped between forgetting a login and removing its category.
        // A demo session is never restored, and the original shared category can still be blocked.
        val retained = slots.mapTo(mutableSetOf()) { AlertChannel(it).id }
        for (channel in manager.notificationChannels) {
            if (AlertChannel.obsolete(channel.id, retained)) manager.deleteNotificationChannel(channel.id)
        }
    }

    suspend fun removed(slots: List<UUID>) = writes.withLock {
        for (slot in slots) {
            clearMessages(slot)
            manager.deleteNotificationChannel(AlertChannel(slot).id)
        }
        if (!vault.hasAlerts()) jobs.cancel(JOB)
    }

    suspend fun removeLocal(slot: UUID) = writes.withLock {
        manager.deleteNotificationChannel(AlertChannel(slot, demo = true).id)
    }

    // The listener enforces its own deadline and must be able to confirm recovery
    // while the rate-limit status is still visible to independent callers.
    suspend fun directCheck(slot: UUID) = checks.run(slot) { performAction(slot, AlertAction.Check) }

    suspend fun perform(slot: UUID, action: AlertAction): AlertSettings {
        if (action == AlertAction.Check || action is AlertAction.Configure) return checks.run(slot) {
            // A direct check ahead of us may have just received a rate limit.
            val current = if (action.blockedBy(DirectAlerts.issues.value[slot])) AlertAction.Load else action
            performAction(slot, current)
        }
        return performAction(slot, action)
    }

    private suspend fun performAction(slot: UUID, action: AlertAction): AlertSettings {
        val entry = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
        if (action is AlertAction.Details) return writes.withLock {
            val push = vault.push(entry)
            val periodic = vault.alerts(entry)
            if (action.details.hidesAnyOf(vault.alertDetails(entry))) {
                // Discard outstanding children and their action tokens without
                // resetting the cursor, replay protection or registration.
                val record = push?.alert ?: periodic
                // Invalidate even a check with no children if consent is revoked and then restored.
                if (record != null) commit(entry, push, record, record.clear(AlertRemoval(all = true), System.currentTimeMillis()))
                manager.cancel(AlertChannel(slot).sample, MESSAGE)
                manager.cancel("test:$slot", MESSAGE)
                clearMessages(slot)
            }
            vault.saveAlertDetails(entry, action.details)
            (periodic?.settings() ?: AlertSettings()).copy(instant = push?.settings, details = action.details)
        }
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
        val details = vault.alertDetails(entry)
        return background(entry, slot, action, details).copy(instant = instant, details = details)
    }

    private suspend fun background(entry: StoredAccount, slot: UUID, action: AlertAction, details: AlertDetails): AlertSettings {
        if (action == AlertAction.Disable) return writes.withLock {
            vault.saveAlerts(entry, null)
            DirectAlerts.removed(slot)
            clearMessages(slot)
            if (!vault.hasAlerts()) jobs.cancel(JOB)
            AlertSettings()
        }
        val before = vault.alerts(entry)
        if (action == AlertAction.Load || action is AlertAction.Configure && before?.scope == action.scope)
            return before?.settings() ?: AlertSettings()
        if (action == AlertAction.Check && before == null) return AlertSettings()
        val since = device.alertsSince() ?: return before?.settings() ?: AlertSettings()
        if (!allowed(slot)) throw ChatFailure(Problem.Forbidden)
        val scope = (action as? AlertAction.Configure)?.scope ?: requireNotNull(before).scope
        // A scope change starts now, even on servers without max_message_id. Old unread
        // channel messages must not become new notifications when the option is checked.
        val requested = details.forDelivery(context.unlocked())
        val cursor = withContext(Dispatchers.IO) {
            val check = before.takeIf { action == AlertAction.Check }
            backgroundApi.backgroundAlerts(entry.account, requireNotNull(entry.userId), check?.forCheck(since, System.currentTimeMillis()), scope,
                resumedAt = if (check != null && check.resumedAt != since) since / 1000 else null,
                details = requested)
        }
        return writes.withLock {
            val current = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
            if (current.account.key != entry.account.key) throw ChatFailure(Problem.Credentials)
            if (vault.push(current)?.keys?.isNotEmpty() == true) throw ChatFailure(Problem.Forbidden)
            val saved = vault.alerts(current)
            // A pause, even one already lifted, supersedes an in-flight check.
            if (saved != before || device.alertsSince() != since) return@withLock saved?.settings() ?: AlertSettings()
            if (!allowed(slot)) throw ChatFailure(Problem.Forbidden)
            val now = System.currentTimeMillis()
            val next = if (before == null || action is AlertAction.Configure) AlertRecord(cursor.through, now, scope, since)
                else before.refresh(cursor, since, now)
            // A change during network I/O must never promote an older alert onto the lock screen.
            val approved = requested.forDelivery(context.unlocked(), vault.alertDetails(current))
            currentCoroutineContext().ensureActive()
            schedule()
            // Once the token is durable, finish publishing even if Android stops the job.
            withContext(NonCancellable) {
                vault.saveAlerts(current, next)
                try {
                    publish(slot, before, next, approved, cursor.previews)
                } catch (e: Exception) {
                    // Retry new deliveries from the old cursor. Never repost messages
                    // that failed revalidation or belonged to an earlier pause period.
                    val retry = before?.copy(notices = before.notices.filter { old -> next.notices.any { it.token == old.token } })
                    vault.saveAlerts(current, retry)
                    publish(slot, next, retry, approved)
                    throw e
                }
            }
            next.settings()
        }
    }

    suspend fun stopPush(entry: StoredAccount, record: PushRecord?) = writes.withLock {
        vault.savePush(entry, record)
        clearMessages(requireNotNull(entry.slot))
    }

    suspend fun receive(data: Map<String, String>, unlockedAtReceipt: Boolean = context.unlocked()) = writes.withLock {
        val since = device.alertsSince() ?: return@withLock
        val key = data["push_key_id"]?.toLongOrNull() ?: return@withLock
        for (entry in vault.load()) {
            val record = vault.push(entry) ?: continue
            if (record.keys.none { it.id == key }) continue
            val details = vault.alertDetails(entry).forDelivery(unlockedAtReceipt && context.unlocked())
            val payload = PushPayload.open(data, requireNotNull(entry.id), details) { id, box ->
                PushCrypto.android.open(record.keys, id, box)
            } ?: continue
            val now = System.currentTimeMillis() / 1000
            val slot = requireNotNull(entry.slot)
            val next = if (payload is PushPayload.Message && !allowed(slot))
                record.clear(AlertRemoval(setOf(payload.target.message)), now * 1000)
            else record.apply(payload, since, now)
            if (next === record) return@withLock
            withContext<Unit>(NonCancellable) {
                vault.savePush(entry, next)
                when (payload) {
                    is PushPayload.Test -> if (allowed(slot)) post(AlertChannel(slot), "test:$slot", null, details)
                    is PushPayload.Remove, is PushPayload.Message -> if (next.alert?.resumedAt == since) {
                        val previews = if (payload is PushPayload.Message) payload.preview?.let { mapOf(payload.target to it) } else null
                        publish(slot, record.alert, next.alert, details, previews.orEmpty())
                    }
                }
            }
            return@withLock
        }
    }

    suspend fun clear(slot: UUID, removal: AlertRemoval) = writes.withLock {
        if (!vault.hasPush() && !vault.hasAlerts()) return@withLock
        val entry = vault.load().singleOrNull { it.slot == slot } ?: return@withLock
        val now = System.currentTimeMillis()
        val since = device.alertsSince()
        val push = vault.push(entry)
        if (push != null && push.keys.isNotEmpty()) {
            val next = push.clear(removal, now)
            if (next !== push) withContext<Unit>(NonCancellable) {
                vault.savePush(entry, next)
                if (push.alert?.resumedAt == since) publish(slot, push.alert, next.alert, vault.alertDetails(entry))
            }
        } else {
            val saved = vault.alerts(entry) ?: return@withLock
            val next = saved.clear(removal, now)
            if (next !== saved) withContext<Unit>(NonCancellable) {
                vault.saveAlerts(entry, next)
                if (saved.resumedAt == since) publish(slot, saved, next, vault.alertDetails(entry))
            }
        }
    }

    private suspend fun commit(entry: StoredAccount, push: PushRecord?, before: AlertRecord, next: AlertRecord) =
        withContext(NonCancellable) {
            if (push?.alert != null) vault.savePush(entry, push.copy(alert = next))
            else vault.saveAlerts(entry, next)
            publish(requireNotNull(entry.slot), before, next, if (next.notices.isEmpty()) AlertDetails() else vault.alertDetails(entry))
        }

    suspend fun consume(token: UUID, dismissGroup: Boolean = false): Pair<UUID, AlertTarget>? = writes.withLock {
        val since = device.alertsSince() ?: return@withLock null
        for (entry in vault.load()) {
            val slot = entry.slot ?: continue
            val push = vault.push(entry)
            val record = push?.alert ?: vault.alerts(entry) ?: continue
            val (target, next) = record.consume(token, since, System.currentTimeMillis(), dismissGroup) ?: continue
            commit(entry, push, record, next)
            return@withLock slot to target
        }
        null
    }

    private class Ticket(val entry: StoredAccount, val notice: AlertNotice, val since: Long, val device: Long?)

    private suspend fun ticket(token: UUID): Ticket = writes.withLock {
        check(context.unlocked())
        val since = checkNotNull(device.alertsSince())
        for (entry in vault.load()) {
            if (entry.slot == null || entry.id == null) continue
            val push = vault.push(entry)
            val record = push?.alert ?: vault.alerts(entry) ?: continue
            val notice = record.action(token, since, System.currentTimeMillis()) ?: continue
            check(allowed(entry.slot))
            return@withLock Ticket(entry, notice, since, push?.takeIf { it.alert != null }?.device)
        }
        throw ChatFailure(Problem.Forbidden)
    }

    /** Never hold the delivery lock over network I/O. Recheck the login, pause epoch
     * and child after permission checks, then durably consume it before the first POST.
     * Opening, dismissing, reading or replacing it during lookup cancels the write. */
    suspend fun act(token: UUID, command: AlertCommand) = withContext<Unit>(Dispatchers.IO) {
        val ticket = ticket(token)
        val entry = ticket.entry
        val slot = requireNotNull(entry.slot)
        val id = requireNotNull(entry.id)
        val target = ticket.notice.target
        var claimed = false
        try {
            if (command is AlertCommand.Reply && command.text.isBlank()) throw ChatFailure(Problem.Rejected)
            val store = Zulip().alertActions(entry.account, id.userId)
            store.run(id, target, command) {
                writes.withLock {
                    val current = vault.load().singleOrNull { it.slot == slot && it.id == id }
                    check(current != null && current.account.email == entry.account.email && current.account.key == entry.account.key)
                    val push = vault.push(current)
                    val record = checkNotNull(push?.alert ?: vault.alerts(current))
                    check(push?.takeIf { it.alert != null }?.device == ticket.device && device.alertsSince() == ticket.since &&
                        record.resumedAt == ticket.since && allowed(slot) && context.unlocked())
                    val now = System.currentTimeMillis()
                    check(ticket.notice.remaining(now) > 0)
                    if (!claimed) {
                        check(record.action(token, ticket.since, now) == ticket.notice)
                        check(manager.activeNotifications.any { it.id == MESSAGE && it.tag == ticket.notice.childTag(slot) })
                        val next = checkNotNull(record.consume(token, ticket.since, now)).second
                        commit(current, push, record, next)
                        claimed = true
                    }
                    ensureActive()
                    check(context.unlocked())
                }
            }
            if (command == AlertCommand.Read) clear(slot, AlertRemoval(through = target))
        } finally {
            // Even a lost response may have changed the foreground feed or counts.
            if (claimed) changed.tryEmit(slot)
            else withContext(NonCancellable) {
                // End Android's inline reply spinner on rejection or lookup failure.
                withTimeoutOrNull(500) { consume(token) }
            }
        }
    }
}
