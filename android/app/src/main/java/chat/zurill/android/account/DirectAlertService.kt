package chat.zurill.android.account

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import chat.zurill.android.MainActivity
import chat.zurill.android.R
import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import chat.zurill.server.Zulip
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class StopDirectAlerts : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Keep the process alive through the write even after the last listener stops.
        val result = goAsync()
        DirectAlerts.stopAll(context).invokeOnCompletion { result.finish() }
    }
}

class DirectAlertService : Service() {
    internal companion object {
        const val CHANNEL = "direct-alert-status"
        private const val STATUS = 3
    }

    private val scope = MainScope()
    private val alerts by lazy { AndroidAlerts(applicationContext) }
    private val running = mutableMapOf<UUID, Pair<DirectListener, Job>>()
    private var observing: Job? = null
    private var latest = 0
    private val permissions = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            for (slot in DirectAlerts.active.value) {
                if (!DirectAlerts.allowed(context, slot)) DirectAlerts.stop(context, slot)
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latest = startId
        if (!promote()) return START_NOT_STICKY
        if (observing == null) {
            try {
                registerReceiver(permissions, IntentFilter().apply {
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED)
                }, RECEIVER_NOT_EXPORTED)
            } catch (_: RuntimeException) {
                DirectAlerts.stopAll(this)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            observing = scope.launch {
                DirectAlerts.listeners.collect { requests ->
                    for ((slot, pair) in running.toMap()) if (requests[slot] !== pair.first) {
                        running.remove(slot)
                        pair.second.cancel()
                    }
                    for ((slot, request) in requests) if (slot !in running) {
                        running[slot] = request to scope.launch { listen(slot, request) }
                    }
                    if (requests.isEmpty()) stopSelfResult(latest)
                }
            }
        }
        if (DirectAlerts.listeners.value.isEmpty()) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private suspend fun listen(slot: UUID, request: DirectListener) {
        try {
            val entry = AndroidAlerts.writes.withLock {
                val vault = AccountVault(applicationContext)
                val account = vault.directAccounts(slot).single()
                check(!alerts.paused() && vault.alerts(account) != null && vault.push(account)?.keys.isNullOrEmpty())
                account
            }
            val zulip = withContext(Dispatchers.IO) { Zulip() }
            fun requireAllowed() {
                if (DirectAlerts.listeners.value[slot] !== request || !DirectAlerts.allowed(this, slot))
                    throw ChatFailure(Problem.Forbidden)
            }
            request.listenForAlerts(events = { onRecovered ->
                requireAllowed()
                // HTTP and decoding already run on IO. Keep emission synchronous
                // so the poller cannot run ahead of a server wait in the collector.
                zulip.alertEvents(entry.account, onRecovered)
            }, check = {
                requireAllowed()
                if (alerts.directCheck(slot).checked == null) throw ChatFailure(Problem.Forbidden)
            }, report = { DirectAlerts.report(slot, request, it) })
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            DirectAlerts.failed(this, slot, request)
        }
    }

    private fun promote(): Boolean = try {
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.direct_service_channel),
            NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        })
        val stop = PendingIntent.getBroadcast(this, 0, Intent(this, StopDirectAlerts::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT)
        val action = Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ms_stop),
            getString(R.string.direct_service_stop), stop).setAuthenticationRequired(true).build()
        val open = PendingIntent.getActivity(this, STATUS, Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
            PendingIntent.FLAG_IMMUTABLE)
        val text = getString(R.string.direct_service_text)
        val status = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.mark)
            .setContentTitle(getString(R.string.direct_service_title)).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open).addAction(action)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_SECRET)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setAllowSystemGeneratedContextualActions(false)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(STATUS, status)
        true
    } catch (_: RuntimeException) {
        DirectAlerts.stopAll(this)
        stopSelfResult(latest)
        false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running.isNotEmpty()) promote()
    }

    override fun onDestroy() {
        if (observing != null) unregisterReceiver(permissions)
        scope.cancel()
        // Android may tear down the service without killing the process. Let a
        // future visible restore reopen saved slots; never erase newer requests.
        for ((slot, pair) in running) {
            if (DirectAlerts.listeners.value[slot] === pair.first) DirectAlerts.removed(slot)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
