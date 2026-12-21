package chat.rill.android.account

import android.app.job.JobParameters
import android.app.job.JobService
import chat.rill.core.AlertAction
import kotlinx.coroutines.*

class AlertJob : JobService() {
    private val scope = MainScope()
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            try {
                val alerts = AndroidAlerts(applicationContext)
                if (!alerts.allowed() || alerts.paused()) return@launch
                for (entry in AccountVault(applicationContext).load()) {
                    val slot = entry.slot ?: continue
                    try { alerts.perform(slot, AlertAction.Check) }
                    catch (_: Exception) { ensureActive() } // The next scheduled check can recover independently.
                }
            } catch (_: Exception) { ensureActive() }
            finally { if (isActive) jobFinished(params, false) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
