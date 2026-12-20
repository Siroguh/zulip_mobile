package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ChannelInfo(
    val channel: Channel,
    val description: String = "",
    val webPublic: Boolean = false,
    val sharedHistory: Boolean = true,
    val topics: TopicPolicy = TopicPolicy.Inherit,
    val folder: Long? = null,
    val defaultPush: Boolean? = null,
    val permissions: SubscriberPermissions = SubscriberPermissions(),
    val retention: MessageRetention? = null,
    val delete: DeleteGroups = DeleteGroups(),
    val move: MoveGroups = MoveGroups(),
    val post: GroupPermission? = null,
    val createTopic: GroupPermission? = null,
    val legacyPost: Int? = null,
    val codeTag: String? = null,
    val renderedDescription: String = "",
    val subscriberCount: Int? = null,
) {
    val posting get() = PostingRules(post, createTopic, legacyPost)
    fun descriptionBody() = renderedDescription.takeIf { it.isNotBlank() }?.let {
        MessageBody(it, hidePreviews = true, hideImages = true)
    }
    val descriptionPreview by lazy { descriptionBody()?.preview ?: description }
    fun matches(query: String) = channel.name.contains(query, true) || descriptionPreview.contains(query, true)
}

interface ChannelClient {
    suspend fun subscriptions(): List<Subscription>
    suspend fun channels(): List<Channel> = subscriptions().map { it.channel }
    suspend fun updateOptions(original: Subscription, options: ChannelOptions)
    suspend fun discover(): List<ChannelInfo>
    suspend fun defaultChannels(): List<DefaultChannel>
    suspend fun setDefaultChannel(id: Long, selected: Boolean)
    suspend fun channelInfo(id: Long): ChannelInfo
    suspend fun subscribers(id: Long): List<Person>
    suspend fun subscriberIds(id: Long): Set<Long> = subscribers(id).mapTo(mutableSetOf(), Person::id)
    suspend fun subscribe(channel: Channel, join: Boolean, user: Person? = null, notify: Boolean? = null)
    suspend fun createChannel(input: NewChannel): Channel
    suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo)
    suspend fun channelEmail(id: Long): String
    suspend fun archivedChannels(): List<ChannelInfo>
    suspend fun archive(id: Long, archived: Boolean)
}

