package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface PushClient {
    suspend fun pushDevices(): List<PushDevice>
    suspend fun testPush(deviceId: Long)
}

enum class PushIssue { UpdateApp, Expired, Failed }

/** References identify the exact registration under review, never a delivery token or key. */
data class PushDevice(val id: Long, val updated: Long?, val issue: PushIssue?, private val keyId: Long?,
                      private val tokenId: String?, private val pendingId: String?) {
    val pending get() = pendingId != null
    val hasKey get() = keyId != null
    val active get() = keyId != null && tokenId != null
    fun usesKey(id: Long) = keyId == id
    fun expectsToken(id: String) = (pendingId ?: tokenId) == id
    override fun toString() = "PushDevice($id)"
}

/** A pending token change is exclusive on Zulip. Never queue another registration over it. */
data class PushPlan(val status: InstantStatus, val key: Boolean = false, val token: Boolean = false) {
    companion object {
        fun reconcile(remote: PushDevice?, keyId: Long, tokenId: String, now: Long, automatic: Boolean): PushPlan {
            if (remote == null || !remote.hasKey) return PushPlan(InstantStatus.Unconfirmed, key = true, token = true)
            if (remote.issue == PushIssue.UpdateApp && automatic) return PushPlan(InstantStatus.UpdateApp)
            if (remote.pending && remote.issue == null) return PushPlan(InstantStatus.Pending)
            val key = !remote.usesKey(keyId)
            val token = !remote.expectsToken(tokenId) || remote.issue != null || now - (remote.updated ?: 0) >= 30 * 86400L
            return PushPlan(if (key || token) InstantStatus.Unconfirmed else InstantStatus.Active, key, token)
        }
    }
}

val PreferenceState.supportsDevices get() = featureLevel >= 468 && notifications?.push == true

enum class PushNotice { Changed, Accepted, Unconfirmed, Inactive }

data class PushPanel(val devices: List<PushDevice>? = null, val loading: Boolean = false, val testing: Long? = null,
                     val notice: PushNotice? = null, val target: Long? = null, val problem: Problem? = null,
                     val revision: Long = 0)

class PushDevices internal constructor(private val client: PushClient, private val scope: CoroutineScope,
                                       private val supported: () -> Boolean) {
    private val mutable = MutableStateFlow<PushPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var revision = 0L

    fun open() {
        val panel = mutable.value
        if (!supported() || panel?.loading == true || panel?.testing != null) return
        mutable.value = PushPanel(loading = true)
        request = scope.launch { load(panel?.devices) }
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        when {
            !supported() || Change.AccessDenied in changes || Change.Disconnected in changes -> close()
            Change.PushDevices in changes || Change.Registered in changes -> {
                if (panel.loading || panel.testing != null) stale = true else open()
            }
        }
    }

    private suspend fun load(before: List<PushDevice>?, notice: PushNotice? = null, target: Long? = null) {
        do {
            stale = false
            val result = try {
                val latest = client.pushDevices()
                val changed = before != null && before != latest
                PushPanel(latest, notice = notice ?: PushNotice.Changed.takeIf { changed }, target = target, revision = ++revision)
            } catch (e: ChatFailure) {
                PushPanel(problem = e.problem, notice = notice, target = target)
            }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    fun test(reviewed: PushPanel, id: Long) {
        if (reviewed !== mutable.value || reviewed.testing != null || !supported()) return
        val device = reviewed.devices?.singleOrNull { it.id == id && it.active } ?: return
        mutable.value = PushPanel(reviewed.devices, testing = id)
        request = scope.launch {
            var attempted = false
            val notice = try {
                val fresh = client.pushDevices()
                ensureActive()
                if (!supported()) { close(); return@launch }
                if (stale || device !in fresh) {
                    if (stale) load(reviewed.devices, PushNotice.Changed)
                    else mutable.value = PushPanel(fresh, notice = PushNotice.Changed, revision = ++revision)
                    return@launch
                }
                attempted = true
                client.testPush(id)
                ensureActive()
                if (!stale) {
                    mutable.value = PushPanel(fresh, notice = PushNotice.Accepted, target = id, revision = ++revision)
                    return@launch
                }
                PushNotice.Accepted
            } catch (e: ChatFailure) {
                ensureActive()
                if (!attempted) {
                    mutable.value = PushPanel(problem = e.problem)
                    return@launch
                }
                if (e.problem == Problem.Rejected) PushNotice.Inactive else PushNotice.Unconfirmed
            }
            ensureActive()
            load(reviewed.devices, notice, id)
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
