package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class QuoteStep { Messages, Channels, Topic, People, Review }

data class SharedFile internal constructor(val file: Upload, val result: Attachment? = null, val uncertain: Boolean = false) {
    fun oversized(limitMiB: Int?) = result == null && limitMiB != null &&
        (limitMiB == 0 || (file.size ?: 0) > limitMiB * 1024L * 1024)
    override fun toString() = "SharedFile(uploaded=${result != null})"
}

data class QuotePanel internal constructor(
    val anchor: Long?,
    val step: QuoteStep,
    val selected: List<Message>,
    val choosing: Boolean,
    val excerpt: MessageInfo.Source? = null,
    val sharedText: String? = null,
    val files: List<SharedFile> = emptyList(),
    val uploading: Upload? = null,
    val channel: Channel? = null,
    val topics: List<Topic> = emptyList(),
    val posting: PostingIssue? = null,
    val people: List<Person> = emptyList(),
    val recipients: List<Person> = emptyList(),
    val destination: Conversation? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
) {
    val reply get() = selected.firstOrNull()?.conversation?.takeIf { to -> selected.all { it.conversation.key == to.key } }
    fun canPost(topic: String) = posting == null || posting == PostingIssue.RepliesOnly && topics.any { it.name.equals(topic, true) }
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
    private val canAppend: (Conversation) -> Boolean,
    private val append: (Conversation, Long?, Long?, String) -> Unit,
) {
    private val mutable = MutableStateFlow<QuotePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    /** Shares use the same reviewed audience as forwarding, but have no server message or permalink. */
    internal fun share(text: String, files: List<Upload>) {
        if (text.isBlank() && files.isEmpty()) return
        close()
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, sharedText = text, files = files.map { SharedFile(it) })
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
        if (panel.busy && panel.step == QuoteStep.Review && panel.files.isNotEmpty()) {
            mutable.value = panel.stopped()
            return
        }
        val step = when (panel.step) {
            QuoteStep.Messages -> return close()
            QuoteStep.Channels -> if (panel.choosing) QuoteStep.Messages else return close()
            QuoteStep.People, QuoteStep.Topic -> QuoteStep.Channels
            QuoteStep.Review -> if (panel.destination is Conversation.Direct) QuoteStep.People else QuoteStep.Topic
        }
        mutable.value = panel.copy(step = step, destination = null, busy = false, problem = null)
    }

    private fun at(step: QuoteStep) = mutable.value?.takeIf { it.step == step && !it.busy }

    fun exclude(file: SharedFile) {
        val panel = at(QuoteStep.Review) ?: return
        if (file !in panel.files || panel.files.size == 1 && panel.sharedText.isNullOrBlank()) return
        mutable.value = panel.copy(files = panel.files - file, problem = null)
    }

    private fun QuotePanel.stopped(problem: Problem? = null) = copy(busy = false, problem = problem, uploading = null,
        files = files.map { row ->
            if (row.file === uploading && (problem == null || problem == Problem.Network || problem == Problem.Server))
                row.copy(uncertain = true) else row
        })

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
        load(panel.copy(step = QuoteStep.Topic, channel = channel, topics = emptyList(), posting = PostingIssue.Checking))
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
            else {
                val channel = requireNotNull(panel.channel)
                val subscription = workspace().subscriptions[channel.id] ?: throw ChatFailure(Problem.QuoteUnavailable)
                val posting = PostingCheck(client).issue(channel, subscription)
                val topics = if (posting == null || posting == PostingIssue.RepliesOnly) client.topics(channel) else emptyList()
                panel.copy(topics = topics, posting = posting)
            }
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
        if (current.subscriptions[channel.id]?.channel != channel || current.topicIssue(chat) != null || !panel.canPost(chat.topic)) return
        mutable.value = panel.copy(step = QuoteStep.Review, destination = chat, problem = null)
    }

    private fun run(panel: QuotePanel, work: suspend () -> Unit) {
        mutable.value = panel.copy(busy = true, problem = null)
        request = scope.launch {
            try { work() } catch (e: Exception) {
                ensureActive()
                mutable.value = mutable.value?.stopped((e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    fun compose() = compose(null)

    /** Ambiguous writes need a second, explicit confirmation tied to this exact review. */
    fun compose(confirmed: QuotePanel?) {
        val panel = at(QuoteStep.Review) ?: at(QuoteStep.Messages) ?: return
        if (confirmed != null && confirmed !== panel || confirmed == null && panel.files.any { it.uncertain }) return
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
            validate(panel.destination)
            val draft = if (panel.files.isEmpty()) text else upload(panel, to, text)
            currentCoroutineContext().ensureActive()
            requireCurrent(panel.matches(workspace().quotable()))
            append(to, panel.anchor, panel.selected.firstOrNull()?.id?.takeIf { panel.destination == null }, draft)
            close()
        }
    }

    private suspend fun upload(panel: QuotePanel, to: Conversation, caption: String): String {
        var files = panel.files
        if (files.any { it.oversized(workspace().uploadLimitMiB) }) throw ChatFailure(Problem.UploadSize)
        for (row in panel.files) {
            if (row.result != null) continue
            val current = workspace()
            if (!canAppend(to) || !current.mutesLoaded || when (to) {
                    is Conversation.Direct -> to.people.any { it.id in current.mutedUsers }
                    is Conversation.Thread -> current.subscriptions[to.channel.id]?.channel != to.channel
                }) throw ChatFailure(Problem.QuoteUnavailable)
            mutable.value = panel.copy(busy = true, problem = null, files = files, uploading = row.file)
            val result = client.upload(row.file)
            currentCoroutineContext().ensureActive()
            files = files.map { if (it === row) row.copy(result = result, uncertain = false) else it }
            mutable.value = panel.copy(busy = true, problem = null, files = files)
        }
        if (panel.files != files) validate(to)
        return buildString {
            if (caption.isNotEmpty()) append(caption).append("\n\n")
            files.forEach { appendLine(requireNotNull(it.result).markdown()) }
        }
    }

    private suspend fun validate(destination: Conversation?) {
        val valid = when (destination) {
            is Conversation.Direct -> {
                // Historical identity lookups can include deactivated accounts.
                val active = client.people().toSet()
                destination.people.all { it in active && it.id !in workspace().mutedUsers }
            }
            is Conversation.Thread -> {
                val version = workspace().permissionVersion
                val fresh = client.subscriptions().singleOrNull { it.channel.id == destination.channel.id }
                if (fresh == null || PostingCheck(client).issue(destination, fresh) != null) throw ChatFailure(Problem.QuoteUnavailable)
                val current = workspace()
                current.permissionVersion == version && fresh.channel == destination.channel &&
                    current.subscriptions[destination.channel.id]?.channel == destination.channel &&
                    current.topicRules.canonical(destination.topic) == destination.topic && current.topicRules.issue(destination.topic, fresh.topics) == null
            }
            null -> true
        }
        currentCoroutineContext().ensureActive()
        if (!valid) throw ChatFailure(Problem.QuoteUnavailable)
    }
}

fun Workspace.quotable() = transcriptMessages().filterNot { it.collapsed || it.sender.id in mutedUsers || it.conversation.mutedDirect(mutedUsers) }
