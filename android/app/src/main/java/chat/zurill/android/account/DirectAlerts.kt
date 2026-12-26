package chat.zurill.android.account

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** A pause keeps each opt-in but invalidates every connection, including a
 * listener sleeping in backoff. No credentials enter the observable state. */
internal class DirectConnections {
    private val enabled = MutableStateFlow(emptySet<UUID>())
    private val waiting = MutableStateFlow(emptySet<UUID>())
    val active = enabled.asStateFlow()
    val retrying = waiting.asStateFlow()
    private val requests = MutableStateFlow(emptyMap<UUID, Any>())
    val listeners = requests.asStateFlow()

    fun enable(slot: UUID, paused: Boolean = false) {
        enabled.value += slot
        if (!paused && slot !in requests.value) requests.value += slot to Any()
    }

    fun remove(slot: UUID) {
        requests.value -= slot
        waiting.value -= slot
        enabled.value -= slot
    }

    fun pause() {
        requests.value = emptyMap()
        waiting.value = emptySet()
    }

    fun reconnect(slot: UUID) {
        if (slot in requests.value) {
            waiting.value -= slot
            requests.value += slot to Any()
        }
    }

    fun retry(slot: UUID, request: Any, retrying: Boolean) {
        if (requests.value[slot] !== request) return
        waiting.value = if (retrying) waiting.value + slot else waiting.value - slot
    }
}

/** Main-thread controller. Only the settings action grants consent. The activity
 * and Resume alerts can reopen existing grants, never a job or a boot receiver. */
internal object DirectAlerts {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = DirectConnections()
    val active = connections.active
    val retrying = connections.retrying
    val listeners = connections.listeners
    private var resumed = false
    private var restoring: Job? = null
    private val pendingStops = mutableSetOf<UUID?>()

    fun allowed(context: Context, slot: UUID): Boolean = try {
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            manager.getNotificationChannel(DirectAlertService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE &&
            AlertChannels(context, manager).read(AlertChannel(slot)).allowed
    } catch (_: RuntimeException) { false }

    private fun open(context: Context, slot: UUID): Boolean {
        if (slot in listeners.value) return true
        if (listeners.value.isEmpty()) {
            try {
                context.startForegroundService(Intent(context, DirectAlertService::class.java)) ?: return false
            } catch (_: RuntimeException) { return false }
        }
        connections.enable(slot)
        return true
    }

    fun start(context: Context, slot: UUID): Boolean {
        val app = context.applicationContext
        if (!resumed || !allowed(app, slot)) return false
        if (slot in active.value) return slot in listeners.value
        if (!open(app, slot)) return false
        val request = listeners.value.getValue(slot)
        // Enqueue the grant before the service can read it. Both use the same
        // lock as Disable, pause and sign-out, and never hold it over HTTP.
        scope.launch {
            try {
                AndroidAlerts.writes.withLock {
                    if (listeners.value[slot] !== request) return@launch
                    val vault = AccountVault(app)
                    finishStops(vault)
                    val entry = vault.load().single { it.slot == slot && it.id != null }
                    check(!AndroidAlerts(app).paused() && vault.alerts(entry) != null && vault.push(entry)?.keys.isNullOrEmpty())
                    vault.enableDirect(entry)
                }
            } catch (_: Exception) {
                failed(app, slot, request)
            }
        }
        return true
    }

    fun stop(context: Context, slot: UUID) { revoke(context.applicationContext, slot) }

    fun stopAll(context: Context) = revoke(context.applicationContext, null)

    fun failed(context: Context, slot: UUID, request: Any) { revoke(context.applicationContext, slot, request) }

    private fun revoke(app: Context, slot: UUID?, request: Any? = null): Job = scope.launch {
        AndroidAlerts.writes.withLock {
            if (slot != null && request != null && listeners.value[slot] !== request) return@launch
            if (slot == null) active.value.forEach(::removed) else removed(slot)
            if (slot == null) pendingStops.clear()
            pendingStops.add(slot)
            try { finishStops(AccountVault(app)) } catch (_: Exception) { ensureActive() }
        }
    }

    // A failed disk write must not restart a stopped listener on the next
    // resume. Retry withdrawals before reading or granting any new consent.
    private suspend fun finishStops(vault: AccountVault) {
        for (slot in pendingStops.toList()) {
            vault.disableDirect(slot)
            pendingStops.remove(slot)
        }
    }

    fun removed(slot: UUID) = connections.remove(slot)
    fun reconnect(slot: UUID) = connections.reconnect(slot)
    fun retry(slot: UUID, request: Any, retrying: Boolean) = connections.retry(slot, request, retrying)

    /** Called under AndroidAlerts.writes after the pause epoch is committed. */
    fun pause(context: Context, paused: Boolean) {
        if (paused) connections.pause() else if (resumed) visible(context, true)
    }

    fun visible(context: Context, resumed: Boolean) {
        this.resumed = resumed
        restoring?.cancel()
        if (resumed) restoring = scope.launch { restore(context.applicationContext) }
    }

    private suspend fun restore(context: Context) {
        try {
            AndroidAlerts.writes.withLock {
                val vault = AccountVault(context)
                finishStops(vault)
                val slots = vault.directAccounts().mapNotNull { it.slot }
                if (slots.isEmpty()) return
                val paused = AndroidAlerts(context).paused()
                currentCoroutineContext().ensureActive()
                for (slot in slots) {
                    if (!allowed(context, slot)) stop(context, slot)
                    else if (paused) connections.enable(slot, paused = true)
                    else if (!open(context, slot)) stop(context, slot)
                }
            }
        } catch (_: Exception) { currentCoroutineContext().ensureActive() }
    }
}