sealed interface ChannelPanel {
    data class Loading(val channel: Channel, val joined: Boolean, val options: Boolean = false) : ChannelPanel
    data class Browse(val available: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Create(val input: NewChannel = NewChannel(), val choices: ChannelChoices? = null,
                      val directory: Map<Long, ChannelSubscriber> = emptyMap(), val picking: Boolean = false) : ChannelPanel
    data class Created(val channel: Channel) : ChannelPanel
    data class Details(val info: ChannelInfo, val joined: Boolean, val canSetPush: Boolean = false,
                       val policy: RetentionPolicy? = null, val canSetRetention: Boolean = false,
                       val retentionChanged: Boolean = false, val code: CodeSettings? = null,
                       val canSetCode: Boolean = false, val codeChanged: Boolean = false,
                       val administer: Boolean = false, val changed: Boolean = false,
                       val unsavedDescription: String? = null) : ChannelPanel
    data class Edit(val original: ChannelInfo, val input: ChannelInfo = original,
                    val nameLimit: Int? = null, val descriptionLimit: Int? = null, val joined: Boolean = true) : ChannelPanel {
        val trimmed get() = input.copy(channel = input.channel.copy(name = input.channel.name.trim()))
        val nameTooLong get() = nameLimit != null && input.channel.name.trim().let { it.codePointCount(0, it.length) > nameLimit }
        val descriptionTooLong get() = descriptionLimit != null && input.description.let { it.codePointCount(0, it.length) > descriptionLimit }
        val valid get() = input.channel.name.isNotBlank() && original != trimmed && !nameTooLong && !descriptionTooLong
    }
    data class Email(val details: Details, val address: String) : ChannelPanel
    data class Archived(val items: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Members(val details: Details, val people: List<Person>, val adding: Boolean, val canNotify: Boolean) : ChannelPanel
    data class Options(val original: Subscription, val input: ChannelOptions = original.options,
                       val reset: Map<ChannelAlert, Boolean>? = null, val changed: Boolean = false) : ChannelPanel {
        val valid get() = input != original.options && (input.color == original.options.color || input.validColor)

        // Keep local edits to untouched properties, but let a newer server value win on conflicts.
        internal fun review(fresh: Subscription, defaults: Map<ChannelAlert, Boolean>): Options {
            val before = original.options
            val now = fresh.options
            val staleReset = reset != null && (reset != defaults || before.alerts != now.alerts || before.muted != now.muted)
            val alerts = now.alerts + input.alerts.filter { (key, value) ->
                value != before.alerts[key] && now.alerts[key] == before.alerts[key] && !staleReset
            }
            return Options(fresh, now.copy(
                color = if (before.color == now.color) input.color else now.color,
                pinned = if (before.pinned == now.pinned) input.pinned else now.pinned,
                topicOrder = if (before.topicOrder == now.topicOrder) input.topicOrder else now.topicOrder,
                muted = if (!staleReset && before.muted == now.muted) input.muted else now.muted,
                alerts = alerts,
            ), reset.takeUnless { staleReset }, changed = true)
        }
    }
}

data class ChannelState(val panel: ChannelPanel, val busy: Boolean = false, val problem: Problem? = null)

class Channels(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val muted: () -> Set<Long>,
    private val defaults: () -> Map<ChannelAlert, Boolean>,
    private val optionsChanged: (Subscription) -> Unit,
    private val channelChanged: (ChannelInfo?) -> Unit,
    private val membershipChanged: (Channel?) -> Unit,
) {
    private val mutable = MutableStateFlow<ChannelState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var writing = false
    private var policy: ChannelCreationPolicy? = null
    private var retention: RetentionPolicy? = null
    private var choicesChanged = false
    private var featureLevel = 0
    private val pushSupported get() = featureLevel >= 507
    private var codeDefault: String? = null
    private var sites = emptyList<Playground>()
    private val code get() = codeDefault?.takeIf { featureLevel >= 530 }?.let { CodeSettings(it, sites) }
    private var detailsChanged = false
    private var returnToBrowse = false

    internal fun apply(changes: Set<Change>) {
        val level = changes.filterIsInstance<Change.UserPolicy>().singleOrNull()?.level
        val before = pushSupported
        val previousCode = code
        val tag = changes.filterIsInstance<Change.CodeDefault>().singleOrNull()
        val playgrounds = changes.filterIsInstance<Change.Playgrounds>().singleOrNull()
        if (tag != null || Change.Registered in changes) codeDefault = tag?.tag
        if (playgrounds != null || Change.Registered in changes) sites = playgrounds?.items.orEmpty()
        if (level != null || Change.Registered in changes) {
            featureLevel = level ?: 0
            val state = mutable.value
            val panel = state?.panel
            if (panel is ChannelPanel.Members) mutable.value = state.copy(panel = panel.copy(canNotify = canNotifySubscriber(featureLevel, panel.adding)))
        }
        val next = changes.filterIsInstance<Change.Retention>().singleOrNull()
        if (next != null || Change.Registered in changes) retention = next?.policy
        val refresh = next != null || before != pushSupported || Change.Registered in changes || Change.People in changes || Change.AccountChanged in changes ||
            previousCode != code || Change.Groups in changes
        if (refresh || Change.Channels in changes) {
            val panel = mutable.value?.panel
            if (panel is ChannelPanel.Details && mutable.value?.busy == false) details(panel.info.channel, panel.joined)
            else if (panel is ChannelPanel.Details || panel is ChannelPanel.Edit || panel is ChannelPanel.Loading && !panel.options) detailsChanged = true
        }
        val update = changes.filterIsInstance<Change.ChannelCreation>().singleOrNull()
        if (update != null || Change.Registered in changes) policy = update?.policy
        else if (Change.Groups !in changes && !refresh) return
        if (mutable.value?.panel is ChannelPanel.Create) {
            if (writing) choicesChanged = true else loadChoices()
        }
    }

    fun close() {
        request?.cancel()
        writing = false
        choicesChanged = false
        detailsChanged = false
        returnToBrowse = false
        mutable.value = null
    }

    fun back() {
        if (writing) return
        val panel = mutable.value?.panel
        if (panel is ChannelPanel.Create && panel.picking) {
            request?.cancel()
            mutable.value = ChannelState(panel.copy(picking = false))
            if (panel.choices == null) loadChoices()
            return
        }
        val browsing = returnToBrowse
        when (panel) {
            is ChannelPanel.Members -> details(panel.details.info.channel, panel.details.joined)
            is ChannelPanel.Edit -> details(panel.original.channel, panel.joined)
            is ChannelPanel.Email -> details(panel.details.info.channel, panel.details.joined)
            is ChannelPanel.Archived -> browse()
            is ChannelPanel.Create -> browse()
            is ChannelPanel.Details, is ChannelPanel.Loading -> if (browsing) browse() else close()
            else -> close()
        }
    }

    fun browse() {
        close()
        mutable.value = ChannelState(ChannelPanel.Browse())
        run {
            val joined = client.channels().mapTo(mutableSetOf()) { it.id }
            ChannelPanel.Browse(client.discover().filterNot { it.channel.id in joined }.sortedBy { it.channel.name.lowercase() })
        }
    }

    fun details(channel: Channel, joined: Boolean) {
        val browsing = mutable.value?.panel is ChannelPanel.Browse || returnToBrowse
        close()
        returnToBrowse = browsing
        mutable.value = ChannelState(ChannelPanel.Loading(channel, joined))
        run { loadDetails(channel.id, joined) }
    }

    private suspend fun loadDetails(id: Long, joined: Boolean): ChannelPanel.Details {
        do {
            detailsChanged = false
            val info = client.channelInfo(id)
            val push = pushSupported && info.defaultPush != null
            val editable = info.retention != null && retention?.customizable == true
            val languages = code.takeIf { info.codeTag != null }
            val role = try { client.currentRole() } catch (_: ChatFailure) { null }
            val admin = role == UserRole.Owner || role == UserRole.Administrator
            val administer = admin || (role == UserRole.Member || role == UserRole.Moderator) &&
                canAdminister(info.permissions.administer)
            currentCoroutineContext().ensureActive()
            if (!detailsChanged) return ChannelPanel.Details(info, joined, push && admin, retention, editable && role == UserRole.Owner,
                code = languages, canSetCode = languages != null && administer, administer = administer)
        } while (true)
    }

    private suspend fun canAdminister(grant: GroupPermission?): Boolean {
        if (grant == null) return false
        if (client.me.id in grant.users) return true
        if (grant.groups.isEmpty()) return false
        val groups = try { client.groups() } catch (_: ChatFailure) { return false }
        return GroupDirectory(groups.associateBy { it.id }, emptyList()).allows(grant, client.me.id)
    }

    fun changeCode(reviewed: ChannelPanel.Details, tag: String) {
        if (reviewed !== mutable.value?.panel || !reviewed.canSetCode || reviewed.code?.supports(tag) != true || reviewed.info.codeTag == tag) return
        run(write = true) {
            val id = reviewed.info.channel.id
            val fresh = loadDetails(id, reviewed.joined)
            if (!fresh.canSetCode || fresh.code != reviewed.code || fresh.info.channel != reviewed.info.channel ||
                fresh.info.codeTag != reviewed.info.codeTag) return@run fresh.copy(codeChanged = true)
            val failure = try {
                client.editChannel(fresh.info, fresh.info.copy(codeTag = tag))
                null
            } catch (e: ChatFailure) { e }
            val latest = loadDetails(id, reviewed.joined)
            if (latest.info.codeTag == fresh.info.codeTag && latest.canSetCode && latest.code == fresh.code)
                throw failure ?: ChatFailure(Problem.Server)
            latest.copy(codeChanged = latest.info.codeTag != tag)
        }
    }

    fun changeRetention(reviewed: ChannelPanel.Details, value: MessageRetention) {
        if (reviewed != mutable.value?.panel || !reviewed.canSetRetention || reviewed.info.retention == value) return
        run(write = true) {
            val id = reviewed.info.channel.id
            val fresh = loadDetails(id, reviewed.joined)
            if (!fresh.canSetRetention || fresh.policy != reviewed.policy || fresh.info.channel != reviewed.info.channel ||
                fresh.info.retention != reviewed.info.retention) return@run fresh.copy(retentionChanged = true)
            val updated = fresh.info.copy(retention = value)
            try {
                client.editChannel(fresh.info, updated)
            } catch (failure: ChatFailure) {
                val latest = try { loadDetails(id, reviewed.joined) } catch (_: ChatFailure) { throw failure }
                if (latest.info.retention == fresh.info.retention && latest.canSetRetention && latest.policy == fresh.policy) throw failure
                return@run latest.copy(retentionChanged = latest.info.retention != value)
            }
            if (detailsChanged) loadDetails(id, reviewed.joined) else fresh.copy(info = updated)
        }
    }

    fun changeDefaultPush(reviewed: ChannelPanel.Details) {
        if (reviewed != mutable.value?.panel || !reviewed.canSetPush || !pushSupported) return
        val before = reviewed.info.defaultPush ?: return
        run(write = true) {
            val id = reviewed.info.channel.id
            val fresh = loadDetails(id, reviewed.joined)
            if (!fresh.canSetPush || fresh.info.channel != reviewed.info.channel || fresh.info.defaultPush != before) return@run fresh
            val updated = fresh.info.copy(defaultPush = !before)
            try {
                client.editChannel(fresh.info, updated)
            } catch (failure: ChatFailure) {
                // A lost response must not prompt a second change if the server already applied it.
                val latest = try { loadDetails(id, reviewed.joined) } catch (_: ChatFailure) { throw failure }
                if (latest.info.defaultPush == before && latest.canSetPush) throw failure
                return@run latest
            }
            if (detailsChanged) loadDetails(id, reviewed.joined) else fresh.copy(info = updated)
        }
    }

    fun startCreation() {
        if (mutable.value?.panel !is ChannelPanel.Browse || mutable.value?.busy == true) return
        mutable.value = ChannelState(ChannelPanel.Create())
        loadChoices()
    }

    fun loadChoices() {
        val panel = mutable.value?.panel as? ChannelPanel.Create ?: return
        if (writing) return
        request?.cancel()
        mutable.value = ChannelState(panel.copy(choices = null))
        val rules = policy ?: return
        run {
            val choices = rules.resolve(client, pushSupported, retention).copy(code = code)
            val initial = panel.input == NewChannel() && panel.choices == null
            val input = if (initial && choices.access == listOf(ChannelAccess.Private)) panel.input.withAccess(ChannelAccess.Private) else panel.input
            val directory = if (panel.picking || input.subscribers.others.isNotEmpty()) client.channelCandidates() else emptyMap()
            panel.copy(input = input, choices = choices, directory = directory)
        }
    }

    fun pickSubscribers() {
        val panel = mutable.value?.takeUnless { it.busy }?.panel as? ChannelPanel.Create ?: return
        mutable.value = ChannelState(panel.copy(picking = true))
        run { panel.copy(picking = true, directory = client.channelCandidates()) }
    }

    fun selectSubscribers(selection: InitialSubscribers) {
        val panel = mutable.value?.takeUnless { it.busy || it.problem != null }?.panel as? ChannelPanel.Create ?: return
        if (!panel.picking || !selection.valid(panel.directory, muted())) return
        mutable.value = ChannelState(panel.copy(input = panel.input.copy(subscribers = selection), picking = false))
    }

    fun edit(input: NewChannel) {
        val panel = mutable.value?.takeUnless { it.busy }?.panel as? ChannelPanel.Create ?: return
        mutable.value = ChannelState(panel.copy(input = input))
    }

    fun editChannel(input: ChannelInfo) {
        val panel = mutable.value?.takeUnless { it.busy }?.panel ?: return
        val original = when (panel) {
            is ChannelPanel.Details -> panel.info.takeIf { panel.administer && (panel.joined || featureLevel >= 349) }
            is ChannelPanel.Edit -> panel.original
            else -> null
        } ?: return
        val joined = if (panel is ChannelPanel.Details) panel.joined else (panel as ChannelPanel.Edit).joined
        val metadata = original.copy(channel = original.channel.copy(name = input.channel.name),
            description = input.description, folder = input.folder)
        val allowed = if (!joined) metadata else metadata.copy(channel = metadata.channel.copy(private = input.channel.private),
            webPublic = input.webPublic, sharedHistory = input.sharedHistory, topics = input.topics)
        if (input == allowed) mutable.value = ChannelState(ChannelPanel.Edit(original, input, policy?.nameLimit, policy?.descriptionLimit, joined))
    }

    fun saveChannel() {
        val panel = mutable.value?.panel as? ChannelPanel.Edit ?: return
        if (!panel.valid) return
        run(write = true) {
            val id = panel.original.channel.id
            val joined = client.subscriptions().any { it.channel.id == id }
            val fresh = loadDetails(id, joined)
            // Membership changes and re-rendered Markdown do not change the settings being edited.
            fun ChannelInfo.comparable() = copy(subscriberCount = null, renderedDescription = "")
            if (!fresh.administer || joined != panel.joined || !joined && featureLevel < 349 ||
                fresh.info.comparable() != panel.original.comparable() ||
                !panel.copy(nameLimit = policy?.nameLimit, descriptionLimit = policy?.descriptionLimit).valid)
                return@run fresh.copy(changed = true, unsavedDescription = panel.input.description.takeIf { it != panel.original.description })
            val updated = panel.trimmed.copy(subscriberCount = fresh.info.subscriberCount,
                renderedDescription = if (panel.input.description == fresh.info.description) fresh.info.renderedDescription else "")
            try {
                client.editChannel(fresh.info, updated)
            } catch (failure: ChatFailure) {
                val latest = try { loadDetails(id, joined) } catch (_: ChatFailure) { throw failure }
                if (latest.info.comparable() != updated.comparable()) throw failure
                if (!joined) return@run latest
            }
            currentCoroutineContext().ensureActive()
            if (!joined) return@run loadDetails(id, false)
            channelChanged(updated)
            null
        }
    }

    fun email() {
        val details = mutable.value?.panel as? ChannelPanel.Details ?: return
        run { ChannelPanel.Email(details, client.channelEmail(details.info.channel.id)) }
    }

    fun archived() {
        close()
        mutable.value = ChannelState(ChannelPanel.Archived())
        run { ChannelPanel.Archived(client.archivedChannels().sortedBy { it.channel.name.lowercase() }) }
    }

    fun archive(channel: Channel) {
        val panel = mutable.value?.panel
        val restoring = panel is ChannelPanel.Archived && panel.items.any { it.channel == channel }
        if (!restoring && (panel !is ChannelPanel.Details || !panel.joined || !panel.administer || panel.info.channel != channel)) return
        run(write = true) {
            if (!restoring) {
                val fresh = loadDetails(channel.id, true)
                if (!fresh.administer || fresh.info.channel != channel) return@run fresh.copy(changed = true)
            }
            client.archive(channel.id, !restoring)
            currentCoroutineContext().ensureActive()
            channelChanged(null)
            null
        }
    }

    fun options(channel: Channel) {
        close()
        mutable.value = ChannelState(ChannelPanel.Loading(channel, joined = true, options = true))
        run {
            val subscription = client.subscriptions().singleOrNull { it.channel.id == channel.id }
                ?: throw ChatFailure(Problem.Forbidden)
            ChannelPanel.Options(subscription)
        }
    }

    fun editOptions(input: ChannelOptions) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        val panel = state.panel as? ChannelPanel.Options ?: return
        if (input.topicOrder != panel.original.options.topicOrder && featureLevel < 525) return
        val reset = panel.reset?.takeIf { panel.input.muted == input.muted && panel.input.alerts == input.alerts }
        mutable.value = ChannelState(panel.copy(input = input, reset = reset, changed = false))
    }

    fun resetNotifications(reviewed: ChannelPanel.Options, values: Map<ChannelAlert, Boolean>) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        if (state.panel != reviewed || values != defaults()) return
        val input = reviewed.input.resetNotifications(reviewed.original.options, values)
        mutable.value = ChannelState(reviewed.copy(input = input, reset = values, changed = false))
    }

