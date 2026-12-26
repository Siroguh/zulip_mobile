package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

fun UsersPanel.canExport(me: Long, bot: OrganizationUser): Boolean = level >= 463 &&
    !bot.botEmail.isNullOrBlank() && UserAction.BotKey in actions(me, bot) && when (bot.botKind) {
        BotKind.Generic -> true
        BotKind.Outgoing, BotKind.Incoming -> bot.botOwner == me
        else -> false
    }

fun UsersPanel.outgoingBots(me: Long) = users.filter { it.botKind == BotKind.Outgoing && canExport(me, it) }
    .sortedBy { it.person.id }

enum class ExportDestination { File, Clipboard }

data class BotExport(val bots: List<OrganizationUser>, val batch: Boolean, val saving: Boolean = false,
                     val completed: ExportDestination? = null, val problem: Problem? = null, val changed: Boolean = false) {
    val filename get() = if (batch) "botserverrc" else "zuliprc"
    val includesToken get() = bots.any { it.botKind == BotKind.Outgoing }
    fun current(panel: UsersPanel, me: Long) = !changed && if (batch) bots == panel.outgoingBots(me)
        else panel.canExport(me, bots.single())
}

/** Review identities only. Read credentials after the destination is chosen and never store them in UI state. */
class BotExports internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                      private val directory: () -> UsersPanel?) {
    private val mutable = MutableStateFlow<BotExport?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private val me get() = client.me.id

    fun open(bot: OrganizationUser? = null) {
        val panel = directory() ?: return
        if (panel.edit != null || panel.loading || mutable.value != null) return
        val targets = if (bot == null) panel.outgoingBots(me) else listOf(bot)
        val review = BotExport(targets, batch = bot == null)
        if (targets.isNotEmpty() && review.current(panel, me)) mutable.value = review
    }

    internal fun reconcile(panel: UsersPanel) {
        val review = mutable.value ?: return
        if (review.completed != null || review.current(panel, me)) return
        invalidate(review)
    }

    internal fun apply(changes: Set<Change>) {
        val review = mutable.value?.takeIf { it.saving } ?: return
        if (Change.People in changes || review.bots.any { Change.BotService(it.person.id) in changes }) invalidate(review)
    }

    private fun invalidate(review: BotExport) {
        request?.cancel()
        mutable.value = review.copy(saving = false, changed = true)
    }

    fun export(review: BotExport, destination: ExportDestination, write: suspend (String) -> Unit) {
        val panel = directory() ?: return
        if (review !== mutable.value || review.saving || review.completed != null || !review.current(panel, me)) return
        mutable.value = review.copy(saving = true, problem = null)
        request = scope.launch {
            val result = try {
                // The system picker may have been open while ownership or the set of bots changed.
                val latest = UsersPanel(client.organizationUsers(), level = panel.level)
                ensureActive()
                if (!review.current(latest, me)) review.copy(changed = true) else {
                    val content = config(review)
                    ensureActive()
                    write(content)
                    review.copy(completed = destination, problem = null)
                }
            } catch (error: Exception) {
                ensureActive()
                review.copy(problem = (error as? ChatFailure)?.problem ?: Problem.Storage)
            }
            ensureActive()
            mutable.value = result
        }
    }

    private suspend fun config(review: BotExport): String {
        val outgoing = review.bots.filter { it.botKind == BotKind.Outgoing }.map { it.person.id }.toSet()
        val services = if (outgoing.isEmpty()) emptyMap() else client.webhooks(outgoing)
        fun field(value: String?) = value?.takeIf { it.isNotBlank() && it.none { c -> c.isISOControl() || c.isWhitespace() } }
            ?: throw ChatFailure(Problem.Server)
        return buildString {
            for (bot in review.bots) {
                currentCoroutineContext().ensureActive()
                val id = bot.person.id
                appendLine(if (review.batch) "[]" else "[api]")
                appendLine("email=${field(bot.botEmail)}")
                appendLine("key=${field(client.botKey(id, regenerate = false).value)}")
                appendLine("site=${field(client.webOrigin)}")
                if (id in outgoing) appendLine("token=${field(services[id]?.token)}")
            }
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
