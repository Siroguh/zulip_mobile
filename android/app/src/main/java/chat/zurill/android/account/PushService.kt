package chat.zurill.android.account

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import chat.zurill.core.*
import chat.zurill.server.*
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.TimeUnit

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        // The token may be shared by multiple accounts. Fetch the latest from Firebase in the job.
        PushSync(applicationContext).tokenChanged()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // Firebase calls on a worker thread. Finish the local write before returning to Android.
        if (message.notification != null || "encrypted_data" !in message.data) return
        try { runBlocking { withTimeout(7000) { AndroidAlerts(applicationContext).receive(message.data) } } }
        catch (_: Exception) { /* Drop unavailable or invalid deliveries without logging their contents. */ }
        catch (_: LinkageError) { /* Unsupported native library. */ }
    }
}

internal class PushSync(private val context: Context) {
    private val vault = AccountVault(context)
    private val jobs get() = requireNotNull(context.getSystemService(JobScheduler::class.java))

    companion object {
        const val RENEW = 7342
        const val TOKEN = 7343
        // Delivery takes only AndroidAlerts.writes, never the network lock.
        private val registration = Mutex()

        // Inspect resources without initializing Firebase. A temporary Play services outage
        // should not cancel renewal jobs for an opted-in development build.
        private fun hasProject(context: Context) = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            FirebaseOptions.fromResource(context) != null

        fun configured(context: Context) = hasProject(context) &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }

    private fun job(id: Int) = JobInfo.Builder(id, ComponentName(context, AlertJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)

    fun tokenChanged() { if (hasProject(context)) jobs.schedule(job(TOKEN).build()) }

    suspend fun restore() {
        if (!vault.hasPush() || !hasProject(context)) {
            jobs.cancel(RENEW)
            jobs.cancel(TOKEN)
        } else if (jobs.getPendingJob(RENEW) == null) {
            check(jobs.schedule(job(RENEW).setPeriodic(86400000L).build()) == JobScheduler.RESULT_SUCCESS)
        }
    }

    suspend fun renew() {
        if (!vault.hasPush() || !hasProject(context)) return
        for (entry in vault.load()) {
            val slot = entry.slot ?: continue
            try { update(slot, null) } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    private suspend fun token(): String = withContext(Dispatchers.IO) {
        if (!configured(context) || FirebaseApp.initializeApp(context) == null) throw ChatFailure(Problem.Forbidden)
        try { Tasks.await(FirebaseMessaging.getInstance().token, 15, TimeUnit.SECONDS) }
        catch (_: Exception) { throw ChatFailure(Problem.Network) }
    }

    private suspend fun remove(entry: StoredAccount, record: PushRecord) {
        Zulip().pushRegistration(entry.account, requireNotNull(entry.userId), removing = true).remove(record.device)
    }

    private suspend fun cleanup(entry: StoredAccount, record: PushRecord) {
        try { withTimeoutOrNull(4500) { remove(entry, record) } }
        catch (_: Exception) { currentCoroutineContext().ensureActive() }
    }

    /** Forget keys even offline. Keep only the device number to finish removal while still signed in. */
    suspend fun update(slot: UUID, action: AlertAction.Instant?) = registration.withLock {
        val entry = vault.load().singleOrNull { it.slot == slot } ?: throw ChatFailure(Problem.Credentials)
        val before = vault.push(entry)
        // A scheduled job may have removed the registration while the dialog was open.
        if (action != null && !action.matches(before?.settings)) return@withLock
        if (before == null && action != AlertAction.Register) return@withLock
        if (action is AlertAction.Unregister || before?.status == InstantStatus.Removing) {
            val record = requireNotNull(before)
            if (record.status != InstantStatus.Removing) AndroidAlerts(context).stopPush(entry, record.removing())
            remove(entry, record)
            vault.savePush(entry, null)
            restore()
            return@withLock
        }
        if (!hasProject(context) || vault.alerts(entry) != null || !AndroidAlerts(context).allowed(slot))
            throw ChatFailure(Problem.Forbidden)
        val session = Zulip().pushRegistration(entry.account, requireNotNull(entry.userId))
        val remote = session.devices.singleOrNull { it.id == before?.device }
        if (before != null && remote == null) {
            // Neither a manual check nor a background renewal grants consent to register again.
            AndroidAlerts(context).stopPush(entry, null)
            restore()
            return@withLock
        }
        val token = token()
        val tokenId = PushToken.id(token)
        val now = System.currentTimeMillis() / 1000
        val record = if (remote != null) requireNotNull(before).rotate(now) else {
            check(action == AlertAction.Register)
            if (vault.load().none { it.slot == slot }) throw ChatFailure(Problem.Credentials)
            val key = DeviceKey.fresh(now, null)
            PushRecord(session.create(), listOf(key), InstantStatus.Unconfirmed)
        }
        val key = record.keys.first()
        val plan = PushPlan.reconcile(remote, key.id, tokenId, now, automatic = action == null)
        suspend fun persist(status: InstantStatus) = AndroidAlerts.writes.withLock {
            check(vault.alerts(entry) == null)
            val latest = vault.push(entry)?.takeIf { it.device == record.device }
            vault.savePush(entry, record.copy(status = status, alert = latest?.alert, lastTest = latest?.lastTest ?: 0,
                seen = latest?.seen.orEmpty(), floor = latest?.floor ?: 0))
        }
        // An ambiguous POST can already have enabled delivery. Commit the key and device first.
        try { withContext(NonCancellable) { persist(plan.status) } } catch (e: Exception) {
            // Sign-out or a competing switch to periodic alerts can win during device creation.
            if (remote == null) withContext(NonCancellable) { cleanup(entry, record.removing()) }
            throw e
        }
        restore()
        if (!plan.key && !plan.token) return@withLock
        val sealed = if (plan.token) withContext(Dispatchers.IO) {
            try { PushToken.seal(token, now, PushCrypto.bouncer, PushCrypto.android::seal) }
            catch (_: LinkageError) { throw ChatFailure(Problem.Forbidden) }
        } else null
        if (vault.push(entry)?.device != record.device) throw ChatFailure(Problem.Credentials)
        session.register(record.device, if (plan.key) PushKey(key.id, key.secret) else null, sealed)
        persist(if (sealed == null) InstantStatus.Active else InstantStatus.Pending)
    }

    /** Serialize with local writes only. A stalled renewal must never hold up local sign-out. */
    suspend fun signOut(entries: List<StoredAccount>, scope: CoroutineScope, forget: suspend () -> Unit) {
        val removals = AndroidAlerts.writes.withLock {
            val records = entries.mapNotNull { entry ->
                try { vault.push(entry)?.let { entry to it.removing() } }
                catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
            }
            forget()
            records
        }
        scope.launch {
            try { restore() } catch (_: Exception) { ensureActive() }
            for ((entry, record) in removals) cleanup(entry, record)
        }
    }
}
