package chat.rill.android.account

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import chat.rill.core.*
import chat.rill.server.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class Session(
    val busy: Boolean = false,
    val problem: Problem? = null,
    val savedOrigin: String? = null,
    val server: LoginServer? = null,
    val usePassword: Boolean = false,
    val workspace: WorkspaceStore? = null,
    val demo: Boolean = false,
)

class SessionModel(application: Application) : AndroidViewModel(application) {
    private val vault = AccountVault(application)
    private val zulip = Zulip()
    private val mutable = MutableStateFlow(Session())
    val session = mutable.asStateFlow()
    private var workspaceScope: CoroutineScope? = null

    init { restore() }

    fun restore() = attempt {
        val saved = vault.load() ?: return@attempt Session()
        mutable.value = Session(busy = true, savedOrigin = saved.origin)
        open(zulip.connect(saved))
    }

    fun discover(address: String, manual: Boolean = false) = attempt {
        val server = if (manual) LoginServer.manual(address) else zulip.discover(address)
        Session(server = server, usePassword = server.password)
    }

    fun changeServer() {
        if (!mutable.value.busy && mutable.value.server != null) mutable.value = Session()
    }

    fun switchMethod() {
        val current = mutable.value
        if (!current.busy && current.server?.password == true) {
            mutable.value = current.copy(usePassword = !current.usePassword, problem = null)
        }
    }

    fun signIn(username: String, secret: String) = attempt {
        val current = mutable.value
        val server = current.server ?: return@attempt Session()
        val account = if (current.usePassword) zulip.password(server, username, secret)
            else Account.create(server.origin, username, secret)
        val client = zulip.connect(account)
        vault.save(account)
        open(client)
    }

    fun demo() = attempt {
        val client = withContext(Dispatchers.IO) {
            DemoClient(load = { name -> getApplication<Application>().assets.open(name).bufferedReader().use { it.readText() } })
        }
        open(client, demo = true)
    }

    private fun open(client: ChatClient, demo: Boolean = false): Session {
        val scope = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext.job))
        workspaceScope = scope
        return Session(workspace = WorkspaceStore(client, scope), demo = demo)
    }

    fun signOut() = attempt {
        if (!mutable.value.demo) vault.clear()
        workspaceScope?.cancel()
        workspaceScope = null
        Session()
    }

    private fun attempt(block: suspend () -> Session) {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true, problem = null)
        viewModelScope.launch {
            mutable.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value.copy(busy = false, problem = (e as? ChatFailure)?.problem ?: Problem.Storage)
            }
        }
    }
}
