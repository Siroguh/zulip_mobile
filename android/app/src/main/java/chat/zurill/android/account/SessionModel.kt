package chat.zurill.android.account

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import chat.zurill.core.*
import chat.zurill.server.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AccountLabel(val id: WorkspaceId, val email: String)

data class Session(
    val busy: Boolean = false,
    val problem: Problem? = null,
    val savedOrigin: String? = null,
    val offline: OfflineCopy? = null,
    val offlineFiles: OfflineFiles? = null,
    val preview: LaunchPreview? = null,
    val offlineReplies: OfflineReplies? = null,
    val server: LoginServer? = null,
    val useKey: Boolean = false,
    val jwtDialog: Boolean = false,
    val browserProvider: String? = null,
    val workspace: WorkspaceStore? = null,
    val alerts: BackgroundAlerts? = null,
    internal val alertSlot: java.util.UUID? = null,
    val accounts: List<AccountLabel> = emptyList(),
    val choosing: Boolean = false,
    val adding: Boolean = false,
) {
    val demo get() = LOCAL_WORKSPACES && isLocalClient(workspace?.client)
    val recovering get() = adding && savedOrigin != null

    internal fun matches(link: ExternalConversation, account: AccountLabel?): Boolean {
        val client = workspace?.client ?: return false
        val id = account?.id ?: if (demo) WorkspaceId(client.webOrigin, client.me.id) else return false
        return link.matches(id)
    }
}

class SessionModel(application: Application) : AndroidViewModel(application) {
    private val vault = AccountVault(application)
    private val alerts = AndroidAlerts(application)
    private val phonePause by lazy { alerts.pauseControl(viewModelScope, demo = false) }
    private val demoPause = if (LOCAL_WORKSPACES) lazy { alerts.pauseControl(viewModelScope, demo = true) } else null
    internal fun pause(demo: Boolean) = if (LOCAL_WORKSPACES && demo) checkNotNull(demoPause).value else phonePause
    private val zulip = Zulip()
    private val mutable = MutableStateFlow(Session())
    val session = mutable.asStateFlow()
    internal val reading = DeviceReading(viewModelScope, DevicePreferences(application))
    private val workspaces = Workspaces(viewModelScope, reading, KeyStorage(::replaceKey))
    private var saved = emptyList<StoredAccount>()
    internal val unreads = AccountUnreads(viewModelScope, SystemClock::elapsedRealtime) { id ->
        val entry = saved.drop(1).singleOrNull { it.id == id } ?: throw ChatFailure(Problem.Credentials)
        val total = zulip.unreadTotal(entry.account, id.userId)
        if (entry !in saved || saved.firstOrNull() === entry) throw ChatFailure(Problem.Credentials)
        total
    }
    private val pending = MutableStateFlow<IncomingShare?>(null)
    private var readingShare: Job? = null
    private var openingAlert: Job? = null
    private var browser: BrowserLogin? = null
    private var expiry: Job? = null
    internal val incoming = pending.asStateFlow()

    init {
        restore()
        viewModelScope.launch {
            AndroidAlerts.changed.collect { slot ->
                val id = saved.singleOrNull { it.slot == slot }?.id ?: return@collect
                workspaces[id]?.notificationChanged()
                unreads.invalidate(id)
            }
        }
    }

    internal fun openAlert(identifier: String?) {
        val token = runCatching { java.util.UUID.fromString(identifier ?: return) }.getOrNull() ?: return
        mutable.value.workspace?.skipStartup()
        openingAlert?.cancel()
        openingAlert = viewModelScope.launch {
            // Keep the tap pending while restoring an account or reviewing an incoming share.
            combine(session, pending) { state, share ->
                !state.busy && !state.adding && state.browserProvider == null && share == null
            }.first { it }
            if (session.value.demo) return@launch
            val result = try { alerts.consume(token) } catch (_: Exception) { null } ?: return@launch
            val state = session.first { !it.busy }
            if (state.adding || state.demo || pending.value != null || browser != null) return@launch
            val entry = saved.singleOrNull { it.slot == result.first } ?: return@launch
            attempt {
                val next = if (entry === saved.firstOrNull() && state.workspace != null) state.copy(choosing = false)
                    else activate(entry)
                val store = requireNotNull(next.workspace)
                store.interaction()
                store.links.open(ExternalConversation.alert(requireNotNull(entry.id), result.second))
                next
            }
        }
    }

