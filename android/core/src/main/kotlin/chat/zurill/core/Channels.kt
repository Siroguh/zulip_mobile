package chat.zurill.core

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
    val isDefault: Boolean? = null,
    val weeklyTraffic: Int? = null,
) {
    val posting get() = PostingRules(post, createTopic, legacyPost)
    fun descriptionBody() = renderedDescription.takeIf { it.isNotBlank() }?.let {
        MessageBody(it, hidePreviews = true, hideImages = true)
    }
    private val preview = lazy(LazyThreadSafetyMode.PUBLICATION) { descriptionBody()?.preview ?: description }
    val descriptionPreview by preview
    internal val cachedDescription: String? get() = when {
        preview.isInitialized() -> descriptionPreview
        renderedDescription.isBlank() -> description
        else -> null
    }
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
    suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean?
    suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean?
    suspend fun createChannel(input: NewChannel): Channel
    suspend fun subscriptionCreationChoices(level: Int): ChannelChoices = throw ChatFailure(Problem.Forbidden)
    /** Return null for a name collision. After beginWrite, failures have an uncertain outcome. */
    suspend fun createViaSubscription(input: NewChannel, reviewed: ChannelChoices, beginWrite: () -> Unit): Subscription? =
        throw ChatFailure(Problem.Forbidden)
    suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo)
    suspend fun channelEmail(id: Long, senderId: Long? = null): ChannelEmailAddress?
    suspend fun archivedChannels(): List<ChannelInfo>
    suspend fun archive(id: Long, archived: Boolean)
}

sealed interface ChannelPanel {
    data class Loading(val channel: Channel, val joined: Boolean, val options: Boolean = false) : ChannelPanel
    data class Browse(val available: List<ChannelInfo> = emptyList()) : ChannelPanel {
        // Stable sorts keep alphabetical ties and put unknown values after known zeroes.
        // Build once per directory, before any keyword or folder filtering.
        private val activity = available.takeIf { rows -> rows.any { it.weeklyTraffic != null } }
            ?.sortedByDescending { it.weeklyTraffic }
        private val subscribers = available.takeIf { rows -> rows.any { it.subscriberCount != null } }
            ?.sortedByDescending { it.subscriberCount }

        fun supports(order: DiscoveryOrder) = when (order) {
            DiscoveryOrder.Name -> true
            DiscoveryOrder.Activity -> activity != null
            DiscoveryOrder.Subscribers -> subscribers != null
        }