    fun saveOptions() {
        val panel = mutable.value?.panel as? ChannelPanel.Options ?: return
        if (!panel.valid) return
        run(write = true) {
            suspend fun latest(): Subscription {
                val subscription = client.subscriptions().singleOrNull { it.channel.id == panel.original.channel.id }
                    ?: throw ChatFailure(Problem.Forbidden)
                currentCoroutineContext().ensureActive()
                return subscription
            }
            val fresh = latest()
            val values = defaults()
            if (fresh != panel.original || panel.reset != null && panel.reset != values) {
                optionsChanged(fresh)
                return@run panel.review(fresh, values)
            }
            if (panel.input.topicOrder != panel.original.options.topicOrder && featureLevel < 525) throw ChatFailure(Problem.Forbidden)
            try {
                client.updateOptions(fresh, panel.input)
            } catch (failure: ChatFailure) {
                val after = try { latest() } catch (_: ChatFailure) { throw failure }
                if (after == fresh) throw failure
                optionsChanged(after)
                return@run if (after.options == panel.input) null else panel.review(after, defaults())
            }
            currentCoroutineContext().ensureActive()
            optionsChanged(panel.original.copy(options = panel.input))
            null
        }
    }

    fun create() {
        val panel = mutable.value?.panel as? ChannelPanel.Create ?: return
        val input = panel.input
        if (panel.picking || panel.choices?.valid(input) != true || !input.subscribers.valid(panel.directory, muted())) return
        run(write = true) {
            if (input.codeTag.isNotEmpty()) {
                val latest = policy?.resolve(client, pushSupported, retention)?.copy(code = code)
                if (choicesChanged || latest != panel.choices) throw ChatFailure(Problem.Forbidden)
            }
            if (input.subscribers.others.isNotEmpty()) {
                val directory = client.channelCandidates()
                currentCoroutineContext().ensureActive()
                if (choicesChanged) throw ChatFailure(Problem.Forbidden)
                if (!input.subscribers.valid(directory, muted())) return@run panel.copy(directory = directory)
            }
            if (input.retention != MessageRetention.Inherit && (client.currentRole() != UserRole.Owner || choicesChanged ||
                panel.choices.retention != retention)) throw ChatFailure(Problem.Forbidden)
            currentCoroutineContext().ensureActive()
            val created = client.createChannel(input.copy(name = input.name.trim()))
            currentCoroutineContext().ensureActive()
            if (!input.subscribers.includeMe) return@run ChannelPanel.Created(created)
            val options = if (input.defaultPush) ChannelOptions(alerts = mapOf(ChannelAlert.Push to true)) else ChannelOptions()
            optionsChanged(Subscription(created, options, input.topics, input.folder))
            membershipChanged(created)
            null
        }
    }

