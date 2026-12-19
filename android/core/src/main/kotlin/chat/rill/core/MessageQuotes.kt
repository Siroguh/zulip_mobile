package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class QuoteStep { Messages, Channels, Topic, People, Review }

data class QuotePanel internal constructor(
    val anchor: Long?,
    val step: QuoteStep,
    val selected: List<Message>,
    val choosing: Boolean,
    val excerpt: MessageInfo.Source? = null,
    val sharedText: String? = null,
    val channel: Channel? = null,
    val topics: List<Topic> = emptyList(),
    val people: List<Person> = emptyList(),
    val recipients: List<Person> = emptyList(),
    val destination: Conversation? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
) {
    val reply get() = selected.firstOrNull()?.conversation?.takeIf { to -> selected.all { it.conversation.key == to.key } }
    fun matches(visible: List<Message>): Boolean {
        val latest = visible.associateBy { it.id }
        return selected.all { row ->
            val live = latest[row.id]
            live != null && live.sender == row.sender && live.conversation.key == row.conversation.key && live.html == row.html
        }
    }
    fun canChoose(person: Person, me: Person) = recipients.isEmpty() || (person.id == me.id) == (recipients.first().id == me.id)
    override fun toString() = "QuotePanel($step, ${selected.size} messages)"
}

/** A selection is a snapshot, not an instruction to follow edits, moves or changes in audience. */
class MessageQuotes internal constructor(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val workspace: () -> Workspace,
    private val append: (Conversation, Long?, Long?, String) -> Unit,
) {
    private val mutable = MutableStateFlow<QuotePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    /** Shares use the same reviewed audience as forwarding, but have no server message or permalink. */
    internal fun share(text: String) {
        if (text.isBlank()) return
        close()
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, sharedText = text)
    }

    internal fun open(id: Long, forward: Boolean, excerpt: MessageInfo.Source? = null) {
        val message = workspace().quotable().find { it.id == id } ?: return
        if (excerpt != null && excerpt.destination != message.conversation.key) return
        close()
        mutable.value = QuotePanel(id, if (forward) QuoteStep.Channels else QuoteStep.Messages, listOf(message), !forward, excerpt)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }

    fun back() {
        val panel = mutable.value ?: return
        request?.cancel()
        val step = when (panel.step) {
            QuoteStep.Messages -> return close()
            QuoteStep.Channels -> if (panel.choosing) QuoteStep.Messages else return close()
            QuoteStep.People, QuoteStep.Topic -> QuoteStep.Channels
            QuoteStep.Review -> if (panel.destination is Conversation.Direct) QuoteStep.People else QuoteStep.Topic
        }
        mutable.value = panel.copy(step = step, destination = null, busy = false, problem = null)
    }

    private fun at(step: QuoteStep) = mutable.value?.takeIf { it.step == step && !it.busy }

    fun toggle(id: Long) {
        val panel = at(QuoteStep.Messages) ?: return
        val rows = if (panel.selected.any { it.id == id }) panel.selected.filterNot { it.id == id }
            else (panel.selected + (workspace().quotable().find { it.id == id } ?: return)).sortedBy { it.id }
        mutable.value = panel.copy(selected = rows, problem = null)
    }

    fun forward() {
        val panel = at(QuoteStep.Messages)?.takeIf { it.selected.isNotEmpty() } ?: return
        mutable.value = panel.copy(step = QuoteStep.Channels, problem = null)
    }

    fun channel(channel: Channel) {
        val panel = at(QuoteStep.Channels) ?: return
        if (workspace().subscriptions[channel.id]?.channel != channel) return
        load(panel.copy(step = QuoteStep.Topic, channel = channel, topics = emptyList()))
    }

    fun direct() {
        val panel = at(QuoteStep.Channels) ?: return
        if (panel.sharedText != null && !workspace().mutesLoaded) return
        load(panel.copy(step = QuoteStep.People, people = emptyList()))
    }

    fun retry() {
        val panel = mutable.value?.takeIf { !it.busy && it.problem != null } ?: return
        if (panel.step == QuoteStep.People || panel.step == QuoteStep.Topic) load(panel)
    }

    private fun load(panel: QuotePanel) = run(panel) {
        val result = if (panel.step == QuoteStep.People) panel.copy(people = client.people().sortedBy { it.name.lowercase() })
            else panel.copy(topics = client.topics(requireNotNull(panel.channel)))
        currentCoroutineContext().ensureActive()
        mutable.value = result.copy(problem = null)
    }

    fun toggleRecipient(person: Person) {
        val panel = at(QuoteStep.People) ?: return
        val selected = panel.recipients
        val next = when {
            person in selected -> selected - person
            person !in panel.people || person.id in workspace().mutedUsers || selected.any { it.id == person.id } -> return
            !panel.canChoose(person, client.me) -> return
            else -> selected + person
        }
        mutable.value = panel.copy(recipients = next)
    }

    fun reviewPeople() {
        val panel = at(QuoteStep.People) ?: return
        if (panel.recipients.isEmpty() || panel.recipients.any { it !in panel.people || it.id in workspace().mutedUsers }) return
        mutable.value = panel.copy(step = QuoteStep.Review, destination = Conversation.Direct.of(panel.recipients, client.me))
    }

    fun reviewTopic(input: String) {
        val panel = at(QuoteStep.Topic) ?: return
        val channel = panel.channel ?: return
        val current = workspace()
        val chat = Conversation.Thread(channel, current.topicRules.canonical(input))
        if (current.subscriptions[channel.id]?.channel != channel || current.topicIssue(chat) != null) return
        mutable.value = panel.copy(step = QuoteStep.Review, destination = chat, problem = null)
    }

    private fun run(panel: QuotePanel, work: suspend () -> Unit) {
        mutable.value = panel.copy(busy = true, problem = null)
        request = scope.launch {
            try { work() } catch (e: Exception) {
                ensureActive()
                mutable.value = panel.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    fun compose() {
        val panel = at(QuoteStep.Review) ?: at(QuoteStep.Messages) ?: return
        val to = panel.destination ?: panel.reply ?: return
        run(panel) {
            fun requireCurrent(valid: Boolean) { if (!valid) throw ChatFailure(Problem.QuoteUnavailable) }
            requireCurrent(panel.matches(workspace().quotable()))
            // Read in order. Never insert a partial selection, even on a late failure.
            val text = panel.sharedText ?: buildString {
                for (row in panel.selected) {
                    val source = panel.excerpt?.text ?: client.source(row.id)
                    currentCoroutineContext().ensureActive()
                    val from = client.messageConversation(row.id)
                    currentCoroutineContext().ensureActive()
                    requireCurrent(from.key == row.conversation.key)
                    append(row.copy(conversation = from).quoted(source, client.me))
                }
            }
            when (val destination = panel.destination) {
                is Conversation.Direct -> {
                    // Historical identity lookups can include deactivated accounts.
                    val active = client.people().toSet()
                    requireCurrent(destination.people.all { it in active && it.id !in workspace().mutedUsers })
                }
                is Conversation.Thread -> {
                    val fresh = client.subscriptions().singleOrNull { it.channel.id == destination.channel.id }
                    val current = workspace()
                    requireCurrent(fresh?.channel == destination.channel && current.subscriptions[destination.channel.id]?.channel == destination.channel &&
                        current.topicRules.canonical(destination.topic) == destination.topic && current.topicRules.issue(destination.topic, fresh.topics) == null)
                }
                null -> Unit
            }
            currentCoroutineContext().ensureActive()
            requireCurrent(panel.matches(workspace().quotable()))
            append(to, panel.anchor, panel.selected.firstOrNull()?.id?.takeIf { panel.destination == null }, text)
            close()
        }
    }
}

fun Workspace.quotable() = transcriptMessages().filterNot { it.collapsed || it.sender.id in mutedUsers || it.conversation.mutedDirect(mutedUsers) }