        fun rows(filter: DiscoveryFilter): List<ChannelInfo> {
            val ordered = when (filter.order) {
                DiscoveryOrder.Name -> available
                DiscoveryOrder.Activity -> activity ?: available
                DiscoveryOrder.Subscribers -> subscribers ?: available
            }
            val folder = filter.folder ?: return ordered
            return ordered.filter { it.folder == folder.id }
        }
    }
    data class Create(val input: NewChannel = NewChannel(), val choices: ChannelChoices? = null,
                      val subscribers: SubscriberDirectory = SubscriberDirectory(),
                      val copied: Map<Long, MemberSource> = emptyMap(), val subscriberDraft: InitialSubscriberDraft? = null,
                      val grants: ChannelPermissionChoices? = null, val editingRules: Boolean = false,
                      val changed: Boolean = false, val announcementChanged: Boolean = false, val submitting: Boolean = false,
                      val issue: CreationIssue? = null) : ChannelPanel {
        val directory get() = subscribers.candidates
        val picking get() = subscriberDraft != null
        val validRules get() = input.permissions.isEmpty() || grants?.valid(input) == true
        internal fun checkAnnouncement(destination: Long?): Create =
            if (!input.announce || destination != null && destination == choices?.announcementChannel) this
            else copy(input = input.copy(announce = false), announcementChanged = true)
    }
    data class Created(val channel: Channel) : ChannelPanel
    data class Details(val info: ChannelInfo, val joined: Boolean, val canSetPush: Boolean = false,
                       val policy: RetentionPolicy? = null, val canSetRetention: Boolean = false,
                       val retentionChanged: Boolean = false, val code: CodeSettings? = null,
                       val canSetCode: Boolean = false, val codeChanged: Boolean = false,
                       val administer: Boolean = false, val changed: Boolean = false,
                        val unsavedDescription: String? = null, val editing: ChannelEditPolicy = ChannelEditPolicy(),
                        val canAdd: Boolean = false, val canEmail: Boolean = false) : ChannelPanel
    data class Edit(val original: ChannelInfo, val input: ChannelInfo = original,
                    val nameLimit: Int? = null, val descriptionLimit: Int? = null, val joined: Boolean = true,
                    val editing: ChannelEditPolicy = ChannelEditPolicy(), val namedTopics: Boolean = false) : ChannelPanel {
        val trimmed get() = input.copy(channel = input.channel.copy(name = input.channel.name.trim()))
        val nameTooLong get() = nameLimit != null && input.channel.name.trim().let { it.codePointCount(0, it.length) > nameLimit }
        val descriptionTooLong get() = descriptionLimit != null && input.description.let { it.codePointCount(0, it.length) > descriptionLimit }
        val valid get() = input.channel.name.isNotBlank() && original != trimmed && !nameTooLong && !descriptionTooLong &&
            editing.allows(original, input) && !(namedTopics && input.topics == TopicPolicy.GeneralOnly)
    }
    data class Email(val details: Details, val senders: List<Person> = emptyList(), val sender: Person? = null,
                     val options: ChannelEmailOptions = ChannelEmailOptions(), val base: ChannelEmailAddress? = null,
                     val unavailable: Boolean = false, val changed: Boolean = false, val copied: Boolean = false) : ChannelPanel {
        val address get() = base?.format(options)
    }
    class Permissions(val access: ChannelPermissions, val changed: Boolean = false,
                           val saved: ChannelRule? = null) : ChannelPanel
    data class Archived(val items: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Members(val details: Details, val people: List<Person>, val adding: Boolean, val canNotify: Boolean,
                       val subscribers: SubscriberDirectory = SubscriberDirectory(), val review: SubscriberBatch? = null,
                       val receipt: SubscriberReceipt? = null,
                       val removable: Map<Long, RemovalTarget> = emptyMap(), val selection: Set<Long>? = null,
                       val removal: SubscriberRemoval? = null, val refreshSubscribers: Boolean = false) : ChannelPanel {
        fun matching(query: String): List<Person> {
            val term = query.trim()
            if (term.isEmpty()) return people
            val digits = term.removePrefix("#")
            val id = digits.toLongOrNull()?.takeIf { it.toString() == digits }
            return people.filter { it.id == id || it.name.contains(term, true) || subscribers.matches(it.id, term) }
        }
    }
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

private fun ChannelState.withSubscriberEmails(updates: Map<Long, String?>?): ChannelState {
    if (updates?.isEmpty() == true) return this
    return when (panel) {
        is ChannelPanel.Create -> copy(panel = panel.copy(subscribers = panel.subscribers.withEmails(updates)))
        is ChannelPanel.Members -> copy(panel = panel.copy(subscribers = panel.subscribers.withEmails(updates)))
        else -> this
    }
}

class Channels(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val muted: () -> Set<Long>,
    private val defaults: () -> Map<ChannelAlert, Boolean>,
    private val liveSubscriptions: () -> Map<Long, Subscription>?,
    private val optionsChanged: (Subscription) -> Unit,
    private val channelChanged: (ChannelInfo, Boolean) -> Unit,
    private val permissionsChanged: () -> Unit,
    private val removed: (Long) -> Unit,
    private val codeChanged: (Long, String) -> Unit,
    private val joinedChannel: (Channel) -> Unit,
) {
    private val mutable = MutableStateFlow<ChannelState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var writing = false
    private var policy: ChannelCreationPolicy? = null
    private var retention: RetentionPolicy? = null
    private var choicesChanged = false
    private var featureLevel = 0
    private var emailDisconnected = false
    private var userPolicy = Change.UserPolicy(0)
    val picker = MemberPicker(client, scope, muted)
    private var memberRevision = 0L
    private var emailRevision = 0L
    // Apply events received during a read or write to its result too. Null discards the old snapshot.
    private var pendingEmails: Map<Long, String?>? = emptyMap()
    private val pushSupported get() = featureLevel >= 507
    private var codeDefault: String? = null
    private var sites = emptyList<Playground>()
    private val code get() = codeDefault?.takeIf { featureLevel >= 530 }?.let { CodeSettings(it, sites) }
    internal fun defaultCode(subscription: Subscription?) = subscription?.codeTag.orEmpty().takeIf { featureLevel >= 530 && it.isNotEmpty() }
        ?: codeDefault.orEmpty()
    private var detailsChanged = false
    private var returnToBrowse = false
    private var linkedTab: PanelLink.ChannelSettings.Tab? = null
    internal val linked get() = linkedTab != null
    // Keep only the parent list of this open dialog. Details and permission checks
    // always use current server data, even when Back can restore this list.
    private class Discovery(val subscriptions: Map<Long, Subscription>, val panel: ChannelPanel.Browse)
    private var discovery: Discovery? = null
    private var groupSettings: Change.GroupSettings? = null

    internal fun apply(changes: Set<Change>) {
        if (Change.Registered in changes) emailDisconnected = false
        val emails = changes.filterIsInstance<Change.DeliveryEmails>().singleOrNull()
        // An address-only update leaves IDs, roles and source membership untouched.
        val membershipChanges = if (emails?.otherPeopleChanges == false) changes - Change.People else changes
        val invalidateEmails = Change.Disconnected in changes || Change.AccessDenied in changes ||
            Change.Registered in changes || Change.AccountChanged in changes || Change.People in membershipChanges
        if (invalidateEmails || emails != null) {
            emailRevision++
            val updates = if (invalidateEmails || emailDisconnected) null else emails?.updates
            val state = mutable.value
            if (state?.busy == true) pendingEmails = if (updates == null) null else pendingEmails?.plus(updates)
            mutable.value = state?.withSubscriberEmails(updates)
        }
        if (Change.AccessDenied in changes || Change.Disconnected in changes) {
            emailDisconnected = true
            val state = mutable.value
            if (state?.panel is ChannelPanel.Details) mutable.value = state.copy(panel = state.panel.copy(canEmail = false))
            discovery = null
            if (mutable.value?.panel is ChannelPanel.Browse) {
                request?.cancel()
                mutable.value = ChannelState(ChannelPanel.Browse(), problem = if (Change.AccessDenied in changes) Problem.Forbidden else Problem.Network)
            }
        } else if (changes.affectDirectory()) {
            discovery = null
            if (mutable.value?.panel is ChannelPanel.Browse) browse()
        }
        val settings = changes.filterIsInstance<Change.GroupSettings>().singleOrNull()
        if (settings != null || Change.Registered in changes) groupSettings = settings
        val users = changes.filterIsInstance<Change.UserPolicy>().singleOrNull()
        // Only joined channels derive an email grant from the server version. Keep an
        // unjoined channel's details available when its metadata editing rules change.
        val grantsChanged = users != null && (users.addSubscribers != userPolicy.addSubscribers ||
            users.level != featureLevel && (mutable.value?.panel as? ChannelPanel.Details)?.joined != false)
        if (users != null || Change.Registered in changes) userPolicy = users ?: Change.UserPolicy(0)
        val level = users?.level
        if (emailDisconnected || changes.affectDirectory() || users != null || settings != null || changes.any { it is Change.MutedUsers })
            forgetEmail()
        if (membershipChanges.affectDirectory() || Change.Disconnected in changes || Change.AccessDenied in changes || users != null || changes.any { it is Change.MutedUsers }) {
            memberRevision++
            picker.close()
            val state = mutable.value
            val members = state?.panel as? ChannelPanel.Members
            if (members?.review != null && !state.busy) mutable.value = ChannelState(members.copy(review = null), problem = Problem.DirectoryChanged)
            if (members != null && !members.adding && !state.busy && members.details.joined) {
                val changed = members.selection != null || members.removal != null
                mutable.value = ChannelState(members.copy(removable = emptyMap(), selection = null, removal = null, refreshSubscribers = true),
                    problem = if (changed) Problem.DirectoryChanged else state.problem)
            }
        }
        val before = pushSupported
        val previousLevel = featureLevel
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
        val update = changes.filterIsInstance<Change.ChannelCreation>().singleOrNull()
        if (update != null || Change.Registered in changes) policy = update?.policy
        val refresh = next != null || update != null || before != pushSupported || Change.Registered in changes || Change.People in membershipChanges || Change.AccountChanged in changes ||
            previousCode != code || Change.Groups in changes
        if (refresh || grantsChanged || Change.Channels in changes || settings != null || changes.any { it is Change.Subscriptions || it is Change.MutedUsers }) {
            val panel = mutable.value?.panel
            if (panel is ChannelPanel.Permissions && mutable.value?.busy == false) permissions()
            else if (panel is ChannelPanel.Details && mutable.value?.busy == false) details(panel.info.channel, panel.joined)
            else if (panel is ChannelPanel.Details || panel is ChannelPanel.Permissions || panel is ChannelPanel.Edit ||
                panel is ChannelPanel.Loading && !panel.options) detailsChanged = true
        }
        val legacyChange = featureLevel in subscriptionCreationLevels && (Change.AutomatedNoticesChanged in changes ||
            Change.OrganizationPermissions in changes || Change.Disconnected in changes || Change.AccessDenied in changes)
        val versionChanged = previousLevel != featureLevel && (previousLevel in subscriptionCreationLevels || featureLevel in subscriptionCreationLevels)
        if (settings == null && !refresh && !legacyChange && !versionChanged && changes.none { it is Change.MutedUsers }) return
        if (mutable.value?.panel is ChannelPanel.Create) {
            if (writing) choicesChanged = true else loadChoices()
        }
    }

    fun close() {
        discovery = null
        reset()
    }

    private fun reset() {
        picker.close()
        request?.cancel()
        pendingEmails = emptyMap()
        writing = false
        choicesChanged = false
        detailsChanged = false
        returnToBrowse = false
        linkedTab = null
        mutable.value = null
    }

    fun back() {
        if (writing) return
        val panel = mutable.value?.panel
        if (panel is ChannelPanel.Members && panel.removal != null) {
            mutable.value = ChannelState(panel.copy(removal = null))
            return
        }
        if (panel is ChannelPanel.Members && panel.selection != null) {
            mutable.value = ChannelState(panel.copy(selection = null))
            return
        }
        if (panel is ChannelPanel.Members && panel.review != null) {
            mutable.value = ChannelState(panel.copy(review = null))
            return
        }
        if (picker.state.value != null) return picker.back()
        if (panel is ChannelPanel.Create && panel.editingRules) {
            mutable.value = ChannelState(panel.copy(editingRules = false))
            return
        }
        if (panel is ChannelPanel.Create && panel.picking) {
            request?.cancel()
            pendingEmails = emptyMap()
            mutable.value = ChannelState(panel.copy(subscriberDraft = null))
            if (panel.choices == null) loadChoices()
            return
        }
        val browsing = returnToBrowse
        if (panel is ChannelPanel.Members && !panel.adding && linkedTab == PanelLink.ChannelSettings.Tab.Subscribers ||
            panel is ChannelPanel.Permissions && linkedTab == PanelLink.ChannelSettings.Tab.Permissions) return close()
        when (panel) {
            is ChannelPanel.Members -> details(panel.details.info.channel, panel.details.joined)
            is ChannelPanel.Edit -> details(panel.original.channel, panel.joined)
            is ChannelPanel.Email -> details(panel.details.info.channel, panel.details.joined)
            is ChannelPanel.Permissions -> details(panel.access.info.channel, panel.access.joined)
            is ChannelPanel.Archived, is ChannelPanel.Create -> restoreBrowse()
            is ChannelPanel.Details, is ChannelPanel.Loading -> if (browsing) restoreBrowse() else close()
            else -> close()
        }
    }

    private fun restoreBrowse() {
        val saved = discovery
        if (saved == null || saved.subscriptions !== liveSubscriptions()) return browse()
        reset()
        mutable.value = ChannelState(saved.panel)
    }

    fun browse() {
        close()
        mutable.value = ChannelState(ChannelPanel.Browse())
        run {
            val subscriptions = liveSubscriptions()
            val joined = subscriptions?.keys ?: client.channels().mapTo(mutableSetOf()) { it.id }
            val panel = client.discover().forDiscovery(joined)
            currentCoroutineContext().ensureActive()
            if (subscriptions != null && subscriptions === liveSubscriptions()) discovery = Discovery(subscriptions, panel)
            panel
        }
    }

    fun details(channel: Channel, joined: Boolean) {
        val browsing = mutable.value?.panel is ChannelPanel.Browse || returnToBrowse
        reset()
        returnToBrowse = browsing
        mutable.value = ChannelState(ChannelPanel.Loading(channel, joined))
        run { loadDetails(channel.id, joined) }
    }

    internal fun checkLinkEditors() {
        val state = mutable.value ?: return
        val replaceable = when (val panel = state.panel) {
            is ChannelPanel.Browse -> true
            is ChannelPanel.Details -> panel.unsavedDescription == null
            is ChannelPanel.Options -> panel.input == panel.original.options && panel.reset == null
            is ChannelPanel.Members -> !panel.adding && panel.selection == null && panel.removal == null
            is ChannelPanel.Permissions -> panel.access.editable.isEmpty()
            else -> false
        }
        if (state.busy || !replaceable) throw ChatFailure(Problem.Forbidden)
    }

    /** A settings URL is not a request to join a channel or open its history. Resolve the
     * exact tab before replacing the current panel, so a failed lookup leaves it intact. */
    internal suspend fun openLinked(link: PanelLink.ChannelSettings, checkReady: () -> Unit) {
        val previous = mutable.value
        val revision = memberRevision
        val visibility = emailRevision
        val id = link.id
        val panel = when (link.tab) {
            PanelLink.ChannelSettings.Tab.Permissions -> {
                val access = loadPermissions(id)
                if (access.rules.isEmpty() || !access.joined && access.options.actor in setOf(UserRole.Guest, UserRole.Unknown))
                    throw ChatFailure(Problem.Forbidden)
                ChannelPanel.Permissions(access)
            }
            PanelLink.ChannelSettings.Tab.Personal -> {
                val subscription = client.subscriptions().singleOrNull { it.channel.id == id } ?: throw ChatFailure(Problem.Forbidden)
                ChannelPanel.Options(subscription)
            }
            PanelLink.ChannelSettings.Tab.General, PanelLink.ChannelSettings.Tab.Subscribers -> {
                val joined = client.subscriptions().any { it.channel.id == id }
                val details = loadDetails(id, joined, linked = true)
                if (link.tab == PanelLink.ChannelSettings.Tab.General) details
                else subscriberPanel(details)
            }
        }
        currentCoroutineContext().ensureActive()
        if (previous !== mutable.value || revision != memberRevision || panel is ChannelPanel.Members && visibility != emailRevision)
            throw ChatFailure(Problem.DirectoryChanged)
        checkReady()
        close()
        linkedTab = link.tab
        mutable.value = if (emailDisconnected) ChannelState(panel).withSubscriberEmails(null) else ChannelState(panel)
    }

    private suspend fun loadDetails(id: Long, joined: Boolean, linked: Boolean = false): ChannelPanel.Details {
        do {
            detailsChanged = false
            val info = client.channelInfo(id)
            if (info.channel.id != id) throw ChatFailure(Problem.Forbidden)
            val push = pushSupported && info.defaultPush != null
            val editable = info.retention != null && retention?.customizable == true
            val languages = code.takeIf { info.codeTag != null }
            val role = try { client.currentRole() } catch (_: ChatFailure) { UserRole.Unknown }
            if (linked && !joined && (role == UserRole.Guest || role == UserRole.Unknown)) throw ChatFailure(Problem.Forbidden)
            val admin = role == UserRole.Owner || role == UserRole.Administrator
            var groups: GroupDirectory? = null
            suspend fun directory() = groups ?: try { client.channelDirectory(role) }
                catch (_: ChatFailure) { GroupDirectory(emptyMap(), emptyList()) }.also { groups = it }
            val grant = info.permissions.administer
            val administer = admin || (role == UserRole.Member || role == UserRole.Moderator) && grant != null &&
                (client.me.id in grant.users || grant.groups.isNotEmpty() && directory().allows(grant, client.me.id))
            val editing = if (administer && joined) client.channelEditPolicy(info, policy, role, featureLevel, ::directory)
                else ChannelEditPolicy()
            val canAdd = joined && featureLevel >= 9 && canSubscribeOthers(client.me.id, role, info, userPolicy, ::directory)
            val email = joined && !emailDisconnected && liveSubscriptions()?.containsKey(id) != false &&
                try { client.canEmailChannel(info, featureLevel, role, ::directory) }
                catch (_: ChatFailure) { false }
            currentCoroutineContext().ensureActive()
            if (!detailsChanged) return ChannelPanel.Details(info, joined, push && admin, retention, editable && role == UserRole.Owner,
                code = languages, canSetCode = languages != null && administer, administer = administer, editing = editing, canAdd = canAdd,
                canEmail = email && !emailDisconnected)
        } while (true)
    }

    private suspend fun loadPermissions(id: Long): ChannelPermissions {
        do {
            detailsChanged = false
            val access = client.channelPermissions(id, featureLevel, groupSettings, muted())
            if (!detailsChanged) return access
        } while (true)
    }

    fun permissions() {
        val id = when (val from = mutable.value?.panel) {
            is ChannelPanel.Details -> from.info.channel.id
            is ChannelPanel.Permissions -> from.access.info.channel.id
            else -> return
        }
        run { ChannelPanel.Permissions(loadPermissions(id)) }
    }

    fun changePermission(reviewed: ChannelPanel.Permissions, rule: ChannelRule, value: GroupPermission) {
        if (reviewed !== mutable.value?.panel || mutable.value?.problem != null || !reviewed.access.valid(rule, value)) return
        run(write = true) {
            val id = reviewed.access.info.channel.id
            val fresh = loadPermissions(id)
            if (!fresh.stillMatches(reviewed.access, rule, value)) return@run ChannelPanel.Permissions(fresh, changed = true)
            val failure = try {
                client.editChannel(fresh.info, fresh.info.withPermission(rule, value))
                null
            } catch (e: ChatFailure) { e }
            currentCoroutineContext().ensureActive()
            permissionsChanged()
            val latest = loadPermissions(id)
            when (latest.info.permission(rule)) {
                value -> ChannelPanel.Permissions(latest, saved = rule)
                fresh.info.permission(rule) -> throw failure ?: ChatFailure(Problem.Server)
                else -> ChannelPanel.Permissions(latest, changed = true)
            }
        }
    }

    fun changeCode(reviewed: ChannelPanel.Details, tag: String) {
        if (reviewed !== mutable.value?.panel || !reviewed.canSetCode || reviewed.code?.supports(tag) != true || reviewed.info.codeTag == tag) return
        run(write = true) {
            val id = reviewed.info.channel.id
            val fresh = loadDetails(id, reviewed.joined)
            if (!fresh.canSetCode || fresh.code != reviewed.code || fresh.info.channel != reviewed.info.channel ||
                fresh.info.codeTag != reviewed.info.codeTag) {
                if (fresh.joined) codeChanged(id, fresh.info.codeTag.orEmpty())
                return@run fresh.copy(codeChanged = true)
            }
            val failure = try {
                client.editChannel(fresh.info, fresh.info.copy(codeTag = tag))
                null
            } catch (e: ChatFailure) { e }
            val latest = loadDetails(id, reviewed.joined)
            if (latest.joined) codeChanged(id, latest.info.codeTag.orEmpty())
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

    private suspend fun creationChoices() = if (featureLevel in subscriptionCreationLevels) {
        if (emailDisconnected) throw ChatFailure(Problem.Network)
        client.subscriptionCreationChoices(featureLevel)
    } else policy?.resolve(client, pushSupported, retention)?.copy(code = code,
        permissionRules = featureLevel >= 417 && !groupSettings?.channelRules.isNullOrEmpty())

    private suspend fun permissionChoices() = client.channelPermissionChoices(featureLevel, groupSettings, muted())

    fun loadChoices() {
        val current = mutable.value?.panel as? ChannelPanel.Create ?: return
        val legacy = featureLevel in subscriptionCreationLevels
        val panel = if (legacy) current else current.checkAnnouncement(policy?.announcementChannel)
        if (writing || panel.issue == CreationIssue.Unconfirmed) return
        picker.close()
        request?.cancel()
        mutable.value = ChannelState(panel.copy(choices = null, editingRules = false, grants = null))
        if (policy == null && !legacy) return
        run {
            val choices = creationChoices() ?: throw ChatFailure(Problem.Forbidden)
            val checked = if (legacy) panel.checkAnnouncement(choices.announcementChannel) else panel
            val initial = checked.input == NewChannel() && panel.choices == null
            val input = if (initial && choices.access == listOf(ChannelAccess.Private)) checked.input.withAccess(ChannelAccess.Private) else checked.input
            val directory = if (panel.picking || input.subscribers.others.isNotEmpty()) client.channelCandidates() else SubscriberDirectory()
            val grants = if (input.permissions.isNotEmpty() && choices.permissionRules) permissionChoices() else null
            checked.copy(input = input, choices = choices, subscribers = directory, grants = grants, editingRules = false,
                changed = input.permissions.isNotEmpty() && grants != panel.grants)
        }
    }

    fun initialPermissions() {
        val panel = mutable.value?.panel as? ChannelPanel.Create ?: return
        if (panel.picking || panel.choices?.permissionRules != true) return
        run { panel.copy(grants = permissionChoices(), editingRules = true, changed = false) }
    }

    fun selectPermissions(reviewed: ChannelPanel.Create, permissions: Map<ChannelRule, GroupPermission>) {
        if (mutable.value?.panel !== reviewed || mutable.value?.busy == true || !reviewed.editingRules) return
        val next = reviewed.copy(input = reviewed.input.copy(permissions = permissions), editingRules = false)
        if (next.validRules) mutable.value = ChannelState(next)
    }

    fun pickSubscribers() {
        val panel = mutable.value?.takeUnless { it.busy }?.panel as? ChannelPanel.Create ?: return
        if (panel.picking || panel.editingRules || panel.choices?.viaSubscription == true || panel.input.access !in panel.choices?.access.orEmpty()) return
        val reuse = mutable.value?.problem == null && panel.directory.isNotEmpty() &&
            discovery?.subscriptions?.let { it === liveSubscriptions() } == true
        val editing = panel.copy(subscriberDraft = InitialSubscriberDraft(panel.input.subscribers, panel.copied))
        mutable.value = ChannelState(editing)
        // The parent browser is invalidated on membership and directory changes.
        // Creation always rechecks selected subscribers with a separate request.
        if (reuse) return
        run { editing.copy(subscribers = client.channelCandidates()) }
    }

    private fun pickingSubscribers(): ChannelPanel.Create? {
        val panel = mutable.value?.takeUnless { it.busy || it.problem != null }?.panel as? ChannelPanel.Create ?: return null
        return panel.takeIf { it.picking && it.input.access in it.choices?.access.orEmpty() }
    }

    fun browseInitialSubscribers(groups: Boolean) {
        val panel = pickingSubscribers() ?: return
        val selected = requireNotNull(panel.subscriberDraft).selection.others.mapTo(mutableSetOf()) { it.person.id }
        picker.open(panel.directory.values.mapNotNull { row -> row.person.takeUnless { it.id in selected } }, groups)
    }

    fun includeInitialSubscribers(from: MemberPickerState, ids: Set<Long>) {
        val panel = pickingSubscribers() ?: return
        val draft = requireNotNull(panel.subscriberDraft)
        val source = from.source ?: return
        val rows = picker.selected(from, ids) ?: return
        if (draft.selection.others.any { it.person.id in ids }) return
        val added = rows.map { person -> panel.directory[person.id]?.takeIf { it.person == person } ?: return }
        val next = InitialSubscriberDraft(draft.selection.copy(others = draft.selection.others + added),
            draft.copied + ids.associateWith { source })
        picker.close()
        mutable.value = ChannelState(panel.copy(subscriberDraft = next))
    }

    fun editSubscribers(selection: InitialSubscribers) {
        val panel = pickingSubscribers() ?: return
        if (picker.state.value != null) return
        mutable.value = ChannelState(panel.copy(subscriberDraft = requireNotNull(panel.subscriberDraft).edit(selection)))
    }

    fun selectSubscribers(selection: InitialSubscribers) {
        val panel = pickingSubscribers() ?: return
        if (picker.state.value != null || !selection.valid(panel.directory, muted())) return
        val draft = requireNotNull(panel.subscriberDraft).edit(selection)
        mutable.value = ChannelState(panel.copy(input = panel.input.copy(subscribers = selection), copied = draft.copied, subscriberDraft = null))
    }

    fun edit(input: NewChannel) {
        val panel = mutable.value?.takeUnless { it.busy }?.panel as? ChannelPanel.Create ?: return
        if (panel.picking || panel.issue == CreationIssue.Unconfirmed || input.subscribers != panel.input.subscribers) return
        if (input.permissions.isNotEmpty() && input.permissions != panel.input.permissions) return
        mutable.value = ChannelState(panel.copy(input = input, announcementChanged = panel.announcementChanged && !input.announce,
            issue = panel.issue.takeIf { input.name.trim().equals(panel.input.name.trim(), ignoreCase = true) }))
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
        val editing = if (panel is ChannelPanel.Details) panel.editing else (panel as ChannelPanel.Edit).editing
        if (input == allowed && editing.allows(original, input)) mutable.value = ChannelState(ChannelPanel.Edit(original, input,
            policy?.nameLimit, policy?.descriptionLimit, joined, editing, (panel as? ChannelPanel.Edit)?.namedTopics == true))
    }

    fun saveChannel() {
        val panel = mutable.value?.panel as? ChannelPanel.Edit ?: return
        if (!panel.valid) return
        run(write = true) {
            val id = panel.original.channel.id
            val joined = client.subscriptions().any { it.channel.id == id }
            if (panel.input.topics == TopicPolicy.GeneralOnly && panel.original.topics != panel.input.topics && joined &&
                client.topics(panel.original.channel).any { it.name.isNotEmpty() }) return@run panel.copy(namedTopics = true)
            val fresh = loadDetails(id, joined)
            // Directory metrics and re-rendered Markdown do not change the settings being edited.
            fun ChannelInfo.comparable() = copy(subscriberCount = null, weeklyTraffic = null, renderedDescription = "")
            if (!fresh.administer || joined != panel.joined || !joined && featureLevel < 349 ||
                fresh.info.comparable() != panel.original.comparable() ||
                !panel.copy(nameLimit = policy?.nameLimit, descriptionLimit = policy?.descriptionLimit, editing = fresh.editing).valid)
                return@run fresh.copy(changed = true, unsavedDescription = panel.input.description.takeIf { it != panel.original.description })
            val updated = panel.trimmed.copy(subscriberCount = fresh.info.subscriberCount, weeklyTraffic = fresh.info.weeklyTraffic,
                renderedDescription = if (panel.input.description == fresh.info.description) fresh.info.renderedDescription else "")
            try {
                client.editChannel(fresh.info, updated)
            } catch (failure: ChatFailure) {
                val latest = try { loadDetails(id, joined) } catch (_: ChatFailure) { throw failure }
                if (latest.info.comparable() != updated.comparable()) throw failure
                if (!joined) {
                    channelChanged(latest.info, false)
                    return@run latest
                }
            }
            currentCoroutineContext().ensureActive()
            channelChanged(updated, joined)
            if (!joined) return@run loadDetails(id, false)
            null
        }
    }

    fun email() {
        val details = mutable.value?.takeUnless { it.busy || it.problem != null }?.panel as? ChannelPanel.Details ?: return
        if (!details.canEmail || emailDisconnected) return
        val panel = ChannelPanel.Email(details)
        mutable.value = ChannelState(panel)
        generateEmail(panel)
    }

    fun forgetEmail() {
        if (mutable.value?.panel is ChannelPanel.Email) close()
    }

    fun editEmail(panel: ChannelPanel.Email, sender: Person?, options: ChannelEmailOptions) {
        if (mutable.value?.panel !== panel || mutable.value?.busy == true || panel.unavailable ||
            sender != null && sender !in panel.senders) return
        mutable.value = ChannelState(panel.copy(sender = sender, options = options,
            base = panel.base.takeIf { sender == panel.sender }, changed = false, copied = false))
    }

    fun generateEmail(panel: ChannelPanel.Email, copy: (suspend (String) -> Unit)? = null) {
        if (mutable.value?.panel !== panel || mutable.value?.busy == true || emailDisconnected ||
            !panel.details.canEmail || copy != null && panel.base == null) return
        // Clear the previous address before any suspension, including a failed copy recheck.
        val pending = panel.copy(base = null, unavailable = false, changed = false, copied = false)
        mutable.value = ChannelState(pending)
        run {
            val info = panel.details.info
            val senders = client.channelEmailSenders(info, featureLevel, muted())
            currentCoroutineContext().ensureActive()
            if (panel.sender != null && panel.sender !in senders)
                return@run pending.copy(senders = senders, sender = null, changed = true)
            val base = client.channelEmail(info.channel.id, panel.sender?.id)
            currentCoroutineContext().ensureActive()
            if (base == null) return@run pending.copy(senders = emptyList(), sender = null, unavailable = true)
            val next = pending.copy(senders = senders, base = base)
            if (copy == null) return@run next
            val address = base.format(panel.options)
            if (address != panel.address) return@run next.copy(changed = true)
            copy(address)
            next.copy(copied = true)
        }
    }

    fun archived() {
        reset()
        mutable.value = ChannelState(ChannelPanel.Archived())
        run { ChannelPanel.Archived(client.archivedChannels().orderedChannels()) }
    }

    fun archive(channel: Channel) {
        val panel = mutable.value?.panel
        val restoring = panel is ChannelPanel.Archived && panel.items.any { it.channel == channel }
        if (!restoring && (panel !is ChannelPanel.Details || !panel.joined || !panel.administer || panel.info.channel != channel)) return
        run(write = true) {
            if (!restoring) {
                val joined = client.subscriptions().any { it.channel.id == channel.id }
                val fresh = loadDetails(channel.id, joined)
                if (!joined || !fresh.administer || fresh.info.channel != channel) return@run fresh.copy(changed = true)
            }
            client.archive(channel.id, !restoring)
            currentCoroutineContext().ensureActive()
            if (restoring) permissionsChanged() else removed(channel.id)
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
            // Posting a message changes sidebar activity without changing any reviewed option.
            if (fresh != panel.original.copy(recentlyActive = fresh.recentlyActive) || panel.reset != null && panel.reset != values) {
                optionsChanged(fresh)
                return@run panel.review(fresh, values)
            }
            if (panel.input.topicOrder != panel.original.options.topicOrder && featureLevel < 525) throw ChatFailure(Problem.Forbidden)
            try {
                client.updateOptions(fresh, panel.input)
            } catch (failure: ChatFailure) {
                val after = try { latest() } catch (_: ChatFailure) { throw failure }
                if (after == fresh.copy(recentlyActive = after.recentlyActive)) throw failure
                optionsChanged(after)
                return@run if (after.options == panel.input) null else panel.review(after, defaults())
            }
            currentCoroutineContext().ensureActive()
            optionsChanged(fresh.copy(options = panel.input))
            null
        }
    }

    fun create(reviewed: ChannelState? = null) {
        val state = mutable.value ?: return
        val panel = state.panel as? ChannelPanel.Create ?: return
        if (reviewed != null && reviewed !== state) return
        if (panel.copied.isNotEmpty() && reviewed == null) return
        val input = panel.input
        if (panel.picking || panel.editingRules || !panel.validRules || panel.choices?.valid(input) != true ||
            panel.issue != null || !input.subscribers.valid(panel.directory, muted())) return
        if (panel.choices.viaSubscription) {
            if (reviewed == null || panel.choices.subscriptionLevel != featureLevel || emailDisconnected) return
            run {
                val joined = try {
                    client.createViaSubscription(input.copy(name = input.name.trim()), panel.choices) {
                        writing = true
                        discovery = null
                        mutable.value = ChannelState(panel.copy(submitting = true), busy = true)
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (writing) {
                        // A join may have succeeded. Invalidate the cached membership list without
                        // seeding a channel or changing the user's current conversation.
                        permissionsChanged()
                        return@run panel.copy(issue = CreationIssue.Unconfirmed)
                    }
                    if (e is ChatFailure && e.problem == Problem.Forbidden) choicesChanged = true
                    throw e
                }
                currentCoroutineContext().ensureActive()
                if (joined == null) {
                    discovery = null
                    return@run panel.copy(issue = CreationIssue.NameTaken)
                }
                optionsChanged(joined)
                joinedChannel(joined.channel)
                null
            }
            return
        }
        val revision = memberRevision
        // Back can still cancel the checks. Block dismissal only once the creation request starts.
        run {
            val latest = creationChoices()
            if (choicesChanged || latest != panel.choices) {
                choicesChanged = true
                throw ChatFailure(Problem.Forbidden)
            }
            if (input.permissions.isNotEmpty()) {
                val fresh = permissionChoices()
                if (choicesChanged) throw ChatFailure(Problem.Forbidden)
                if (!fresh.valid(input) || input.permissions.any { (rule, value) ->
                        !fresh.sameAudience(requireNotNull(panel.grants), rule, value)
                    }) return@run panel.copy(grants = fresh, changed = true)
            }
            if (input.subscribers.others.isNotEmpty()) {
                client.checkSubscriberSources(panel.copied)
                val directory = client.channelCandidates()
                currentCoroutineContext().ensureActive()
                if (choicesChanged) throw ChatFailure(Problem.Forbidden)
                if (!input.subscribers.valid(directory.candidates, muted())) return@run panel.copy(subscribers = directory)
            }
            if (input.retention != MessageRetention.Inherit && (client.currentRole() != UserRole.Owner || choicesChanged ||
                panel.choices.retention != retention)) throw ChatFailure(Problem.Forbidden)
            currentCoroutineContext().ensureActive()
            if (panel.copied.isNotEmpty() && memberRevision != revision) throw ChatFailure(Problem.DirectoryChanged)
            writing = true
            discovery = null
            mutable.value = ChannelState(panel.copy(submitting = true), busy = true).withSubscriberEmails(pendingEmails)
            val created = client.createChannel(input.copy(name = input.name.trim()))
            currentCoroutineContext().ensureActive()
            if (!input.subscribers.includeMe) return@run ChannelPanel.Created(created)
            val options = if (input.defaultPush) ChannelOptions(alerts = mapOf(ChannelAlert.Push to true)) else ChannelOptions()
            optionsChanged(Subscription(created, options, input.topics, input.folder,
                PostingRules(input.permissions[ChannelRule.Post], input.permissions[ChannelRule.CreateTopic]), input.codeTag))
            joinedChannel(created)
            null
        }
    }

    private suspend fun subscriberPanel(details: ChannelPanel.Details): ChannelPanel.Members {
        val id = details.info.channel.id
        val notify = canNotifySubscriber(featureLevel, false)
        val revision = memberRevision
        val ids = client.subscriberIds(id)
        val users = if (ids.isEmpty()) emptyMap() else client.subscriberAccounts(ids)
        val people = ids.map { users[it]?.person ?: Person(it, "#$it") }.orderedPeople()
        val directory = SubscriberDirectory(emails = users.values.subscriberEmails())
        // A failed permission lookup must not prevent browsing the subscriber list.
        val removable = if (!details.joined || featureLevel < 9) emptyMap() else try {
            client.removalTargets(details.info, users, featureLevel, muted())
        } catch (_: ChatFailure) { null }
        if (revision != memberRevision) throw ChatFailure(Problem.DirectoryChanged)
        return ChannelPanel.Members(details, people, false, notify, directory, removable = removable.orEmpty(), refreshSubscribers = removable == null)
    }

    fun members(adding: Boolean = false) {
        val previous = mutable.value?.panel
        val details = when (previous) {
            is ChannelPanel.Details -> previous
            is ChannelPanel.Members -> previous.details.takeIf { previous.selection == null && previous.removal == null } ?: return
            else -> return
        }
        run {
            val id = details.info.channel.id
            if (!adding) return@run subscriberPanel(if (previous is ChannelPanel.Members) loadDetails(id, details.joined) else details)
            // Resolving existing subscribers to names would fetch the user directory twice.
            val revision = memberRevision
            val subscribed = client.subscriberIds(id)
            val directory: SubscriberDirectory
            val people = if (details.canAdd) {
                directory = client.channelCandidates(exclude = subscribed + muted())
                directory.candidates.values.map { it.person }
            } else {
                val users = client.organizationUsers().filter { it.active && it.person.id != client.me.id && it.person.id !in subscribed }
                directory = SubscriberDirectory(emails = users.subscriberEmails())
                users.map { it.person }.orderedPeople()
            }
            if (revision != memberRevision) throw ChatFailure(Problem.DirectoryChanged)
            ChannelPanel.Members(details, people, adding, canNotifySubscriber(featureLevel, adding), directory)
        }
    }

    fun selectRemovals(panel: ChannelPanel.Members, ids: Set<Long>) {
        val state = mutable.value ?: return
        if (state.busy || state.panel !== panel || panel.adding || !panel.details.joined || panel.removal != null ||
            panel.removable.isEmpty() || ids.any { it !in panel.removable || it == client.me.id || it in muted() }) return
        mutable.value = ChannelState(panel.copy(selection = ids.toSet(), receipt = null))
    }

    fun reviewRemoval(panel: ChannelPanel.Members, person: Person? = null) {
        val state = mutable.value ?: return
        if (state.busy || state.panel !== panel || panel.adding || !panel.details.joined || panel.removal != null || featureLevel < 9) return
        val ids = if (person == null) panel.selection ?: return else {
            if (panel.selection != null || panel.removable[person.id]?.user?.person != person) return
            setOf(person.id)
        }
        if (ids.isEmpty() || client.me.id in ids || ids.any { it in muted() }) return
        val rows = panel.people.filter { it.id in ids }.map { panel.removable[it.id] ?: return }
        if (rows.size != ids.size) return
        mutable.value = ChannelState(panel.copy(removal = SubscriberRemoval(rows, userPolicy), receipt = null))
    }

    fun unsubscribe(review: SubscriberRemoval, notify: Boolean?) {
        val panel = mutable.value?.panel as? ChannelPanel.Members ?: return
        if (panel.removal !== review || review.policy != userPolicy || !review.validNotification(notify)) return
        val revision = memberRevision
        run(write = true) {
            val (receipt, after) = client.removeReviewed(panel.details.info, review, notify, muted()) {
                revision == memberRevision && review.people.none { it.user.person.id in muted() }
            }
            currentCoroutineContext().ensureActive()
            val people = if (after == null) panel.people else {
                val known = panel.people.associateBy { it.id }
                after.map { known[it] ?: Person(it, "#$it") }.orderedPeople()
            }
            val remaining = if (after == null || revision != memberRevision) emptyMap() else panel.removable.filterKeys { it in after }
            panel.copy(people = people, subscribers = panel.subscribers.without(receipt.confirmed),
                removable = remaining, selection = null, removal = null, receipt = receipt,
                refreshSubscribers = revision != memberRevision, canNotify = canNotifySubscriber(featureLevel, false))
        }
    }

    private fun adding() = (mutable.value?.takeUnless { it.busy }?.panel as? ChannelPanel.Members)?.takeIf {
        it.adding && it.details.canAdd && it.review == null && userPolicy.level >= 9
    }

    fun browseMembers(groups: Boolean) {
        val panel = adding() ?: return
        picker.open(panel.people, groups, panel.details.info.channel.id)
    }

    fun reviewSubscribers(selection: MemberPickerState, ids: Set<Long>) {
        val panel = adding() ?: return
        val source = selection.source ?: return
        val rows = picker.selected(selection, ids) ?: return
        val users = rows.map { panel.subscribers.candidates[it.id]?.takeIf { row -> row.person == it } ?: return }
        val batch = SubscriberBatch(source, users, userPolicy)
        mutable.value = ChannelState(panel.copy(review = batch, receipt = null))
    }

    fun subscribe(review: SubscriberBatch, notify: Boolean?) {
        val panel = mutable.value?.panel as? ChannelPanel.Members ?: return
        if (panel.review !== review || review.policy != userPolicy || !review.validNotification(notify)) return
        val revision = memberRevision
        picker.close()
        run(write = true) {
            val receipt = client.subscribeBatch(panel.details.info, review, notify) {
                revision == memberRevision && review.people.none { it.person.id in muted() }
            }
            panel.copy(people = panel.people.filterNot { it.id in receipt.confirmed }, subscribers = panel.subscribers.without(receipt.confirmed),
                review = null, receipt = receipt, canNotify = canNotifySubscriber(featureLevel, true))
        }
    }

    fun changeMembership(person: Person? = null, notify: Boolean? = null) {
        val panel = mutable.value?.panel
        val details = when (panel) {
            is ChannelPanel.Details -> panel.takeIf { person == null }
            is ChannelPanel.Members -> panel.details.takeIf { panel.adding && panel.review == null && picker.state.value == null &&
                person != null && person in panel.people && person.id != client.me.id }
            else -> null
        } ?: return
        val joining = if (panel is ChannelPanel.Members) panel.adding else !details.joined
        if (notify != null && (person == null || !canNotifySubscriber(featureLevel, joining))) return
        val channel = details.info.channel
        run(write = true) {
            client.subscribe(channel, joining, person, notify)
            currentCoroutineContext().ensureActive()
            if (panel is ChannelPanel.Members) {
                requireNotNull(person)
                panel.copy(people = panel.people - person, subscribers = panel.subscribers.without(setOf(person.id)), receipt = null)
            } else {
                if (joining) optionsChanged(Subscription(channel, topics = details.info.topics, folder = details.info.folder,
                    posting = details.info.posting, codeTag = details.info.codeTag.orEmpty()))
                if (joining) joinedChannel(channel) else removed(channel.id)
                null
            }
        }
    }

    private fun run(write: Boolean = false, block: suspend () -> ChannelPanel?) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        val revision = memberRevision
        pendingEmails = if (emailDisconnected) null else emptyMap()
        if (write) discovery = null
        writing = write
        mutable.value = state.copy(busy = true, problem = null)
        request = scope.launch {
            try {
                val next = block()
                ensureActive()
                mutable.value = next?.let { ChannelState(it).withSubscriberEmails(pendingEmails) }
            } catch (e: Exception) {
                ensureActive()
                val failure = (e as? ChatFailure)?.problem ?: Problem.Server
                if (failure == Problem.Credentials || failure == Problem.Forbidden || failure == Problem.MissingChannel) {
                    discovery = null
                    pendingEmails = null
                }
                val failed = state.copy(problem = failure).withSubscriberEmails(pendingEmails)
                if (choicesChanged && failed.panel is ChannelPanel.Create) {
                    choicesChanged = false
                    writing = false
                    val panel = failed.panel.checkAnnouncement(policy?.announcementChannel).copy(choices = null)
                    mutable.value = ChannelState(panel, busy = true)
                    val choices = try { creationChoices() } catch (_: ChatFailure) { null }
                    ensureActive()
                    mutable.value = ChannelState(panel.copy(choices = choices, grants = null, editingRules = false), problem = failure)
                        .withSubscriberEmails(pendingEmails)
                } else if (failed.panel is ChannelPanel.Members && failed.panel.removal != null) {
                    val panel = failed.panel
                    val stale = failure == Problem.DirectoryChanged || failure == Problem.Forbidden || failure == Problem.MissingChannel ||
                        failure == Problem.Credentials || revision != memberRevision
                    mutable.value = failed.copy(panel = panel.copy(removal = null, selection = panel.selection.takeUnless { stale },
                        removable = if (stale) emptyMap() else panel.removable, refreshSubscribers = stale))
                } else if (failed.panel is ChannelPanel.Members && failed.panel.review != null) {
                    mutable.value = failed.copy(panel = failed.panel.copy(review = null))
                } else mutable.value = failed
            } finally {
                if (isActive) {
                    writing = false
                    pendingEmails = emptyMap()
                }
            }
        }
    }
}

internal fun canNotifySubscriber(level: Int, adding: Boolean) = level >= if (adding) 397 else 515