    fun members(adding: Boolean = false) {
        val details = when (val panel = mutable.value?.panel) {
            is ChannelPanel.Details -> panel
            is ChannelPanel.Members -> panel.details
            else -> return
        }
        run {
            val members = client.subscribers(details.info.channel.id)
            val people = if (!adding) members else {
                val ids = members.mapTo(mutableSetOf()) { it.id }
                client.people().filterNot { it.id in ids || it.id == client.me.id }
            }
            ChannelPanel.Members(details, people.sortedBy { it.name.lowercase() }, adding, canNotifySubscriber(featureLevel, adding))
        }
    }

    fun changeMembership(person: Person? = null, notify: Boolean? = null) {
        val panel = mutable.value?.panel
        val details = when (panel) {
            is ChannelPanel.Details -> panel.takeIf { person == null }
            is ChannelPanel.Members -> panel.details.takeIf { person != null && person in panel.people && person.id != client.me.id }
            else -> null
        } ?: return
        val joining = if (panel is ChannelPanel.Members) panel.adding else !details.joined
        if (notify != null && (person == null || !canNotifySubscriber(featureLevel, joining))) return
        val channel = details.info.channel
        run(write = true) {
            client.subscribe(channel, joining, person, notify)
            currentCoroutineContext().ensureActive()
            if (panel is ChannelPanel.Members) panel.copy(people = panel.people - requireNotNull(person))
            else {
                if (joining) optionsChanged(Subscription(channel, topics = details.info.topics, folder = details.info.folder, posting = details.info.posting))
                membershipChanged(channel.takeIf { joining })
                null
            }
        }
    }

    private fun run(write: Boolean = false, block: suspend () -> ChannelPanel?) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        writing = write
        mutable.value = state.copy(busy = true, problem = null)
        request = scope.launch {
            try {
                val next = block()
                ensureActive()
                mutable.value = next?.let { ChannelState(it) }
            } catch (e: Exception) {
                ensureActive()
                val failure = (e as? ChatFailure)?.problem ?: Problem.Server
                if (choicesChanged && state.panel is ChannelPanel.Create) {
                    choicesChanged = false
                    writing = false
                    val panel = state.panel.copy(choices = null)
                    mutable.value = ChannelState(panel, busy = true)
                    val choices = try { policy?.resolve(client, pushSupported, retention)?.copy(code = code) } catch (_: ChatFailure) { null }
                    ensureActive()
                    mutable.value = ChannelState(panel.copy(choices = choices), problem = failure)
                } else mutable.value = state.copy(problem = failure)
            } finally {
                if (isActive) writing = false
            }
        }
    }
}

internal fun canNotifySubscriber(level: Int, adding: Boolean) = level >= if (adding) 397 else 515
