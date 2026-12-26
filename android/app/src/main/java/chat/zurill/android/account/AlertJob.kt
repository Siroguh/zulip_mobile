package chat.zurill.android.account

import android.app.job.JobParameters
import android.app.job.JobService
import chat.zurill.core.AlertAction
import kotlinx.coroutines.*

class AlertJob : JobService() {
    private val scope = MainScope()
    // Checks, token changes and daily renewal can run on the same service concurrently.
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (params.jobId == PushSync.RENEW || params.jobId == PushSync.TOKEN) {
                    PushSync(applicationContext).renew()
                    return@launch
                }
                val alerts = AndroidAlerts(applicationContext)
                if (alerts.paused()) return@launch
                for (entry in AccountVault(applicationContext).load()) {
                    val slot = entry.slot ?: continue
                    if (AlertAction.Check.blockedBy(DirectAlerts.issues.value[slot]) || !alerts.allowed(slot)) continue
                    try { alerts.perform(slot, AlertAction.Check) }
                    catch (_: Exception) { ensureActive() } // The next scheduled check can recover independently.
                }
            } catch (_: Exception) { ensureActive() }
            finally {
                if (running.remove(params.jobId, coroutineContext.job) && isActive) jobFinished(params, false)
            }
        }
        running.put(params.jobId, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return params.jobId == PushSync.TOKEN
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
