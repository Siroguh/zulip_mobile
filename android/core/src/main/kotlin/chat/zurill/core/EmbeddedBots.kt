package chat.zurill.core

import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Only labels are presented. Neither the template values nor the installed configuration leave the adapter. */
class EmbeddedOptions(val name: String, val fields: List<String>) {
    override fun toString() = "EmbeddedOptions([redacted])"
}

class EmbeddedSnapshot(val id: Long, val options: EmbeddedOptions, values: Map<String, String>) {
    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    private val fingerprints = values.mapValues { fingerprint(it.value) }

    internal fun sameService(other: EmbeddedSnapshot) = id == other.id && options.name == other.options.name && options.fields == other.options.fields
    internal fun sameAs(other: EmbeddedSnapshot) = sameService(other) &&
        fingerprints.keys == other.fingerprints.keys && fingerprints.all { (key, hash) -> hash.contentEquals(other.fingerprints[key]) }

    internal fun matches(field: String, value: String) = fingerprint(value).contentEquals(fingerprints[field])
    override fun toString() = "EmbeddedSnapshot([redacted])"
}

enum class EmbeddedStep { Loading, Unavailable, Editing, Saving, Saved, Changed, Unconfirmed, Failed }
class EmbeddedPanel internal constructor(val bot: OrganizationUser, val step: EmbeddedStep, val problem: Problem? = null)

/** One protected dialog. The replacement is passed only on confirmation and never enters a state flow. */
class EmbeddedBots internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                        private val directory: () -> UsersPanel?) {
    private val mutable = MutableStateFlow<EmbeddedPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var original: EmbeddedSnapshot? = null
    private var submitted = false

    fun options(panel: EmbeddedPanel) = original?.options?.takeIf { panel === mutable.value && panel.step == EmbeddedStep.Editing }

    private fun allowed(bot: OrganizationUser) = directory()?.let {
        client.myKind != AccountKind.Bot && !it.loading && it.problem == null && it.edit == null && it.canConfigureEmbedded(client.me.id, bot)
    } == true

    private suspend fun read(bot: OrganizationUser): EmbeddedSnapshot? {
        val me = client.me.id
        val latest = UsersPanel(client.organizationUsersById(setOf(me, bot.person.id)))
        currentCoroutineContext().ensureActive()
        if (!allowed(bot) || !latest.canConfigureEmbedded(me, bot) || directory()?.current(latest.users.single { it.person.id == me }) != true)
            throw ChatFailure(Problem.DirectoryChanged)
        val snapshot = client.embeddedBot(bot.person.id)
        currentCoroutineContext().ensureActive()
        if (!allowed(bot) || snapshot != null && snapshot.id != bot.person.id) throw ChatFailure(Problem.DirectoryChanged)
        return snapshot
    }

    fun open(bot: OrganizationUser) {
        if (mutable.value != null || !allowed(bot)) return
        mutable.value = EmbeddedPanel(bot, EmbeddedStep.Loading)
        request = scope.launch {
            val result = try {
                original = read(bot)
                EmbeddedPanel(bot, if (original == null) EmbeddedStep.Unavailable else EmbeddedStep.Editing)
            } catch (failure: ChatFailure) {
                EmbeddedPanel(bot, EmbeddedStep.Failed, failure.problem)
            }
            ensureActive()
            mutable.value = result
        }
    }

    fun save(reviewed: EmbeddedPanel, field: String, value: String) {
        val before = original ?: return
        val bot = reviewed.bot
        if (field !in (options(reviewed)?.fields ?: return) || !allowed(bot) || '\u0000' in value) return
        original = null
        mutable.value = EmbeddedPanel(bot, EmbeddedStep.Saving)
        request = scope.launch {
            val result = try {
                val latest = read(bot)
                if (latest == null || !latest.sameAs(before)) throw ChatFailure(Problem.DirectoryChanged)
                if (!latest.matches(field, value)) {
                    submitted = true
                    val failure = try {
                        client.updateEmbeddedBot(latest, field, value)
                        null
                    } catch (error: ChatFailure) {
                        if (error.problem != Problem.Network && error.problem != Problem.Server) {
                            submitted = false
                            throw error
                        }
                        error
                    }
                    ensureActive()
                    // A lost response can follow a successful write. Never replay it.
                    val after = read(bot)
                    if (after == null || !after.sameService(before) || !after.matches(field, value))
                        throw failure ?: ChatFailure(Problem.Server)
                }
                EmbeddedPanel(bot, EmbeddedStep.Saved)
            } catch (failure: ChatFailure) {
                when {
                    submitted -> EmbeddedPanel(bot, EmbeddedStep.Unconfirmed, failure.problem)
                    failure.problem == Problem.DirectoryChanged -> EmbeddedPanel(bot, EmbeddedStep.Changed)
                    else -> EmbeddedPanel(bot, EmbeddedStep.Failed, failure.problem)
                }
            }
            ensureActive()
            submitted = false
            mutable.value = result
        }
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (Change.Disconnected in changes || Change.AccessDenied in changes || Change.Registered in changes ||
            Change.AccountChanged in changes || Change.People in changes) close()
        else if (!submitted && Change.BotService(panel.bot.person.id) in changes &&
            panel.step in setOf(EmbeddedStep.Editing, EmbeddedStep.Saving, EmbeddedStep.Loading)) {
            request?.cancel()
            original = null
            mutable.value = EmbeddedPanel(panel.bot, EmbeddedStep.Changed)
        }
    }

    fun close() {
        request?.cancel()
        request = null
        original = null
        submitted = false
        mutable.value = null
    }
}
