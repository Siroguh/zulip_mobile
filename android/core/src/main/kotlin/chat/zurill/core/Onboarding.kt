package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Null denotes an unavailable setting in a snapshot, or an untouched field in a PATCH. */
data class WelcomeSettings(val emails: Boolean? = null, val message: String? = null) {
    val empty get() = emails == null && message == null
    fun changesFrom(before: WelcomeSettings) = WelcomeSettings(emails.takeUnless { it == before.emails },
        message.takeUnless { it == before.message })
    override fun toString() = "WelcomeSettings(emails=$emails, custom=${!message.isNullOrEmpty()})"
}

data class WelcomeEditor(
    val original: WelcomeSettings, val emails: Boolean? = original.emails,
    val custom: Boolean = !original.message.isNullOrEmpty(), val text: String = original.message.orEmpty(),
    val reviewing: Boolean = false, val busy: Boolean = false, val conflict: WelcomeSettings? = null,
    val problem: Problem? = null, val test: Long? = null, val preview: MessageBody? = null, val uncertain: Boolean = false,
) {
    val length get() = text.codePointCount(0, text.length)
    val validText get() = custom && original.message != null && text.isNotBlank() && length <= 8000
    val target get() = WelcomeSettings(emails, original.message?.let { if (custom) text else "" })
    val changes get() = target.changesFrom(original)
    val editable get() = !busy && conflict == null && preview == null
    val ready get() = editable && !changes.empty && (!custom || validText)
    override fun toString() = "WelcomeEditor(busy=$busy, reviewing=$reviewing)"
}

class Onboarding internal constructor(private val client: ChatClient, private val scope: CoroutineScope, private val done: () -> Unit) {
    private val mutable = MutableStateFlow<WelcomeEditor?>(null)
    val state = mutable.asStateFlow()
    private var stale = false
    private var request: Job? = null

    internal fun close() {
        request?.cancel()
        mutable.value = null
    }

    internal fun open(settings: WelcomeSettings) {
        if (mutable.value == null && !settings.empty) mutable.value = WelcomeEditor(settings)
    }

    fun edit(emails: Boolean? = null, custom: Boolean? = null, text: String? = null) {
        val panel = mutable.value ?: return
        if (!panel.editable || panel.reviewing) return
        if (emails != null && panel.original.emails == null || (custom != null || text != null) && panel.original.message == null) return
        val same = text == null && custom == null
        mutable.value = panel.copy(emails = emails ?: panel.emails, custom = custom ?: panel.custom, text = text ?: panel.text,
            problem = null, test = panel.test.takeIf { same }, uncertain = same && panel.uncertain)
    }

    fun review() {
        val panel = mutable.value ?: return
        if (panel.ready) mutable.value = panel.copy(reviewing = true, problem = null)
    }

    fun reload() {
        val panel = mutable.value ?: return
        if (!panel.busy) panel.conflict?.let { mutable.value = WelcomeEditor(it) }
    }

    private suspend fun snapshot(): WelcomeSettings? {
        val defaults = client.organizationDefaults()
        val role = client.currentRole()
        return defaults.welcome.takeIf { !it.empty && (role == UserRole.Owner || role == UserRole.Administrator) }
    }

    private fun finish() {
        mutable.value = null
        done()
    }

    internal fun refresh() {
        val panel = mutable.value ?: return
        if (panel.busy) stale = true else run(panel) { current -> panel.reconcile(current) }
    }

    private fun WelcomeEditor.reconcile(current: WelcomeSettings): WelcomeEditor = when {
        current == original -> copy(conflict = null)
        changes.empty && text == original.message.orEmpty() && custom == !original.message.isNullOrEmpty() -> WelcomeEditor(current)
        current.message == original.message && emails == original.emails -> copy(original = current, emails = current.emails,
            reviewing = false, conflict = null)
        current.emails == original.emails && text == original.message.orEmpty() && custom == !original.message.isNullOrEmpty() ->
            WelcomeEditor(current, emails = emails)
        else -> copy(conflict = current, reviewing = false, preview = null)
    }

    private fun run(panel: WelcomeEditor, action: suspend (WelcomeSettings) -> WelcomeEditor?) {
        stale = false
        mutable.value = panel.copy(busy = true, problem = null)
        request = scope.launch {
            val result = try {
                val current = snapshot()
                ensureActive()
                when {
                    current == null -> null
                    stale -> panel.copy(reviewing = false)
                    else -> action(current)
                }
            } catch (failure: ChatFailure) { panel.copy(problem = failure.problem, reviewing = false) }
            ensureActive()
            if (result == null) finish() else {
                mutable.value = result
                if (stale) refresh()
            }
        }
    }

    fun save() {
        val panel = mutable.value ?: return
        if (!panel.ready || !panel.reviewing) return
        run(panel) { current ->
            if (current != panel.original) return@run panel.reconcile(current)
            val failure = try { client.setWelcome(panel.changes); null } catch (failure: ChatFailure) { failure.problem }
            val latest = snapshot() ?: return@run null
            if (latest == panel.target) null else panel.reconcile(latest).copy(reviewing = false, problem = failure ?: Problem.Server)
        }
    }

    fun sendTest() {
        val panel = mutable.value ?: return
        if (!panel.editable || panel.reviewing || !panel.validText || panel.test != null) return
        run(panel) { current ->
            if (current != panel.original) return@run panel.reconcile(current)
            try {
                panel.copy(test = client.sendWelcomeTest(panel.text), problem = null, uncertain = false)
            } catch (failure: ChatFailure) {
                panel.copy(problem = failure.problem, uncertain = failure.problem in setOf(Problem.Network, Problem.Server))
            }
        }
    }

    fun viewTest() {
        val panel = mutable.value ?: return
        val id = panel.test ?: return
        if (!panel.editable || panel.reviewing) return
        run(panel) { current ->
            if (current != panel.original) return@run panel.reconcile(current)
            panel.copy(preview = client.welcomeTestBody(id), problem = null)
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.busy) return
        if (panel.reviewing || panel.preview != null) mutable.value = panel.copy(reviewing = false, preview = null) else finish()
    }
}