    internal fun receive(intent: Intent) {
        mutable.value.workspace?.skipStartup()
        openingAlert?.cancel()
        readingShare?.cancel()
        val links = mutable.value.workspace?.links
        if (links?.state?.value?.link is ExternalConversation) links.cancel()
        val quotes = mutable.value.workspace?.quotes
        if (quotes?.state?.value?.sharedText != null) quotes.close()
        if (intent.action == Intent.ACTION_VIEW) {
            pending.value = IncomingShare(viewing = true, conversation = ExternalConversation.parse(intent.dataString.orEmpty()))
            return
        }
        val loading = IncomingShare(loading = true)
        pending.value = loading
        readingShare = viewModelScope.launch {
            val share = withContext(Dispatchers.IO) { intent.readShare(getApplication()) }
            pending.compareAndSet(loading, share)
        }
    }
    internal fun dismiss(share: IncomingShare) {
        if (pending.compareAndSet(share, null)) readingShare?.cancel()
    }

    /** A link in a message can point to another signed-in organization. Never look up
     * that organization's IDs in this workspace or switch accounts without a choice. */
    internal fun choosePanelAccount(link: ExternalConversation): Boolean {
        val state = mutable.value
        if (link.panel == null || state.demo || state.accounts.none { link.matches(it.id) }) return false
        if (!state.busy && !state.adding && !state.choosing && pending.value == null) {
            openingAlert?.cancel()
            state.workspace?.skipStartup()
            pending.value = IncomingShare(viewing = true, conversation = link)
        }
        return true
    }

    internal fun shareTo(share: IncomingShare, account: AccountLabel?, opening: Boolean) {
        val state = mutable.value
        if (state.busy || state.adding || state.choosing || pending.value !== share || state.workspace == null) return
        if (state.demo != (account == null) || account != null && account !in state.accounts) return
        val link = share.conversation.takeIf { opening }
        if (opening && (link == null || !state.matches(link, account)) || !opening && share.text == null) return
        fun deliver(store: WorkspaceStore) {
            if (!pending.compareAndSet(share, null)) return
            if (link != null) {
                store.interaction()
                store.links.open(link)
            } else store.share(requireNotNull(share.text), share.files)
        }
        if (state.demo || state.accounts.firstOrNull() == account) {
            deliver(state.workspace)
        } else attempt {
            val next = activate(saved.single { it.id == account?.id })
            // A newer intent or cancellation during login supersedes this review.
            deliver(requireNotNull(next.workspace))
            next
        }
    }

    fun restore() = attempt {
        saved = vault.load()
        // A system force-stop can remove the persisted job. Scheduling must never prevent sign-in.
        viewModelScope.launch {
            try { alerts.restore(saved.mapNotNull { it.slot }) } catch (_: Exception) { ensureActive() }
            try { PushSync(getApplication()).restore() } catch (_: Exception) { ensureActive() }
        }
        resumeFirst(preview = true)
    }

    private suspend fun resumeFirst(preview: Boolean = false): Session {
        val first = saved.firstOrNull() ?: return Session()
        mutable.value = Session(busy = true, savedOrigin = first.account.origin)
        if (!preview || first.slot == null || first.id == null || workspaces[first.id] != null) return resumeSaved(first)
        return coroutineScope {
            val connecting = async { resumeSaved(first) }
            val initial = try {
                withContext(Dispatchers.IO) {
                    vault.cached(first)?.takeIf { it.destinations.isNotEmpty() }?.let(::LaunchPreview)
                }
            } catch (_: Exception) { ensureActive(); null }
            val show = initial != null && !connecting.isCompleted && pending.value == null && openingAlert?.isActive != true
            if (show) mutable.value = mutable.value.copy(preview = initial, offlineFiles = vault.offlineFiles(first),
                accounts = listOf(AccountLabel(first.id, first.account.email)))
            val next = connecting.await()
            if (pending.value != null || openingAlert?.isActive == true) next.workspace?.skipStartup()
            else if (show && mutable.value.preview !== initial) next.workspace?.dismissPreview()
            else if (initial != null) next.workspace?.restorePreview(initial)
            next
        }
    }

