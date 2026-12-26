package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class IntegrationField { Check, Checked, Text, Branches, Mapping }
data class IntegrationOption(val key: String, val label: String, val field: IntegrationField)
data class Integration(val name: String, val label: String, val events: List<String>, val options: List<IntegrationOption>) {
    val mapping get() = options.any { it.field == IntegrationField.Mapping }
}

data class IntegrationChannel(val channel: Channel, val topics: TopicPolicy)
data class IntegrationCatalog(val items: List<Integration>, val channels: List<IntegrationChannel>, val topicLimit: Int)
enum class IntegrationTopic { Automatic, Single, SlackChannels }

data class IntegrationForm(
    val integration: Integration,
    val channel: IntegrationChannel? = null, val mapping: Boolean = false,
    val mode: IntegrationTopic = IntegrationTopic.Automatic, val topic: String = "",
    val events: Set<String>? = null,
    val values: Map<String, String> = integration.options.filter { it.field == IntegrationField.Checked }.associate { it.key to "true" },
) {
    val direct get() = !mapping && channel == null
    val generalOnly get() = channel?.topics == TopicPolicy.GeneralOnly
    val requiresTopic get() = mapping || channel?.topics == TopicPolicy.RequireName
    val branches get() = values["branches"]?.split(',')?.map { it.trim() }.orEmpty()
    val validBranches get() = branches.all { it.isNotBlank() && it.none(Char::isWhitespace) }
    fun destination(next: IntegrationChannel?, map: Boolean = false) = copy(channel = next, mapping = map, topic = "",
        mode = if (map || next?.topics == TopicPolicy.GeneralOnly) IntegrationTopic.Single else IntegrationTopic.Automatic)
    fun value(key: String, text: String?) = copy(values = if (text == null) values - key else values + (key to text))
    fun valid(catalog: IntegrationCatalog): Boolean {
        if (integration !in catalog.items || channel != null && channel !in catalog.channels) return false
        if (mapping && (!integration.mapping || channel != null) || !validBranches) return false
        if (events != null && (events.isEmpty() || !integration.events.containsAll(events))) return false
        if (mode == IntegrationTopic.SlackChannels && (integration.name != "slack" || channel == null)) return false
        if (direct && mode != IntegrationTopic.Automatic || (mapping || generalOnly) && mode != IntegrationTopic.Single) return false
        if (mode != IntegrationTopic.Single) return topic.isEmpty()
        return topic.codePointCount(0, topic.length) <= catalog.topicLimit && (!requiresTopic || topic.isNotBlank()) &&
            (!generalOnly || topic.isEmpty()) && topic.none(Char::isISOControl)
    }
    override fun toString() = "IntegrationForm(${integration.name})"
}

fun UsersPanel.canIntegrate(me: Long, bot: OrganizationUser) = level >= 463 && bot.botKind == BotKind.Incoming &&
    UserAction.BotKey in actions(me, bot)

data class IntegrationPanel(val bot: OrganizationUser, val catalog: IntegrationCatalog? = null, val form: IntegrationForm? = null,
                            val loading: Boolean = false, val copying: Boolean = false, val copied: Boolean = false,
                            val changed: Boolean = false, val problem: Problem? = null)

class BotIntegrations internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                           private val directory: () -> UsersPanel?) {
    private val mutable = MutableStateFlow<IntegrationPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    fun open(bot: OrganizationUser) {
        if (mutable.value != null || !allowed(bot)) return
        mutable.value = IntegrationPanel(bot)
        reload()
    }

    private fun allowed(bot: OrganizationUser) = directory()?.let { !it.loading && it.canIntegrate(client.me.id, bot) } == true

    fun reload() {
        val panel = mutable.value ?: return
        request?.cancel()
        mutable.value = panel.copy(loading = true, copying = false, copied = false, problem = null)
        request = scope.launch {
            val result = try {
                val catalog = client.integrations(panel.bot)
                val form = panel.form
                val changed = form != null && (form.integration !in catalog.items || form.channel != null && form.channel !in catalog.channels)
                IntegrationPanel(panel.bot, catalog, form.takeUnless { changed }, changed = changed)
            } catch (failure: ChatFailure) {
                IntegrationPanel(panel.bot, form = panel.form, problem = failure.problem)
            }
            ensureActive()
            mutable.value = result
        }
    }

    fun edit(form: IntegrationForm) {
        val panel = mutable.value ?: return
        val catalog = panel.catalog ?: return
        if (!allowed(panel.bot) || panel.loading || panel.copying || form.integration !in catalog.items) return
        mutable.value = panel.copy(form = form, changed = false, copied = false, problem = null)
    }

    /** The URL is a credential; pass it directly to the sensitive clipboard without rendering or storing it. */
    fun copyUrl(copy: suspend (String) -> Unit) {
        val panel = mutable.value ?: return
        val form = panel.form ?: return
        val catalog = panel.catalog ?: return
        if (!allowed(panel.bot) || panel.loading || panel.copying || !form.valid(catalog)) return
        mutable.value = panel.copy(copying = true, copied = false, problem = null)
        request = scope.launch {
            val result = try {
                val url = client.integrationUrl(panel.bot.person.id, form)
                ensureActive()
                if (!allowed(panel.bot)) throw ChatFailure(Problem.Forbidden)
                copy(url)
                panel.copy(copied = true, problem = null)
            } catch (error: Exception) {
                ensureActive()
                panel.copy(copied = false, problem = (error as? ChatFailure)?.problem ?: Problem.Storage)
            }
            ensureActive()
            mutable.value = result
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
