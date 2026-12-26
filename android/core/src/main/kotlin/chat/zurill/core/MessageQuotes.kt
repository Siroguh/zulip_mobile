package chat.zurill.core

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
    val moving: LocalDraft? = null,
    val scheduled: Delivery? = null,
    val serverDraft: SavedText.Draft? = null,
    val displaced: LocalDraft? = null,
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
    val sameDestination get() = destination != null && ((moving?.key ?: serverDraft?.to?.key) == destination.key ||
        scheduled?.sameDestination(destination) == true)
    val awaitingFiles get() = sharedText == "" && files.isEmpty()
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
    private val drafts: LocalDrafts,
    private val cache: WorkspaceCache,
    private val openMoved: (Conversation) -> Unit,
    private val canAppend: (Conversation) -> Boolean,
    private val postingIssue: suspend (Conversation) -> PostingIssue?,
    private val append: (Conversation, Long?, Long?, String) -> Unit,
) {
    private val mutable = MutableStateFlow<QuotePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private val access = FileAccess(scope)

    private fun movableDraft(): LocalDraft? {
        val current = workspace()
        val chat = (current.screen as? Screen.Thread)?.chat ?: return null
        if (!current.mutesLoaded || current.inspection != null || current.sending || current.draft.isBlank() ||
            chat.mutedDirect(current.mutedUsers) || chat.key in current.topicMoves || current.deletingTopic == chat.key) return null
        return drafts[chat.key]?.takeIf { it.movable && it.text == current.draft && !drafts.sending(it.key) }
    }

    val canMoveDraft get() = movableDraft() != null

    fun moveDraft() {
        val draft = movableDraft() ?: return
        close()
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, moving = draft)
    }

    internal fun chooseScheduled(item: Delivery) {
        if (mutable.value != null || !workspace().mutesLoaded) return
        val chat = (item.target as? DeliveryTarget.Message)?.chat ?: return
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, scheduled = item,
            recipients = (chat as? Conversation.Direct)?.people.orEmpty())
    }

    internal fun acceptsScheduled(chat: Conversation) = workspace().acceptsScheduledDestination(chat)

    internal fun chooseDraftDestination(draft: SavedText.Draft) {
        if (mutable.value != null) return
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, serverDraft = draft)
    }

    /** Shares use the same reviewed audience as forwarding, but have no server message or permalink. */
    internal fun share(text: String, files: List<Upload>) {
        if (text.isBlank() && files.isEmpty()) return
        close()
        mutable.value = QuotePanel(null, QuoteStep.Channels, emptyList(), false, sharedText = text, files = files.map { SharedFile(it) })
    }

    /** A drop outside a composer needs a destination before anything can be uploaded. */
    fun dropFiles(visit: Long, count: Int, release: () -> Unit, document: suspend (Int) -> Upload) {
        val current = workspace()
        if (!scope.isActive || mutable.value != null || current.visit != visit || current.inspection != null ||
            current.uploadLimitMiB == 0 || count !in 1..MAX_UPLOAD_FILES) {
            release()
            return
        }
        access.hold(release)
        val panel = QuotePanel(null, QuoteStep.Channels, emptyList(), false, sharedText = "")
        run(panel) {
            val files = try { readSelection(count, document) } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                access.close()
                throw e
            }
            mutable.value = panel.copy(files = files)
        }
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
        access.close()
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
        val previous = panel.copy(step = step, destination = null, displaced = null, busy = false, problem = null,
            posting = panel.posting.takeIf { step == QuoteStep.Topic })
        when {
            step == QuoteStep.People && (cache.queue != null || panel.problem != null || panel.people.isEmpty()) -> people(previous)
            step == QuoteStep.Topic -> topics(previous)
            else -> mutable.value = previous
        }
    }

    private fun at(step: QuoteStep) = mutable.value?.takeIf { it.step == step && !it.busy && !it.awaitingFiles }

    fun exclude(file: SharedFile) {
        val panel = at(QuoteStep.Review) ?: return
        if (file !in panel.files || panel.files.size == 1 && panel.sharedText.isNullOrBlank()) return
        mutable.value = panel.copy(files = panel.files - file, problem = null)
    }

    private fun QuotePanel.stopped(problem: Problem? = null) = copy(busy = false, problem = problem, uploading = null,
        files = files.interrupted(uploading, problem))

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
        topics(panel.copy(step = QuoteStep.Topic, channel = channel))
    }

    private fun topics(panel: QuotePanel, verifySubscription: Boolean = false) {
        load(panel.copy(topics = emptyList(), posting = PostingIssue.Checking, busy = false, problem = null), verifySubscription)
    }

    internal fun receiveTopics(activity: Map<Long, TopicActivity>) {
        val panel = at(QuoteStep.Topic) ?: return
        val channel = panel.channel ?: return
        val update = activity[channel.id] ?: return
        if (panel.problem == null && (panel.posting == null || panel.posting == PostingIssue.RepliesOnly)) {
            mutable.value = panel.copy(topics = cache.cachedTopics(channel) ?: update.merge(panel.topics))
        }
    }

    fun direct() {
        val panel = at(QuoteStep.Channels) ?: return
        if (panel.sharedText != null && !workspace().mutesLoaded) return
        people(panel.copy(step = QuoteStep.People))
    }

    private fun people(panel: QuotePanel) {
        val cached = cache.directory.cached
        if (cached != null) mutable.value = panel.copy(people = cached, busy = false, problem = null)
        else load(panel.copy(people = emptyList(), busy = false, problem = null))
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (Change.AccessDenied in changes) return close()
        if (Change.Disconnected in changes) {
            if (panel.scheduled != null) return close()
            if (panel.step == QuoteStep.Topic || panel.step == QuoteStep.People) {
                request?.cancel()
                mutable.value = panel.copy(busy = false, problem = Problem.Network, people = emptyList(), topics = emptyList(),
                    posting = PostingIssue.Checking.takeIf { panel.step == QuoteStep.Topic })
            }
            return
        }
        if (panel.step == QuoteStep.Topic && changes.affectTopicList()) {
            request?.cancel()
            val verify = (Change.Channels in changes || Change.Registered in changes) && changes.none { it is Change.Subscriptions }
            return topics(panel, verify)
        }
        if (!changes.affectDirectory()) return
        if (panel.step == QuoteStep.People) {
            request?.cancel()
            people(panel.copy(posting = null))
        } else if (panel.people.isNotEmpty()) mutable.value = panel.copy(people = emptyList())
    }

    fun retry() {
        val panel = mutable.value?.takeIf { !it.busy && it.problem != null } ?: return
        if (panel.step == QuoteStep.People) people(panel) else if (panel.step == QuoteStep.Topic) topics(panel)
    }

    private fun load(panel: QuotePanel, verifySubscription: Boolean = false) = run(panel, start = CoroutineStart.UNDISPATCHED) {
        val result = if (panel.step == QuoteStep.People) panel.copy(people = cache.directory.load(client))
            else {
                val channel = requireNotNull(panel.channel)
                val subscription = if (verifySubscription) client.subscriptions().singleOrNull { it.channel == channel }
                    else workspace().subscriptions[channel.id]
                currentCoroutineContext().ensureActive()
                if (subscription == null || subscription.channel != channel) throw ChatFailure(Problem.QuoteUnavailable)
                val posting = PostingCheck(client).issue(channel, subscription)
                val topics = if (posting == null || posting == PostingIssue.RepliesOnly) cache.lookupTopics(channel, client) else emptyList()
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
        mutable.value = panel.copy(recipients = next, posting = null)
    }

    fun reviewPeople() {
        val panel = at(QuoteStep.People) ?: return
        if (panel.recipients.isEmpty() || panel.recipients.any { it !in panel.people || it.id in workspace().mutedUsers }) return
        val chat = Conversation.Direct.of(panel.recipients, client.me)
        if (workspace().messageRules.direct == null) return review(panel, chat)
        run(panel) {
            val issue = postingIssue(chat)
            currentCoroutineContext().ensureActive()
            if (issue == null) review(panel.copy(posting = null), chat) else mutable.value = panel.copy(posting = issue)
        }
    }

    fun reviewTopic(input: String) {
        val panel = at(QuoteStep.Topic) ?: return
        val channel = panel.channel ?: return
        val current = workspace()
        val chat = Conversation.Thread(channel, current.topicRules.canonical(input))
        if (current.subscriptions[channel.id]?.channel != channel || current.topicIssue(chat) != null || !panel.canPost(chat.topic)) return
        review(panel, chat)
    }

    private fun review(panel: QuotePanel, chat: Conversation) {
        mutable.value = panel.copy(step = QuoteStep.Review, destination = chat, problem = null,
            displaced = if (panel.moving != null) drafts[chat.key] else null)
    }

    /** A local move never appends text or carries a retry key across audiences. */
    fun confirmMove(review: QuotePanel) {
        val panel = at(QuoteStep.Review)?.takeIf { it === review && !it.sameDestination } ?: return
        val source = panel.moving ?: return
        val to = panel.destination ?: return
        val version = workspace().permissionVersion
        fun checkCurrent() {
            if (source !== movableDraft() || drafts[to.key] !== panel.displaced || !canAppend(to) ||
                workspace().permissionVersion != version) throw ChatFailure(Problem.QuoteUnavailable)
        }
        run(panel) {
            checkCurrent()
            validate(to)
            checkCurrent()
            drafts.move(source, to)
            close()
            openMoved(to)
        }
    }

    private fun run(panel: QuotePanel, start: CoroutineStart = CoroutineStart.DEFAULT, work: suspend () -> Unit) {
        mutable.value = panel.copy(busy = true, problem = null)
        request = scope.launch(start = start) {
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
        if (panel.moving != null || panel.scheduled != null || panel.serverDraft != null) return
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
            validate(panel.destination ?: (to as? Conversation.Direct))
            val draft = if (panel.files.isEmpty()) text else upload(panel, to, text)
            currentCoroutineContext().ensureActive()
            requireCurrent(panel.matches(workspace().quotable()))
            append(to, panel.anchor, panel.selected.firstOrNull()?.id?.takeIf { panel.destination == null }, draft)
            close()
        }
    }

    private suspend fun upload(panel: QuotePanel, to: Conversation, caption: String): String {
        val version = workspace().permissionVersion
        val files = client.uploadBatch(panel.files, { workspace().uploadLimitMiB }, checkDestination = {
            val current = workspace()
            if (current.permissionVersion != version || !canAppend(to) || !current.mutesLoaded || when (to) {
                    is Conversation.Direct -> to.people.any { it.id in current.mutedUsers }
                    is Conversation.Thread -> current.subscriptions[to.channel.id]?.channel != to.channel
                }) throw ChatFailure(Problem.QuoteUnavailable)
        }) { completed, uploading ->
            cache.uploads = null
            mutable.value = panel.copy(busy = true, problem = null, files = completed, uploading = uploading)
        }
        if (panel.files != files) validate(to)
        return buildString {
            if (caption.isNotEmpty()) append(caption).append("\n\n")
            appendLine(files.links())
        }
    }

    /** Recheck this grant after reading the server draft immediately before PATCH. */
    internal suspend fun validateDraftDestination(destination: Conversation): () -> Boolean {
        val valid = when (destination) {
            is Conversation.Direct -> destination.people.all { it.id > 0 }
            is Conversation.Thread -> destination.channel.id > 0 && '\u0000' !in destination.topic
        }
        if (!valid || !workspace().mutesLoaded) throw ChatFailure(Problem.QuoteUnavailable)
        validate(destination, freshDirect = true)
        val version = workspace().permissionVersion
        val rules = workspace().topicRules
        return {
            val current = workspace()
            current.permissionVersion == version && current.mutesLoaded && destination.key !in current.topicMoves &&
                current.deletingTopic != destination.key && when (destination) {
                    is Conversation.Direct -> destination.people.none { it.id in current.mutedUsers }
                    is Conversation.Thread -> current.topicRules == rules && current.topicIssue(destination) == null &&
                        current.subscriptions[destination.channel.id]?.channel == destination.channel
                }
        }
    }

    internal suspend fun validate(destination: Conversation?, freshDirect: Boolean = false) {
        val valid = when (destination) {
            is Conversation.Direct -> {
                // Historical identity lookups can include deactivated accounts.
                val version = workspace().permissionVersion
                val active = client.people().toSet()
                currentCoroutineContext().ensureActive()
                if (version == workspace().permissionVersion && destination.people.any { it !in active }) cache.directory.clear()
                val issue = if (freshDirect) PostingCheck(client).directDestination(destination, workspace().messageRules.direct)
                    else postingIssue(destination)
                issue == null && workspace().permissionVersion == version &&
                    destination.people.all { it in active && it.id !in workspace().mutedUsers }
            }
            is Conversation.Thread -> {
                val version = workspace().permissionVersion
                val fresh = client.subscriptions().singleOrNull { it.channel.id == destination.channel.id }
                if (fresh == null || fresh.channel != destination.channel || PostingCheck(client).issue(destination, fresh) != null) {
                    currentCoroutineContext().ensureActive()
                    if (workspace().permissionVersion == version) cache.invalidateConversation(destination)
                    throw ChatFailure(Problem.QuoteUnavailable)
                }
                val current = workspace()
                current.permissionVersion == version &&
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