    internal fun dismissPreview() { mutable.value = mutable.value.copy(preview = null) }

    private suspend fun resumeSaved(entry: StoredAccount): Session {
        return try { activate(entry) } catch (e: ChatFailure) {
            if (entry.slot == null || e.problem != Problem.Network) throw e
            val copy = vault.cached(entry)
            if (entry !== saved.firstOrNull()) {
                if (copy == null || copy.rows.isEmpty()) throw e
                persist(listOf(entry) + saved.filterNot { it.id == entry.id })
            }
            val replies = if (copy == null || copy.destinations.isEmpty()) null else try {
                val storage = vault.drafts(entry, Person(requireNotNull(entry.userId), ""))
                OfflineReplies(viewModelScope, storage, copy)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null // A draft storage failure must leave saved history readable.
            }
            Session(savedOrigin = entry.account.origin, problem = e.problem, offline = copy, offlineReplies = replies,
                offlineFiles = copy?.let { vault.offlineFiles(entry) })
        }
    }

    private suspend fun persist(next: List<StoredAccount>) {
        val removed = saved.mapNotNull { it.slot } - next.mapNotNull { it.slot }.toSet()
        suspend fun commit() {
            vault.save(next)
            saved = next
            removed.forEach(DirectAlerts::removed)
        }
        if (removed.isEmpty()) commit()
        else {
            PushSync(getApplication()).signOut(saved.filter { it.slot in removed }, viewModelScope, ::commit)
            try { alerts.removed(removed) } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    private suspend fun replaceKey(client: ChatClient, reviewed: PersonalKey): KeyReplacement {
        val state = mutable.value
        if (state.busy || state.adding || state.choosing || state.workspace?.client !== client) throw ChatFailure(Problem.Credentials)
        if (state.demo) return KeyReplacement(client.regeneratePersonalKey(reviewed), true)
        val first = saved.firstOrNull()?.takeIf {
            it.id == WorkspaceId(client.webOrigin, client.me.id) && it.account.key == reviewed.value
        } ?: throw ChatFailure(Problem.Credentials)
        mutable.value = state.copy(busy = true)
        try {
            val key = client.regeneratePersonalKey(reviewed)
            val account = Account(first.account.origin, first.account.email, key.value)
            // The old key is already revoked. Keep the live session and its draft/offline slot even if disk is full.
            saved = listOf(StoredAccount(account, first.userId, first.slot)) + saved.drop(1)
            val written = try {
                vault.save(saved)
                true
            } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            first.slot?.let { slot ->
                if (written) DirectAlerts.reconnect(slot) else DirectAlerts.stop(getApplication(), slot)
            }
            return KeyReplacement(key, written)
        } finally {
            mutable.value = mutable.value.copy(busy = false)
        }
    }

    private suspend fun activate(entry: StoredAccount, expectedId: Long? = entry.userId): Session {
        val existing = entry.id?.let(workspaces::get)
        val client = try {
            (existing?.client ?: zulip.connect(entry.account)).also {
                if (expectedId != null && expectedId != it.me.id) throw ChatFailure(Problem.Credentials)
            }
        } catch (e: ChatFailure) {
            if (entry.slot != null && (e.problem == Problem.Credentials || e.problem == Problem.Forbidden)) {
                DirectAlerts.stop(getApplication(), entry.slot)
                val storage = vault.offline(entry)
                storage.size?.let { storage.save(it, null) }
                storage.files.retain(emptySet())
                vault.forgetFeed(entry)
            }
            throw e
        }
        val id = WorkspaceId(entry.account.origin, client.me.id)
        // A recovery login must verify the original account before replacing any local data.
        if (mutable.value.recovering && id != saved.firstOrNull()?.id) throw ChatFailure(Problem.Credentials)
        if (entry.slot == null || entry !== saved.firstOrNull()) {
            val previous = saved.firstOrNull { it.id == id }
            val verified = StoredAccount(entry.account, client.me.id, previous?.slot ?: java.util.UUID.randomUUID())
            val replace = previous != null && (previous.account.key != entry.account.key || previous.account.email != entry.account.email)
            if (replace) workspaces[id]?.let {
                it.flushDrafts()
                it.viewPins.flush()
                if (it.draftSaveFailed.value) throw ChatFailure(Problem.Storage)
            }
            persist(listOf(verified) + saved.filterNot { it.id == null || it.id == verified.id })
            if (replace) {
                DirectAlerts.reconnect(requireNotNull(verified.slot))
                workspaces.remove(id)
            }
        }
        val slot = requireNotNull(saved.first().slot)
        val store = workspaces[id] ?: workspaces.open(id.origin, client, vault.drafts(saved.first(), client.me),
            vault.offline(saved.first()), vault.writer(saved.first()), vault.feed(saved.first()), vault.zoneDismissal(saved.first()),
            vault.viewPins(saved.first())) { removal ->
            // A read can finish after switching accounts. Bind it to the original login.
            viewModelScope.launch {
                try { alerts.clear(slot, removal) } catch (_: Exception) { ensureActive() }
            }
        }
        return Session(workspace = store, alertSlot = slot, alerts = BackgroundAlerts(viewModelScope) { alerts.perform(slot, it) })
    }

    fun chooseAccounts(show: Boolean) {
        val state = mutable.value
        if (show && !state.busy && !state.demo) unreads.refresh()
        if (!state.busy && !state.demo) mutable.value = state.copy(choosing = show,
            problem = Problem.Network.takeIf { !show && state.offline != null })
    }

    fun switchAccount(id: WorkspaceId) = attempt {
        val entry = saved.single { it.id == id }
        if (mutable.value.workspace == null) resumeSaved(entry) else activate(entry)
    }

    fun removeOther(id: WorkspaceId) = attempt {
        val state = mutable.value
        if (saved.firstOrNull()?.id != id && saved.any { it.id == id }) {
            persist(saved.filterNot { it.id == id })
            workspaces.remove(id)
        }
        state.copy(busy = false)
    }

    fun addAccount() {
        val state = mutable.value
        if (!state.busy && state.workspace != null && !state.demo) {
            mutable.value = state.copy(adding = true, choosing = false, problem = null)
        }
    }

    fun signInAgain() {
        val state = mutable.value
        val id = saved.firstOrNull()?.id ?: return
        if (state.busy || state.adding || state.demo || state.choosing || state.accounts.firstOrNull()?.id != id) return
        mutable.value = state.copy(adding = true, savedOrigin = id.origin)
        discover(id.origin)
    }

    fun discover(address: String, manual: Boolean = false) = attempt {
        val origin = mutable.value.savedOrigin ?: address
        val server = if (manual) LoginServer.manual(origin) else zulip.discover(origin)
        mutable.value.copy(busy = false, server = server, useKey = !server.password && server.providers.isEmpty())
    }

    fun changeServer() {
        val state = mutable.value
        if (state.busy) return
        if (browser != null) return cancelBrowser()
        if (state.jwtDialog) return showJwt(false)
        if (state.recovering) {
            mutable.value = state.copy(adding = false, server = null, useKey = false, problem = null,
                savedOrigin = state.savedOrigin.takeIf { state.workspace == null })
            return
        }
        mutable.value = if (state.server != null) state.copy(server = null, useKey = false, problem = null)
            else state.copy(adding = false, problem = null)
    }

    fun switchMethod() {
        val current = mutable.value
        val server = current.server ?: return
        if (!current.busy && !current.jwtDialog && browser == null && (server.password || server.providers.isNotEmpty())) {
            mutable.value = current.copy(useKey = !current.useKey, problem = null)
        }
    }

    internal fun beginBrowser(provider: LoginProvider, open: (String) -> Unit) {
        val current = mutable.value
        val server = current.server ?: return
        if (current.busy || current.useKey || current.jwtDialog || browser != null || provider !in server.providers) return
        val login = BrowserLogin(server, provider, SystemClock.elapsedRealtime())
        browser = login
        mutable.value = current.copy(browserProvider = provider.label, problem = null)
        expiry = viewModelScope.launch {
            delay(BrowserLogin.lifetimeMillis)
            if (browser === login) cancelBrowser(Problem.BrowserLogin)
        }
        try { open(login.launchUrl()) } catch (_: RuntimeException) { cancelBrowser(Problem.NoBrowser) }
    }

    internal fun cancelBrowser(problem: Problem? = null) {
        expiry?.cancel()
        browser?.close()
        browser = null
        mutable.value = mutable.value.copy(browserProvider = null, problem = problem)
    }

    internal fun browserCallback(url: String) {
        val login = browser ?: return
        expiry?.cancel()
        browser = null
        mutable.value = mutable.value.copy(browserProvider = null)
        attempt {
            val result = login.consume(url, SystemClock.elapsedRealtime())
            try {
                // A fresh credential always goes through users/me, even for an open account.
                activate(StoredAccount(result.account, null), expectedId = result.userId)
            } catch (e: ChatFailure) {
                if (e.problem == Problem.Credentials) throw ChatFailure(Problem.BrowserLogin)
                throw e
            }
        }
    }

    override fun onCleared() {
        browser?.close()
        super.onCleared()
    }

    internal fun showJwt(show: Boolean) {
        val state = mutable.value
        if (state.busy || browser != null || state.server?.jwtEndpoint != true) return
        mutable.value = state.copy(jwtDialog = show, problem = null)
    }

    internal suspend fun loginIcon(server: LoginServer): ByteArray? {
        if (session.value.server !== server) return null
        return zulip.loginIcon(server)?.takeIf { session.value.server === server }
    }

    internal fun signInJwt(server: LoginServer, token: String) {
        val current = mutable.value
        if (!current.jwtDialog || current.server !== server || !server.acceptsJwt(token)) return
        attempt {
            val result = zulip.jwt(server, token)
            activate(StoredAccount(result.account, null), expectedId = result.userId)
        }
    }

    fun signIn(username: String, secret: String) = attempt {
        val current = mutable.value
        if (current.jwtDialog) return@attempt current.copy(busy = false)
        val server = current.server ?: return@attempt Session()
        val account = if (!current.useKey) zulip.password(server, username, secret)
            else Account.create(server.origin, username, secret)
        activate(StoredAccount(account, null))
    }

    internal fun openLocal(load: suspend (Application, Workspaces) -> WorkspaceStore) = attempt {
        Session(workspace = load(getApplication(), workspaces), alertSlot = java.util.UUID.randomUUID(), alerts = alerts.localControl(viewModelScope))
    }

    fun signOut() = attempt(discardOffline = true) {
        if (LOCAL_WORKSPACES && mutable.value.demo) {
            try { alerts.removeLocal(requireNotNull(mutable.value.alertSlot)) } catch (_: Exception) { currentCoroutineContext().ensureActive() }
            workspaces.remove(WorkspaceId("demo", requireNotNull(mutable.value.workspace).client.me.id))
        } else {
            val first = saved.first()
            persist(saved.drop(1))
            first.id?.let(workspaces::remove)
        }
        resumeFirst()
    }

    private fun attempt(discardOffline: Boolean = false, block: suspend () -> Session) {
        if (mutable.value.busy || browser != null) return
        mutable.value = mutable.value.copy(busy = true, problem = null)
        viewModelScope.launch {
            val result = try {
                // Finish any offline edits before a reconnect can load the same draft slot.
                if (!discardOffline) mutable.value.offlineReplies?.flush()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value.copy(busy = false, preview = null, problem = (e as? ChatFailure)?.problem ?: Problem.Storage)
            }
            // This also covers a link received before sign-in or while adding its account.
            if (pending.value != null) result.workspace?.skipStartup()
            mutable.value = result.copy(accounts = saved.mapNotNull { entry ->
                entry.id?.let { AccountLabel(it, entry.account.email) }
            })
        }
    }
}
