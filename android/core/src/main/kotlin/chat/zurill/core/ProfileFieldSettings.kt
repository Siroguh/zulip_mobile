package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class FieldNotice { Saved, Changed, Unconfirmed }
data class FieldsPanel(val schema: ProfileSchema? = null, val loading: Boolean = false, val saving: Boolean = false,
                       val notice: FieldNotice? = null, val problem: Problem? = null, val revision: Long = 0)

class ProfileFieldSettings internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<FieldsPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var revision = 0L

    private suspend fun snapshot(): ProfileSchema {
        val role = client.currentRole()
        if (role != UserRole.Owner && role != UserRole.Administrator) throw ChatFailure(Problem.Forbidden)
        val defaults = client.organizationDefaults()
        val fields = client.customFields()
        if (fields.any { it.id <= 0 } || fields.distinctBy { it.id }.size != fields.size) throw ChatFailure(Problem.Server)
        return ProfileSchema(fields, defaults.externalProviders, defaults.level, role)
    }

    internal fun open() {
        val panel = mutable.value
        if (panel?.loading == true || panel?.saving == true) return
        mutable.value = FieldsPanel(panel?.schema, loading = true, notice = panel?.notice)
        request = scope.launch { reconcile(panel?.schema) }
    }

    fun refresh() { if (mutable.value != null) open() }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        when {
            Change.AccountChanged in changes || Change.AccessDenied in changes || Change.Disconnected in changes -> close()
            Change.Registered in changes || Change.ProfileFields in changes -> if (panel.loading || panel.saving) stale = true else open()
        }
    }

    fun save(reviewed: ProfileSchema, change: FieldChange) {
        val panel = mutable.value ?: return
        if (panel.schema !== reviewed || panel.loading || panel.saving || !reviewed.allows(change)) return
        mutable.value = FieldsPanel(reviewed, saving = true)
        request = scope.launch {
            var attempted = false
            var created: Long? = null
            val failure = try {
                val latest = snapshot()
                ensureActive()
                if (!stale && latest == reviewed) {
                    attempted = true
                    created = client.changeCustomFields(change, reviewed.level)
                }
                null
            } catch (e: ChatFailure) { e.problem }
            ensureActive()
            reconcile(reviewed, change, attempted, created, failure)
        }
    }

    private suspend fun reconcile(before: ProfileSchema?, change: FieldChange? = null, attempted: Boolean = false,
                                  created: Long? = null, failure: Problem? = null) {
        do {
            stale = false
            val result = try {
                val latest = snapshot()
                val notice = when {
                    before == null -> null
                    change == null -> if (before != latest) FieldNotice.Changed else mutable.value?.notice
                    !attempted -> FieldNotice.Changed
                    latest.applied(change, before, created) -> FieldNotice.Saved
                    else -> FieldNotice.Unconfirmed
                }
                FieldsPanel(latest, notice = notice, problem = failure.takeUnless { notice == FieldNotice.Saved }, revision = ++revision)
            } catch (e: ChatFailure) {
                FieldsPanel(problem = e.problem, notice = FieldNotice.Unconfirmed.takeIf { attempted })
            }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
