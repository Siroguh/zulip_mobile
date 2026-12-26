package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import java.io.OutputStream
import java.text.Normalizer

/** A fresh, memory-only workspace each time the demo is opened. */
class DemoClient private constructor(load: (String) -> String, private val now: () -> Long, private val accounts: MutableMap<Long, User>,
                                     private val directory: DemoChannels = DemoChannels(load, accounts),
                                     private val library: DemoLibrary = DemoLibrary()) :
    ChatClient, EchoClient, LibraryClient by library, ChannelClient by directory, ViewClient by DemoViews(load), FolderClient by directory {
    constructor(load: (String) -> String, now: () -> Long = { System.currentTimeMillis() / 1000 }) :
        this(load, now, json.decodeFromString<Members>(load("members.json")).members.associateBy(User::id).toMutableMap())
    override val organization = "Northstar · Demo"
    override val webOrigin = "https://demo.example.org"
    private val usage by lazy { demoUsage(load("usage-charts.json")) }
    override suspend fun usageHistory(chart: UsageChart): UsageHistory {
        if (currentRole() == UserRole.Guest) throw ChatFailure(Problem.Forbidden)
        return withContext(Dispatchers.Default) { usage.getValue(chart.wireName) }
    }
    override suspend fun createCall(options: CallOptions, name: String, voice: Boolean): String {
        if (options != callOptions()) throw ChatFailure(Problem.Forbidden)
        return if (options.provider == CallProvider.BigBlueButton) "https://meet.example.org/join/demo-room" else jitsiLink(options, voice)
    }
    override suspend fun messageConversation(id: Long) = history.singleOrNull { it.id == id }?.conversation
        ?: throw ChatFailure(Problem.Server)
    override var me = json.decodeFromString<User>(load("profile.json")).person()
        private set
    override val myKind get() = accounts[me.id]?.accountKind
    private val addresses = accounts.mapValuesTo(mutableMapOf()) { "${it.value.name.substringBefore(' ').lowercase()}@example.org" }
    private val userUpdates = MutableSharedFlow<Set<Change>>(extraBufferCapacity = 32)
    private val websitePreviews = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    private val exampleWebsite by lazy {
        requireNotNull(json.parseToJsonElement(load("url-embed-events.json")).jsonObject.getValue("events").jsonArray.first().jsonObject.urlEmbed())
    }
    private val deletedPictures = mutableSetOf<Long>()
    private val people get() = accounts.values.filter { it.active }.map(User::person)
    override suspend fun organizationUsers() = accounts.values.map(User::entry)
    private val pendingInvites = json.decodeFromString<InviteResponse>(load("invites.json")).snapshot().let { sample ->
        // Anchor once per demo so refreshing the list doesn't extend the invitations.
        val offset = now() - sample.items.maxOf { it.created }
        val items = sample.items.map { it.copy(created = it.created + offset, expires = it.expires?.plus(offset)) }
        InvitationList(items, items.mapNotNull { item -> sample.link(item.key)?.let { item.key to it } }.toMap())
    }
    private val revoked = mutableSetOf<InviteKey>()
    private val newInvites = mutableMapOf<Invitation, String?>()
    override suspend fun inviteOptions(): InviteOptions {
        return inviteOptions(me.id, currentRole(), level, GroupDirectory(groups.associateBy { it.id }, emptyList()),
            grant(OrganizationRule.InviteLink), grant(OrganizationRule.AddSubscribers), grant(OrganizationRule.ManageGroups),
            discover(), subscriptions().mapTo(mutableSetOf()) { it.channel.id },
            defaultChannels().filter { it.selected }.mapTo(mutableSetOf()) { it.channel.id }, email = grant(OrganizationRule.Invite))
    }
    private fun addInvite(input: NewInvite, email: String? = null, url: String? = null) {
        val reusable = email == null
        val id = (pendingInvites.items + newInvites.keys).filter { it.key.reusable == reusable }.maxOf { it.key.id } + 1
        val created = now()
        val minutes = if (input.period == InvitePeriod.Default) 14400 else input.minutes
        newInvites[Invitation(InviteKey(id, reusable), email, input.role, me.id, created, minutes?.let { created + it * 60L },
            reusable || input.notify)] = url
    }
    override suspend fun createInviteLink(input: NewInvite): String {
        if (input.method != InviteMethod.Link || !inviteOptions().valid(input)) throw ChatFailure(Problem.Forbidden)
        val url = "$webOrigin/join/demo-${java.util.UUID.randomUUID()}/"
        addInvite(input, url = url)
        userUpdates.emit(setOf(Change.Invitations))
        return url
    }
    override suspend fun sendInvitations(input: NewInvite, notifyChoice: Boolean): InviteDelivery {
        if (input.method != InviteMethod.Email || !inviteOptions().valid(input)) throw ChatFailure(Problem.Forbidden)
        val rejected = mutableListOf<String>()
        val inactive = mutableSetOf<String>()
        for (address in input.recipients) {
            val match = addresses.entries.firstOrNull { it.value.equals(address, true) }
            if (match == null) addInvite(input, email = address) else {
                rejected.add(address)
                if (accounts[match.key]?.active == false) inactive.add(address)
            }
        }
        val sent = rejected.size < input.recipients.size
        if (sent) userUpdates.emit(setOf(Change.Invitations))
        return InviteDelivery(sent, rejected, inactive)
    }
    override suspend fun invitations(): InvitationList {
        val role = currentRole()
        val items = (pendingInvites.items + newInvites.keys).filter { it.key !in revoked && it.manageable(me.id, role) }
        return InvitationList(items, items.mapNotNull { item -> (pendingInvites.link(item.key) ?: newInvites[item])?.let { item.key to it } }.toMap())
    }
    override suspend fun revokeInvitation(key: InviteKey) {
        if (invitations().items.none { it.key == key }) throw ChatFailure(Problem.Forbidden)
        revoked.add(key)
        userUpdates.emit(setOf(Change.Invitations))
    }
    override suspend fun resendInvitation(id: Long) {
        if (invitations().items.none { it.key == InviteKey(id, false) }) throw ChatFailure(Problem.Forbidden)
    }
    private var retention = RetentionPolicy(MessageRetention.Forever, true)
    private var welcome = WelcomeSettings(true, "")
    private var organizationPrivacy = OrganizationPrivacy.entries.associateWith { true }
    private var language = Setting.Language("en")
    private var joinPolicy = JoinPolicy(true, EmailRule.NoDisposable)
    private val allowedDomains by lazy { json.decodeFromString<DomainResponse>(load("realm-domains.json")).snapshot().toMutableList() }
    private fun restricted(rule: IdentityRule) = identity[rule]?.let { it != IdentityPolicy.Off } == true
    private fun accountPolicy() = Change.AccountPolicy(AccountRules(restricted(IdentityRule.Name), restricted(IdentityRule.Email), "Email" in signIn.enabled, 8, 128,
        featureLevel = level, passwordLogin = "Email" in signIn.enabled || "LDAP" in signIn.enabled))

    override suspend fun setSignInMethods(enabled: Map<String, Boolean>) {
        if (currentRole() != UserRole.Owner || signIn.changes(enabled.filterValues { it }.keys) != enabled) throw ChatFailure(Problem.Forbidden)
        signIn = SignInMethods(signIn.providers.mapValues { (key, method) -> method.copy(enabled = enabled.getValue(key)) })
        userUpdates.emit(setOf(Change.SignInMethods, accountPolicy()))
    }

    override suspend fun organizationDefaults() = OrganizationDefaults(retention, welcome, level, organizationPrivacy, newUsers.newUserSettings(), language,
        code, joining = joinPolicy, signIn = signIn, externalProviders = providers, permissions = organizationRules, gifs = gifSettings,
        previews = previews, messages = messageSettings, profile = organizationProfile, identity = identity, calls = callPolicy,
        defaultAvatar = defaultAvatar, moderation = moderation, notices = notices, notifications = notifications, images = images,
        deletion = DeletionPolicy(null, null), resetLanguage = language)
    override suspend fun deactivateOrganization(days: Int?) {
        if (currentRole() != UserRole.Owner || days != null && days < 0) throw ChatFailure(Problem.Forbidden)
        // Successful local sign-out discards the synthetic organization.
    }
    override suspend fun setOrganizationImage(kind: OrganizationImage, png: ByteArray?) {
        val current = images[kind] ?: throw ChatFailure(Problem.Forbidden)
        if (!isAdmin() || !current.accepts(png)) throw ChatFailure(Problem.Forbidden)
        val url = png?.let { "/user_avatars/demo/${kind.name}.png?version=${++imageVersion}" }
        current.uploadedUrl?.let(imageData::remove)
        if (url != null) imageData[url] = requireNotNull(png).copyOf()
        images = images + (kind to current.copy(uploadedUrl = url))
        userUpdates.emit(setOf(Change.OrganizationProfileChanged))
    }
    override suspend fun setNotificationPolicy(before: NotificationPolicy, next: NotificationPolicy, level: Int) {
        if (!isAdmin() || level != this.level || notifications != before || before.change(next) == null) throw ChatFailure(Problem.Forbidden)
        notifications = next
        newUsers = newUsers.copy(notifications = notificationOptions(cloud = false))
        userUpdates.emit(setOf(Change.UserDefaults, Change.Preferences(emptyMap(), notificationOptions())))
    }
    override suspend fun noticeChannels(level: Int): List<NoticeChannel> {
        if (!isAdmin() || level != this.level || notices == null) throw ChatFailure(Problem.Forbidden)
        return directory.noticeChannels()
    }
    override suspend fun setAnnouncement(kind: Announcement, next: NoticeChannel?, level: Int) {
        val available = noticeChannels(level)
        val before = notices ?: throw ChatFailure(Problem.Forbidden)
        if (kind !in before.destinations || next != null && next !in available) throw ChatFailure(Problem.Forbidden)
        notices = before.copy(destinations = before.destinations + (kind to next?.channel?.id))
        userUpdates.emit(setOf(Change.AutomatedNoticesChanged, channelCreation()))
    }
    override suspend fun setChannelEvents(enabled: Boolean, level: Int) {
        if (!isAdmin() || level != this.level || notices?.events == null) throw ChatFailure(Problem.Forbidden)
        notices = notices?.copy(events = enabled)
        userUpdates.emit(setOf(Change.AutomatedNoticesChanged))
    }
    override suspend fun moderationChannels(level: Int): List<Channel> {
        if (!isAdmin() || level != this.level || moderation == null) throw ChatFailure(Problem.Forbidden)
        return directory.moderationChannels()
    }
    override suspend fun setModerationChannel(channel: Channel?, level: Int) {
        val available = moderationChannels(level)
        if (channel != null && channel !in available) throw ChatFailure(Problem.Forbidden)
        moderation = Moderation(channel?.id)
        userUpdates.emit(setOf(reporting()))
    }
    override suspend fun setDefaultAvatar(value: DefaultAvatar, level: Int) {
        if (!isAdmin() || level != this.level || defaultAvatar == null) throw ChatFailure(Problem.Forbidden)
        defaultAvatar = value
        userUpdates.emit(setOf(Change.UserDefaults))
    }
    private fun callOptions() = when (callPolicy.provider) {
        CallProvider.Jitsi -> CallOptions(CallProvider.Jitsi, voice = true, jitsi = callPolicy.jitsi)
        CallProvider.BigBlueButton -> CallOptions(CallProvider.BigBlueButton, voice = true)
        else -> null
    }
    override suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy) {
        if (!isAdmin() || before != callPolicy || !before.allows(next)) throw ChatFailure(Problem.Forbidden)
        callPolicy = next
        userUpdates.emit(setOf(Change.CallSettingsChanged, Change.Calls(callOptions())))
    }
    override suspend fun setIdentityRule(rule: IdentityRule, enabled: Boolean, level: Int) {
        if (!isAdmin() || level != this.level || level < rule.level ||
            rule !in identity || identity[rule] == IdentityPolicy.ServerRequired) throw ChatFailure(Problem.Forbidden)
        identity = identity + (rule to if (enabled) IdentityPolicy.On else IdentityPolicy.Off)
        userUpdates.emit(buildSet {
            add(Change.IdentityRules)
            when (rule) {
                IdentityRule.Picture -> add(Change.AvatarSettings(5, enabled))
                IdentityRule.Name, IdentityRule.Email -> add(accountPolicy())
                IdentityRule.UniqueNames -> Unit
            }
        })
    }
    override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) {
        if (currentRole() !in setOf(UserRole.Administrator, UserRole.Owner) || before != organizationProfile)
            throw ChatFailure(Problem.Forbidden)
        if (!before.canChangeTo(next)) throw ChatFailure(Problem.Rejected)
        organizationProfile = next
        userUpdates.emit(setOf(Change.OrganizationProfileChanged))
    }
    override suspend fun setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int) {
        if (currentRole() !in setOf(UserRole.Administrator, UserRole.Owner) || before != messageSettings || level != this.level)
            throw ChatFailure(Problem.Forbidden)
        messageSettings = before.applying(change, level) ?: throw ChatFailure(Problem.Rejected)
        userUpdates.emit(setOf(messageRules()))
    }
    override suspend fun setPreviews(before: PreviewSettings, next: PreviewSettings, level: Int) {
        if (currentRole() !in setOf(UserRole.Administrator, UserRole.Owner) || before != previews || !before.allows(next) ||
            level != this.level) throw ChatFailure(Problem.Forbidden)
        previews = next
        userUpdates.emit(setOf(previewChange()))
    }
    override suspend fun setGifRating(policy: GifPolicy, rating: GifRating, level: Int) {
        if (currentRole() !in setOf(UserRole.Administrator, UserRole.Owner) || policy != gifSettings || rating !in policy.ids ||
            this.level != level) throw ChatFailure(Problem.Forbidden)
        gifSettings = policy.copy(current = rating)
        userUpdates.emit(setOf(Change.GifSettings, gifSource()))
    }
    override suspend fun domains() = allowedDomains.toList()
    override suspend fun changeJoining(change: JoinChange) {
        val next = JoiningRules(joinPolicy, domains(), currentRole(), level).after(change) ?: throw ChatFailure(Problem.Forbidden)
        joinPolicy = next.policy
        allowedDomains.clear()
        allowedDomains.addAll(next.domains)
    }
    private val consentRows = json.decodeFromString<ExportConsentResponse>(load("export-consents.json")).snapshot().associateBy { it.userId }
    private val archives by lazy { json.decodeFromString<ExportResponse>(load("realm-exports.json")).snapshot(level).toMutableList() }
    private val demoArchive by lazy { java.util.Base64.getDecoder().decode(json.parseToJsonElement(load("demo-archive.json")).jsonObject.string("tar_gz")) }

    override suspend fun exports() = archives.toList()
    override suspend fun startExport(type: ExportType): Long {
        if (type !in organizationDefaults().exportChoices(currentRole())) throw ChatFailure(Problem.Forbidden)
        val id = (archives.maxOfOrNull { it.id } ?: 0L) + 1
        archives.add(OrganizationExport(id, me.id, now(), type, ExportStatus.Ready))
        return id
    }

    override suspend fun deleteExport(id: Long) {
        val index = archives.indexOfFirst { it.id == id && it.status == ExportStatus.Ready }
        if (index < 0) throw ChatFailure(Problem.Server)
        archives[index] = archives[index].copy(status = ExportStatus.Deleted, ended = now())
    }

    override suspend fun downloadExport(target: OrganizationExport, output: OutputStream, progress: (Long, Long?) -> Unit) {
        if (target !in archives || target.status != ExportStatus.Ready) throw ChatFailure(Problem.Server)
        output.write(demoArchive)
        progress(demoArchive.size.toLong(), demoArchive.size.toLong())
    }

    override suspend fun exportConsents(): List<ExportConsent> {
        if (level < 295 || currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        return accounts.values.filter { it.active && !it.bot }.map { user ->
            if (user.id == me.id) ExportConsent(user.id, preferences[Preference.PrivateExport] == Setting.Toggle(true),
                preferences[Preference.EmailVisibility] as? Setting.EmailAudience)
            else consentRows[user.id] ?: ExportConsent(user.id, false, null)
        }
    }
    override suspend fun setOrganizationLanguage(value: Setting.Language) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator) || value !in zulipLanguages) throw ChatFailure(Problem.Forbidden)
        language = value
        userUpdates.emit(setOf(Change.UserDefaults))
    }
    override suspend fun setUserDefault(key: Preference, value: Setting) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator) || !newUsers.accepts(key, value)) throw ChatFailure(Problem.Forbidden)
        newUsers = newUsers.copy(values = newUsers.values + (key to value))
        userUpdates.emit(setOf(Change.UserDefaults))
    }
    override suspend fun setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        organizationPrivacy = organizationPrivacy + (setting to value)
        userUpdates.emit(setOf(if (setting == OrganizationPrivacy.ReceiptAccess) messageRules() else Change.UserDefaults))
    }
    private var code = CodeSettings("", requireNotNull(json.parseToJsonElement(load("playground-queue.json")).jsonObject["realm_playgrounds"].playgroundList()))
    private var nextSite = code.sites.maxOf { it.id } + 1
    override suspend fun changeCodeSettings(change: CodeChange): Long? {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator) || !code.allows(change)) throw ChatFailure(Problem.Forbidden)
        val id = if (change is CodeChange.Add) nextSite++ else null
        code = when (change) {
            is CodeChange.Add -> code.copy(sites = code.sites + change.site.copy(id = requireNotNull(id)))
            is CodeChange.Remove -> CodeSettings(code.defaultTag.takeUnless { it == change.site.language }.orEmpty(), code.sites - change.site)
            is CodeChange.Default -> code.copy(defaultTag = change.tag)
        }
        userUpdates.emit(setOf(Change.Playgrounds(code.sites), Change.CodeDefault(code.defaultTag), Change.UserDefaults))
        return id
    }
    private var rules = json.decodeFromString<LinkifierResponse>(load("linkifiers.json")).items()
    private var shortcuts = LinkShortcuts(rules)
    private var nextRule = rules.maxOf { it.id } + 1
    override suspend fun linkifiers() = rules
    override suspend fun changeLinkifiers(change: LinkifierChange, level: Int): Long? {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        var created: Long? = null
        rules = when (change) {
            is LinkifierChange.Write -> {
                if (rules.any { it.rule.pattern == change.rule.pattern && it.id != change.id }) throw ChatFailure(Problem.Server)
                if (change.id == null) {
                    created = nextRule++
                    rules + Linkifier(created, change.rule)
                } else rules.map { if (it.id == change.id) it.copy(rule = change.rule) else it }
            }
            is LinkifierChange.Remove -> rules.filterNot { it.id == change.id }
            is LinkifierChange.Order -> {
                val byId = rules.associateBy(Linkifier::id)
                if (change.ids.size != rules.size || change.ids.toSet() != byId.keys) throw ChatFailure(Problem.Server)
                change.ids.map(byId::getValue)
            }
        }
        shortcuts = LinkShortcuts(rules)
        userUpdates.emit(setOf(Change.Linkifiers(rules)))
        return created
    }
    override suspend fun setWelcome(changes: WelcomeSettings) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        welcome = WelcomeSettings(changes.emails ?: welcome.emails, changes.message ?: welcome.message)
        userUpdates.emit(setOf(Change.Onboarding))
    }
    override suspend fun sendWelcomeTest(text: String): Long {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        val bot = accounts.values.find { it.system && it.bot } ?: User(accounts.keys.max() + 1, "Welcome Bot", role = 400,
            botFlag = true, botType = 1, system = true, email = "welcome@demo.example.org").also { accounts[it.id] = it }
        val sender = bot.person()
        val message = Message(nextId++, sender, Conversation.Direct.of(listOf(sender), me), now(), render(text), true)
        history = history + message
        versions[message.id] = mutableListOf(Revision(sender.id, message.timestamp, "", text))
        userUpdates.emit(setOf(Change.NewMessage, Change.People))
        return message.id
    }
    override suspend fun welcomeTestBody(id: Long) = history.singleOrNull { it.id == id && accounts[it.sender.id]?.system == true }?.body
        ?: throw ChatFailure(Problem.Server)
    override suspend fun setOrganizationRetention(value: MessageRetention) {
        if (currentRole() != UserRole.Owner) throw ChatFailure(Problem.Forbidden)
        retention = retention.copy(organization = value)
        userUpdates.emit(setOf(Change.Retention(retention)))
    }
    private var fields = json.decodeFromString<ProfileFields>(load("profile-fields.json")).fields.sortedBy { it.order }
    private var nextField = (fields.maxOfOrNull { it.id } ?: 0L) + 1
    override suspend fun customFields() = fields.map { it.customField() }

    override suspend fun changeCustomFields(change: FieldChange, level: Int): Long? {
        val schema = ProfileSchema(customFields(), providers, this.level, currentRole())
        if (level != this.level || !schema.allows(change)) throw ChatFailure(Problem.Forbidden)
        var created: Long? = null
        fields = when (change) {
            is FieldChange.Write -> {
                val id = change.original?.id ?: nextField.also { created = it; nextField++ }
                val spec = change.spec
                val removed = change.removed.mapTo(mutableSetOf()) { it.key }
                if (removed.isNotEmpty()) profileValues.replaceAll { _, values ->
                    if (values[id]?.value in removed) values - id else values
                }
                val field = FieldDefinition(id, spec.name, spec.kind.ordinal + 1, 0, spec.hint, spec.required,
                    spec.editable, spec.configuration(), spec.matching, spec.summary)
                if (created != null) fields + field else fields.map { if (it.id == id) field else it }
            }
            is FieldChange.Delete -> {
                profileValues.replaceAll { _, values -> values - change.field.id }
                fields.filterNot { it.id == change.field.id }
            }
            is FieldChange.Reorder -> change.ids.map { id -> fields.single { it.id == id } }
        }.mapIndexed { index, field -> field.copy(order = index) }
        userUpdates.emit(setOf(Change.People, Change.ProfileFields))
        return created
    }
    private val maya = json.decodeFromString<UserCard>(load("user-card.json")).user
    private val users get() = accounts.mapValues { it.value.person() }
    private val permissionSettings = json.decodeFromString<kotlinx.serialization.json.JsonObject>(load("group-rules.json"))
    private val groupRules = permissionSettings.groupRules()
    private var groups = json.decodeFromString<GroupList>(load("user-groups.json")).groups.map(GroupWire::group)
    private val botPolicy get() = BotPolicy(grant(OrganizationRule.Bots), grant(OrganizationRule.IncomingBots), domain = "demo.example.org")
    private val topicRules = TopicRules("general chat", allowEmpty = true, limit = 60, noTopicAlias = true)
    private val sampleSummary by lazy { json.parseToJsonElement(load("topic-summary.json")).jsonObject.summaryBody() }
    private fun topicPolicy() = Change.Topics(topicRules.copy(summarize = grant(OrganizationRule.Summarize)))
    private val demoKeys = mutableMapOf<Long, BotKey>()
    private val webhooks = mutableMapOf<Long, WebhookService>()
    private var embedded = json.parseToJsonElement(load("embedded-bot-queue.json")).jsonObject.embeddedSnapshot(10)
    override suspend fun embeddedBot(id: Long): EmbeddedSnapshot? {
        val bot = accounts[id]?.entry() ?: throw ChatFailure(Problem.Forbidden)
        if (!UsersPanel(organizationUsers()).canConfigureEmbedded(me.id, bot)) throw ChatFailure(Problem.Forbidden)
        return embedded?.takeIf { it.id == id }
    }
    override suspend fun updateEmbeddedBot(before: EmbeddedSnapshot, field: String, value: String) {
        if (embeddedBot(before.id) !== before || before.options.fields.singleOrNull() != field) throw ChatFailure(Problem.DirectoryChanged)
        embedded = EmbeddedSnapshot(before.id, before.options, mapOf(field to value))
        userUpdates.emit(setOf(Change.BotService(before.id)))
    }
    private val integrations by lazy { json.parseToJsonElement(load("integration-queue.json")).jsonObject.integrations() }
    override suspend fun integrations(bot: OrganizationUser): IntegrationCatalog {
        if (!UsersPanel(organizationUsers(), level = level).canIntegrate(me.id, bot)) throw ChatFailure(Problem.Forbidden)
        val channels = subscriptions().map { IntegrationChannel(it.channel, if (it.topics == TopicPolicy.Inherit) TopicPolicy.AllowEmpty else it.topics) }
        return IntegrationCatalog(integrations, channels.sortedBy { it.channel.name }, 60)
    }
    override suspend fun integrationUrl(id: Long, form: IntegrationForm) = form.url(webOrigin, botKey(id, false))
    override suspend fun webhook(id: Long): WebhookService {
        val bot = accounts[id]?.entry() ?: throw ChatFailure(Problem.Server)
        if (UserAction.Webhook !in UsersPanel(organizationUsers()).actions(me.id, bot)) throw ChatFailure(Problem.Forbidden)
        return webhooks[id] ?: throw ChatFailure(Problem.Server)
    }
    override suspend fun createUser(input: NewMember, password: String): Long {
        if (!isAdmin()) throw ChatFailure(Problem.Forbidden)
        if (!input.valid || input != input.normalized || password.isBlank() || !accountPolicy().rules.validPassword(password) ||
            addresses.values.any { it.equals(input.email, true) } || accounts.values.any { it.email.equals(input.email, true) })
            throw ChatFailure(Problem.Rejected)
        checkUniqueName(input.name)
        val id = accounts.keys.max() + 1
        accounts[id] = User(id, input.name, role = UserRole.Member.code, botFlag = false, deliveryEmail = input.email)
        addresses[id] = input.email
        userUpdates.emit(setOf(Change.People))
        return id
    }
    override suspend fun createBot(input: NewBot): Long {
        val bot = input.normalized
        if (!bot.valid || !botPolicy.permits(accounts.getValue(me.id).entry(), bot.kind, ::groups)) throw ChatFailure(Problem.Forbidden)
        val email = bot.email(requireNotNull(botPolicy.domain))
        checkUniqueName(bot.name)
        if (accounts.values.any { it.active && it.name == bot.name || it.email.equals(email, true) }) throw ChatFailure(Problem.Server)
        val id = accounts.keys.max() + 1
        accounts[id] = User(id, bot.name, role = UserRole.Member.code, botFlag = true, owner = me.id, botType = bot.kind.code,
            email = email, deliveryEmail = email)
        if (bot.kind == BotKind.Outgoing) webhooks[id] = WebhookService(bot.webhook, "demo-${java.util.UUID.randomUUID()}")
        userUpdates.emit(setOf(Change.People))
        return id
    }
    override suspend fun botKey(id: Long, regenerate: Boolean): BotKey {
        val target = accounts[id]?.entry() ?: throw ChatFailure(Problem.Server)
        if (UserAction.BotKey !in UsersPanel(organizationUsers()).actions(me.id, target)) throw ChatFailure(Problem.Forbidden)
        if (regenerate) demoKeys.remove(id)
        return demoKeys.getOrPut(id) { BotKey("demo-${java.util.UUID.randomUUID()}") }
    }
    override suspend fun groups() = groups
    override suspend fun permissionCatalog() = PermissionCatalog(level, 1, organizationRules, groupSettings(), groups,
        organizationUsers(), if (isAdmin()) directory.permissionChannels() else discover(), subscriptions().map { it.channel.id }.toSet())
    override suspend fun saveGroup(edit: GroupEdit): Long {
        var updated = if (edit.original == null) edit.input.copy(id = groups.maxOf { it.id } + 1) else edit.input
        if (edit.original == null) {
            val directory = GroupDirectory(groups.associateBy { it.id }, people)
            for ((rule, options) in groupRules) if (updated.permission(rule) == null) {
                updated = updated.withPermission(rule, options.initial(directory, me.id))
            }
        }
        if (groups.any { it.id != updated.id && it.name.equals(updated.name, true) }) throw ChatFailure(Problem.Server)
        groups = groups.filterNot { it.id == updated.id }.map {
            if (updated.inactive) it.copy(subgroups = it.subgroups - updated.id) else it
        } + updated
        userUpdates.emit(setOf(Change.Groups))
        return updated.id
    }
    private val profileValues = mutableMapOf(maya.id to maya.profile(fields, users).fields.associateBy { it.id })
    private var custom = json.parseToJsonElement(load("emoji-queue.json")).jsonObject.getValue("realm_emoji").jsonObject.customEmoji()
    override suspend fun customEmoji() = custom
    override suspend fun currentRole() = accounts.getValue(me.id).entry().role
    private suspend fun isAdmin() = currentRole() in listOf(UserRole.Owner, UserRole.Administrator)
    override suspend fun folderAdmin() = isAdmin()
    override suspend fun setDefaultChannel(id: Long, selected: Boolean) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
        directory.setDefaultChannel(id, selected)
        userUpdates.emit(setOf(Change.DefaultChannels))
    }
    override suspend fun myAccount() = profile(me.id)
    private val storage by lazy { json.decodeFromString<StorageResponse>(load("bot-storage.json")).storage.toMutableMap() }
    override suspend fun botStorage(): Map<String, String> {
        if (currentRole() != UserRole.Bot) throw ChatFailure(Problem.Forbidden)
        return storage.toMap()
    }
    override suspend fun writeBotEntry(key: String, value: String?) {
        if (currentRole() != UserRole.Bot) throw ChatFailure(Problem.Forbidden)
        if (value != null) storage[key] = value
        else if (storage.remove(key) == null) throw ChatFailure(Problem.Server)
    }
    override suspend fun changeName(name: String): Profile {
        if (restricted(IdentityRule.Name) && !isAdmin()) throw ChatFailure(Problem.Forbidden)
        if (!validFullName(name)) throw ChatFailure(Problem.Server)
        rename(me.id, name.trim())
        return myAccount()
    }
    private fun checkUniqueName(name: String, except: Long? = null) {
        if (!restricted(IdentityRule.UniqueNames)) return
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).uppercase().lowercase()
        val target = normalized(name)
        if (accounts.values.any { it.id != except && normalized(it.name) == target }) throw ChatFailure(Problem.Rejected)
    }
    private fun rename(id: Long, name: String) {
        checkUniqueName(name, id)
        val before = accounts.getValue(id)
        val updated = before.copy(name = name)
        accounts[id] = updated
        val person = updated.person()
        if (id == me.id) me = person
        directory.rename(before.person(), person)
        history = history.map { message ->
            val chat = message.conversation as? Conversation.Direct
            message.copy(sender = if (message.sender.id == id) person else message.sender,
                conversation = if (chat != null && chat.people.any { it.id == id })
                    Conversation.Direct.of(chat.people.map { if (it.id == id) person else it }, me) else message.conversation)
        }
    }
    override suspend fun updateUser(id: Long, change: UserMutation) {
        val user = accounts[id] ?: throw ChatFailure(Problem.Server)
        val panel = UsersPanel(organizationUsers(), level = level, deleteMessages = currentRole() == UserRole.Owner)
            .copy(botDomain = botPolicy.domain, avatarMiB = 5)
        when (change) {
            is BotEdit -> {
                val bot = user.entry()
                if (!change.valid(panel, me.id, bot)) throw ChatFailure(Problem.Forbidden)
                when (change) {
                    is BotEdit.Name -> rename(id, change.name)
                    is BotEdit.Picture -> {
                        user.avatar?.let(botPictures::remove)
                        val url = "/user_avatars/bot-$id.png?v=${java.util.UUID.randomUUID()}"
                        botPictures[url] = change.png.copyOf()
                        accounts[id] = user.copy(avatar = url)
                        deletedPictures.remove(id)
                    }
                    is BotEdit.Role -> accounts[id] = user.copy(role = change.role.code)
                    is BotEdit.Owner -> accounts[id] = user.copy(owner = change.user.person.id)
                    is BotEdit.Webhook -> {
                        val service = webhook(id)
                        if (change.original != service.config) throw ChatFailure(Problem.Server)
                        webhooks[id] = WebhookService(change.updated, service.token)
                        userUpdates.emit(setOf(Change.BotService(id)))
                        return
                    }
                    is BotEdit.Address -> {
                        val email = "${change.username}-bot@${change.domain}"
                        if (accounts.values.any { it.id != id && it.email.equals(email, true) }) throw ChatFailure(Problem.Server)
                        accounts[id] = user.copy(email = email, deliveryEmail = email)
                    }
                }
            }
            is UserMutation.Rename -> {
                if (user.bot || UserAction.Rename !in panel.actions(me.id, user.entry()) || !validFullName(change.name)) throw ChatFailure(Problem.Forbidden)
                rename(id, change.name)
            }
            is UserMutation.ChangeRole -> {
                if (user.bot || change.role !in panel.roles(me.id, user.entry())) throw ChatFailure(Problem.Forbidden)
                accounts[id] = user.copy(role = change.role.code)
                val owners = accounts.values.filter { it.role == UserRole.Owner.code }.mapTo(mutableSetOf()) { it.id }
                val admins = accounts.values.filter { it.role == UserRole.Administrator.code }.mapTo(mutableSetOf()) { it.id }
                val moderators = accounts.values.filter { it.role == UserRole.Moderator.code }.mapTo(mutableSetOf()) { it.id }
                val members = accounts.values.filter { !it.bot && it.active && it.role == UserRole.Member.code }.mapTo(mutableSetOf()) { it.id }
                groups = groups.map { when (it.name.takeIf { _ -> it.system }) {
                    "role:owners" -> it.copy(members = owners)
                    "role:administrators" -> it.copy(members = admins)
                    "role:moderators" -> it.copy(members = moderators)
                    "role:members" -> it.copy(members = members)
                    "role:fullmembers" -> it.copy(members = fullMembers(members))
                    else -> it
                } }
            }
            UserMutation.Reactivate -> {
                if (UserAction.Reactivate !in panel.actions(me.id, user.entry())) throw ChatFailure(Problem.Forbidden)
                accounts[id] = user.copy(active = true)
            }
            UserMutation.DeactivateBot -> {
                if (UserAction.DeactivateBot !in panel.actions(me.id, user.entry())) throw ChatFailure(Problem.Forbidden)
                accounts[id] = user.copy(active = false)
            }
            is UserMutation.ReactivateBot -> {
                val target = user.entry()
                if (UserAction.ReactivateBot !in panel.actions(me.id, target) || change.owner != panel.ownerState(target) ||
                    !botPolicy.permits(accounts.getValue(me.id).entry(), requireNotNull(target.botKind), ::groups))
                    throw ChatFailure(Problem.Forbidden)
                accounts[id] = user.copy(active = true, owner = if (change.owner == BotOwnerState.Transfer) me.id else user.owner)
                if (change.owner == BotOwnerState.Transfer) demoKeys.remove(id)
            }
            is UserMutation.ProfileData -> {
                if (UserAction.Profile !in panel.actions(me.id, user.entry())) throw ChatFailure(Problem.Forbidden)
                updateFields(id, change.fields)
            }
            is UserMutation.Status -> {
                if (UserAction.Status !in panel.actions(me.id, user.entry())) throw ChatFailure(Problem.Forbidden)
                val merged = ManagedStatus(change.original, change.value).refresh(userStatus(id))
                if (!merged.valid) throw ChatFailure(Problem.Server)
                statuses = statuses + (id to merged.value)
                userUpdates.emit(setOf(Change.Statuses(mapOf(id to merged.value))))
                return
            }
            is UserMutation.Deactivate -> {
                if (UserAction.Deactivate !in panel.actions(me.id, user.entry()) || !change.valid(panel)) throw ChatFailure(Problem.Forbidden)
                val targets = accounts.values.filter { it.id == id || it.bot && it.owner == id }.map { it.id }.toSet()
                for (target in targets) {
                    accounts[target] = accounts.getValue(target).copy(active = false)
                    if (UserDeletion.Profile in change.delete) {
                        accounts[target]?.avatar?.let(botPictures::remove)
                        accounts[target] = accounts.getValue(target).copy(avatar = null)
                        rename(target, "Deleted user")
                        deletedPictures.add(target)
                    }
                }
                if (UserDeletion.Profile in change.delete) {
                    history = history.map { if (it.sender.id in targets) it.copy(avatar = null) else it }
                    statuses = statuses - targets
                    userUpdates.emit(setOf(Change.Statuses(targets.associateWith { UserStatus() })))
                }
                history = history.filterNot { message ->
                    if (message.sender.id !in targets) return@filterNot false
                    val category = when (val chat = message.conversation) {
                        is Conversation.Direct -> UserDeletion.DirectMessages
                        is Conversation.Thread -> if (channelInfo(chat.channel.id).channel.private) UserDeletion.PrivateMessages else UserDeletion.PublicMessages
                    }
                    if (category in change.delete) versions.remove(message.id)
                    category in change.delete
                }
            }
        }
        userUpdates.emit(buildSet {
            add(Change.People)
            if (change is UserMutation.Rename || change is UserMutation.Deactivate || change is BotEdit.Name) add(Change.History)
            if (id == me.id) add(Change.AccountChanged)
        })
    }
    override suspend fun requestEmail(email: String) {
        if (restricted(IdentityRule.Email) && !isAdmin()) throw ChatFailure(Problem.Forbidden)
        if (people.any { profile(it.id).email.equals(email, true) }) throw ChatFailure(Problem.Server)
    }
    override suspend fun changePassword(current: String, replacement: String) {
        if (current != "demo-only") throw ChatFailure(Problem.Server)
    }
    private var personalKey = PersonalKey("demo-personal-key")
    override suspend fun unlockPersonalKey(username: String?, password: String?): PersonalKey {
        if (username != addresses[me.id] || password != "demo-only") throw ChatFailure(Problem.Credentials)
        return personalKey
    }
    override suspend fun regeneratePersonalKey(reviewed: PersonalKey): PersonalKey {
        if (reviewed !== personalKey) throw ChatFailure(Problem.Credentials)
        personalKey = PersonalKey("demo-" + java.util.UUID.randomUUID())
        return personalKey
    }
    override suspend fun deactivateSelf() = Unit // Leaving the demo discards the whole workspace.
    override suspend fun uploadEmoji(name: String, file: Upload) {
        if (!validEmojiName(name) || name in EmojiCatalog(custom).names) throw ChatFailure(Problem.Server)
        val id = (custom.keys.maxOfOrNull { it.toLong() }?.plus(1) ?: 1L).toString()
        val url = "/user_avatars/1/emoji/images/$id.png"
        documents[url] = file
        custom = custom + (id to CustomEmoji(id, name, url, null, false, me.id))
    }
    override suspend fun deactivateEmoji(name: String) {
        val item = EmojiCatalog(custom).names[name] ?: throw ChatFailure(Problem.Server)
        custom = custom + (item.id to item.copy(inactive = true))
    }
    private var avatar: ByteArray? = null
    private var avatarPath: String? = null
    private val botPictures = mutableMapOf<String, ByteArray>()
    override suspend fun setAvatar(png: ByteArray?): String? {
        if (restricted(IdentityRule.Picture) && !isAdmin()) throw ChatFailure(Problem.Forbidden)
        avatar = png?.copyOf()
        avatarPath = png?.let { "/user_avatars/demo.png?v=${++imageVersion}" }
        history = history.map { if (it.sender.id == me.id) it.copy(avatar = avatarPath) else it }
        return avatarPath
    }
    override suspend fun downloadAvatar(url: String, output: OutputStream) {
        imageData[url]?.let { output.write(it); return }
        botPictures[url]?.let { output.write(it); return }
        if (custom.values.any { it.image == url }) {
            documents[url]?.let { return copyDocument(it, output) { _, _ -> } }
            val name = url.substringAfterLast('/')
            withContext(Dispatchers.IO) { requireNotNull(javaClass.getResourceAsStream("/demo/$name")).use { it.copyTo(output) } }
            return
        }
        if (url == maya.avatar && maya.id !in deletedPictures) {
            withContext(Dispatchers.IO) { requireNotNull(javaClass.getResourceAsStream("/demo/maya.png")).use { it.copyTo(output) } }
            return
        }
        if (url != avatarPath) throw ChatFailure(Problem.Server)
        output.write(avatar ?: throw ChatFailure(Problem.Server))
    }
    override suspend fun updateProfile(changes: List<ProfileField>) {
        updateFields(me.id, changes)
    }
    private fun updateFields(id: Long, changes: List<ProfileField>) {
        profileValues[id] = profileValues[id].orEmpty() + changes.associateBy { it.id }
    }
    override suspend fun profile(id: Long): Profile {
        val account = accounts[id] ?: throw ChatFailure(Problem.Server)
        val user = if (id == maya.id) maya else ProfileUser(id, account.name, email = if (account.bot) account.email else account.deliveryEmail,
            timezone = "Europe/London", joined = "2025-01-19T13:00:00+00:00")
        val profile = user.copy(name = account.name, role = account.role, active = account.active, bot = account.botFlag, values = null,
            imported = account.imported, botType = account.botType, owner = account.owner, system = account.system || account.crossRealm,
            avatar = if (account.bot) account.avatar else user.avatar)
            .profile(if (account.bot) emptyList() else fields, users)
        val updated = profile.copy(fields = profile.fields.map { field ->
            val saved = profileValues[id]?.get(field.id) ?: field
            val value = saved.value.takeUnless { field.kind == FieldKind.Choice && it !in field.options }.orEmpty()
            field.copy(value = value, people = saved.people.map { users[it.id] ?: it },
                unresolvedPeople = saved.people.mapNotNullTo(mutableSetOf()) { person ->
                    person.id.takeUnless { accounts[it]?.active == true && accounts[it]?.deleted == false }
                })
        })
        if (id != me.id) return if (id in deletedPictures) updated.copy(avatar = null) else updated
        return updated.copy(email = "alex@example.org", avatar = avatarPath,
            timezone = (preferences[Preference.ProfileZone] as? Setting.TimeZone)?.id ?: profile.timezone)
    }
    override suspend fun profileByEmail(email: String) = people.map { profile(it.id) }.firstOrNull { it.email.equals(email, true) }
        ?: throw ChatFailure(Problem.Server)
    override suspend fun isSubscribed(user: Long, channel: Long) = subscribers(channel).any { it.id == user }
    override suspend fun channelMemberships(id: Long) = discover().map { ChannelMembership(it, isSubscribed(id, it.channel.id)) }
    private fun List<Message>.unreadIds() = filter { it.unread }.map { Triple(it.id, it.conversation.key, it.mentioned || it.wildcardMentioned) }
    private fun List<Message>.unreads() = Change.Unreads(filter { it.unread }.groupBy { it.conversation.key }.values.map { rows ->
        val mentions = rows.filter { it.mentioned || it.wildcardMentioned }.mapTo(mutableSetOf()) { it.id }
        UnreadRevision(rows.map { it.id }, mentions).row(rows.last().conversation)
    }.sortedByDescending { it.last })

    private val signal = Attachment("transmission.svg", "/user_uploads/1/demo/design/transmission.svg")
    private var history = listOf("upload-links.json", "messages.json").flatMap {
        json.decodeFromString<Messages>(load(it)).page(me).messages
    }.let { messages ->
        val offset = now() - messages.last().timestamp - 120
        val example = Message(98, accounts.getValue(7).person(), Conversation.Thread(Channel(20, "design"), "Type scale"),
            messages.first().timestamp - 60, """<p><a href="${signal.url}">${signal.name}</a></p>""", unread = false)
        (listOf(example) + messages).map { it.copy(timestamp = it.timestamp + offset) }
    }
        set(value) {
            val previous = field.unreadIds()
            val before = field.count { it.starred }
            field = value
            if (previous != value.unreadIds()) userUpdates.tryEmit(setOf(value.unreads()))
            val count = value.count { it.starred }
            if (count != before) userUpdates.tryEmit(setOf(Change.StarCount(count)))
        }
    private var nextId = history.last().id + 1
    private val versions = (json.decodeFromString<Map<Long, String>>(load("demo-sources.json")) + (98L to signal.markdown())).let { sources ->
        history.associateTo(mutableMapOf()) { message ->
            message.id to mutableListOf(Revision(message.sender.id, message.timestamp, message.topic, sources.getValue(message.id)))
        }
    }
    private val Message.topic get() = (conversation as? Conversation.Thread)?.topic.orEmpty()
    private val documents = java.util.concurrent.ConcurrentHashMap<String, Upload>()
    private val demoGifs = DemoGifs(documents)
    private fun gifSource() = Change.Gifs(demoGifs.takeUnless { gifSettings.current == GifRating.Disabled })
    private val uploads = mutableListOf<OwnedFile>()
    private var nextFileId = 1L

    init {
        fun seed(file: Upload, created: Long) {
            val attachment = Attachment(file.name, "/user_uploads/1/demo/design/${file.name}")
            documents[attachment.url] = file
            uploads.add(OwnedFile(nextFileId++, attachment, requireNotNull(file.size), created, emptyList()))
        }
        val shared = history.find { it.id == 103L }?.timestamp ?: now()
        // The bot's upload is downloadable, but does not belong in the demo user's My uploads.
        documents[signal.url] = Upload(signal.name, "image/svg+xml", null) {
            requireNotNull(javaClass.getResourceAsStream("/demo/${signal.name}"))
        }
        documents["/user_uploads/1/demo/design/motion.md"] = Upload("motion.md", "text/markdown", null) {
            """# Launch sequence

            |Start with the [radio signal](${signal.url}).
            |
            |Then launch the rocket:
            |user_uploads/1/demo/gifs/rocket.gif
            """.trimMargin().byteInputStream()
        }
        for ((name, size) in listOf("inter.png" to 41294L, "mono.png" to 14371L)) {
            seed(Upload(name, "image/png", size) { requireNotNull(javaClass.getResourceAsStream("/demo/$name")) }, shared - 60)
        }
        val scale = "Inter\nTitle: 18 sp\nBody: 15 sp\n"
        seed(Upload("type-scale.txt", "text/plain", scale.length.toLong()) { scale.byteInputStream() }, shared - 300)
        val notes = "Try the new type scale on a smaller screen.\n"
        seed(Upload("review-notes.txt", "text/plain", notes.length.toLong()) { notes.byteInputStream() }, now() - 300)
    }
    private val outbox = mutableMapOf<Long, Delivery>()
    private var nextDeliveryId = 1L
    private var privacy = Privacy.entries.associateWith { true }
    private val mutedUsers = mutableSetOf<Long>()
    private var alerts = json.decodeFromString<AlertList>(load("alert-words.json")).words
    override suspend fun alertWords() = alerts
    override suspend fun changeAlertWord(word: String, add: Boolean): List<String> {
        alerts = if (add) (alerts + word).distinctBy { it.lowercase() } else alerts.filterNot { it.equals(word, true) }
        return alerts
    }
    private val reasons = json.decodeFromString<DemoModeration>(load("report-queue.json")).types.associate { it.key to it.name }
    private fun reporting() = Change.Moderation(if (moderation?.channelId == null) emptyMap() else reasons)
    override suspend fun report(id: Long, reason: String, description: String) {
        if (history.none { it.id == id } || reason !in reporting().types || reason == "other" && description.isBlank())
            throw ChatFailure(Problem.Server)
    }
    override suspend fun muteUser(id: Long, mute: Boolean) {
        if (id == me.id || id !in users) throw ChatFailure(Problem.Forbidden)
        if (mute) {
            mutedUsers.add(id)
            history = history.map { if (it.sender.id == id) it.copy(unread = false) else it }
        } else mutedUsers.remove(id)
    }
    private var statuses = mapOf(2L to UserStatus("Design review", Emoji("art", "1f3a8")), 3L to UserStatus("In a meeting"))
    override suspend fun setStatus(status: UserStatus) { statuses = statuses + (me.id to status) }
    override suspend fun userStatus(id: Long) = statuses[id] ?: UserStatus()
    override suspend fun presence(cursor: Long, input: Boolean): PresencePage {
        val time = now()
        return PresencePage(mapOf(1L to LastSeen(time, time), 2L to LastSeen(time - 10, time),
            3L to LastSeen(time - 300, time), 5L to LastSeen(time - 60, time)), time, cursor + 1)
    }
    override suspend fun setPrivacy(setting: Privacy, value: Boolean) { privacy = privacy + (setting to value) }
    private val settingsQueue = json.parseToJsonElement(load("preferences-queue.json")).jsonObject
    private val devices = json.parseToJsonElement(load("push-devices.json")).jsonObject.pushDevices()
    override suspend fun pushDevices() = devices
    override suspend fun testPush(deviceId: Long) {
        if (devices.none { it.id == deviceId && it.active }) throw ChatFailure(Problem.Rejected)
    }
    private val level = requireNotNull(settingsQueue.number("zulip_feature_level")).toInt()
    private var gifSettings = requireNotNull(json.parseToJsonElement(load("gif-queue.json")).jsonObject.gifPolicy(level))
    private var callPolicy = json.parseToJsonElement(load("call-policy.json")).jsonObject.let {
        requireNotNull(it.callPolicy(requireNotNull(it.number("zulip_feature_level")).toInt()))
    }
    private var organizationRules = requireNotNull(json.parseToJsonElement(load("organization-permissions.json")).jsonObject.organizationRules(level, 1))
    private fun grant(rule: OrganizationRule) = organizationRules.values.getValue(rule)

    // In the demo Theo joined yesterday; the other regular members joined a month ago.
    private fun fullMembers(members: Set<Long>) = members.filterTo(mutableSetOf()) { id ->
        (organizationRules.waitingDays ?: 0) <= (if (id == 3L) 1 else 30)
    }

    override suspend fun webPublicChannels(): List<WebPublicChannel> {
        if (!isAdmin()) throw ChatFailure(Problem.Forbidden)
        return directory.webPublicChannels()
    }
    override suspend fun setWebAccess(enabled: Boolean) {
        val web = organizationRules.webAccess ?: throw ChatFailure(Problem.Forbidden)
        if (!isAdmin()) throw ChatFailure(Problem.Forbidden)
        organizationRules = organizationRules.copy(webAccess = web.copy(enabled = enabled))
        userUpdates.emit(setOf(Change.OrganizationPermissions, channelCreation()))
    }

    override suspend fun setGuestSetting(setting: GuestSetting, enabled: Boolean) {
        if (currentRole() !in setOf(UserRole.Owner, UserRole.Administrator) || setting !in organizationRules.guests)
            throw ChatFailure(Problem.Forbidden)
        organizationRules = organizationRules.copy(guests = organizationRules.guests + (setting to enabled))
        userUpdates.tryEmit(setOf(Change.OrganizationPermissions, Change.Guests(level, organizationRules.guests)))
    }

    override suspend fun setWaitingPeriod(days: Int) {
        if (currentRole() != UserRole.Owner || days < 0 || organizationRules.waitingDays == null) throw ChatFailure(Problem.Forbidden)
        organizationRules = organizationRules.copy(waitingDays = days)
        val members = groups.single { it.system && it.name == "role:members" }.members
        groups = groups.map { if (it.system && it.name == "role:fullmembers") it.copy(members = fullMembers(members)) else it }
        userUpdates.emit(setOf(Change.OrganizationPermissions, Change.Groups, groupSettings()))
    }

    override suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) {
        if (grant(rule) != old || !organizationGrants(mutedUsers.toSet()).valid(rule, value)) throw ChatFailure(Problem.Forbidden)
        organizationRules = organizationRules.copy(values = organizationRules.values + (rule to value))
        userUpdates.emit(buildSet {
            add(Change.OrganizationPermissions)
            when (rule) {
                OrganizationRule.PublicChannel, OrganizationRule.PrivateChannel, OrganizationRule.WebChannel,
                OrganizationRule.TopicPolicy -> add(channelCreation())
                OrganizationRule.CreateGroups, OrganizationRule.ManageGroups, OrganizationRule.DeletePolicy -> add(groupSettings())
                OrganizationRule.Bots, OrganizationRule.IncomingBots, OrganizationRule.AddSubscribers, OrganizationRule.DeleteAny -> add(userPolicy())
                OrganizationRule.Emoji -> add(Change.EmojiPolicy(value))
                OrganizationRule.Summarize -> add(topicPolicy())
                else -> Unit
            }
            if (rule in setOf(OrganizationRule.MoveWithin, OrganizationRule.MoveAcross, OrganizationRule.Resolve,
                    OrganizationRule.Direct, OrganizationRule.StartDirect, OrganizationRule.DeleteAny, OrganizationRule.DeleteOwn,
                    OrganizationRule.MentionMany)) add(messageRules())
            if (rule in setOf(OrganizationRule.Invite, OrganizationRule.InviteLink, OrganizationRule.AddSubscribers,
                    OrganizationRule.ManageGroups)) add(Change.InvitePermissions)
        })
    }

    private fun channelCreation() = Change.ChannelCreation(ChannelCreationPolicy(grant(OrganizationRule.PublicChannel),
        grant(OrganizationRule.PrivateChannel), grant(OrganizationRule.WebChannel), grant(OrganizationRule.TopicPolicy),
        webEnabled = true, spectators = organizationRules.webAccess?.enabled == true, nameLimit = 60, descriptionLimit = 1024,
        announcementChannel = notices?.destinations?.get(Announcement.Channels)))
    private fun groupSettings() = Change.GroupSettings(grant(OrganizationRule.CreateGroups), grant(OrganizationRule.ManageGroups),
        groupRules, permissionSettings.channelRules(), grant(OrganizationRule.DeletePolicy), organizationRules.waitingDays)
    private fun userPolicy() = Change.UserPolicy(level, grant(OrganizationRule.DeleteAny), botPolicy, grant(OrganizationRule.AddSubscribers), 2)
    private val organizationQueue = json.parseToJsonElement(load("organization-privacy-queue.json")).jsonObject
    private var images = organizationQueue.organizationImages(level)
    private var imageVersion = 0L
    private val imageData = mutableMapOf<String, ByteArray>()
    private var previews = requireNotNull(organizationQueue.previewSettings(level))
    private var messageSettings = requireNotNull(organizationQueue.messageSettings(level))
    private var organizationProfile = requireNotNull(organizationQueue.organizationProfile(level))
    private var identity = organizationQueue.identityRules(level)
    private var defaultAvatar = organizationQueue.defaultAvatar(level)
    private var moderation = organizationQueue.moderation(level)
    private var notices = organizationQueue.notices(level)
    private var notifications = organizationQueue.notificationPolicy(level)?.copy(digests = true)
    private fun previewChange() = Change.Previews(previews.images != false, previews.size ?: PreviewSize.Normal)
    private var signIn = requireNotNull(organizationQueue.signInMethods(level))
    private val providers = organizationQueue.externalProviders()
    private val initialSettings = settingsQueue.getValue("user_settings").jsonObject
    private val savedFeatures = SavedFeatures(level, settingsQueue.number("max_reminder_note_length")?.toInt(),
        settingsQueue.number("max_message_length")?.toInt() ?: LEGACY_MESSAGE_LIMIT)
    private var preferences = initialSettings.preferences(canSummarize = true)
    private fun notificationOptions(cloud: Boolean = true) = NotificationOptions(initialSettings.sounds(), push = true,
        digest = notifications?.digests == true, cloud = cloud, emailContent = notifications?.emailContent != false)
    private var newUsers = PreferenceState(preferences, notificationOptions(cloud = false),
        level, initialSettings.emojiChoices()).newUserSettings()
    private val personalChoices = mutableSetOf<Preference>()
    override suspend fun resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean) {
        if (!isAdmin() || !key.canReset(level) || ids.isEmpty() || ids.any { accounts[it]?.bot != false })
            throw ChatFailure(Problem.Forbidden)
        if (me.id !in ids || preserve && key in personalChoices || preferences[key] == value) return
        val clear = key == Preference.DraftSync && value == Setting.Toggle(false)
        if (key == Preference.DraftSync && value is Setting.Toggle) library.sync(value.enabled)
        preferences = preferences + (key to value)
        userUpdates.emit(setOf(Change.Preferences(mapOf(key to value), draftsCleared = clear)))
    }
    override suspend fun setPreference(key: Preference, value: Setting) {
        if (preferences[key] != value) personalChoices.add(key)
        if (key == Preference.DraftSync && value is Setting.Toggle) library.sync(value.enabled)
        preferences = preferences + (key to value)
    }
    override suspend fun typing(target: TypingTarget, start: Boolean) = Unit
    private fun directRules() = DirectRules(grant(OrganizationRule.Direct), grant(OrganizationRule.StartDirect))
    private fun limit(field: MessageLimit) = messageSettings.seconds.getValue(field)?.toLong()
    private fun messageRules() = Change.MessageRules(MessagePolicy(level, editing = messageSettings.editing, history = messageSettings.history,
        editLimit = limit(MessageLimit.Edit), deleteLimit = limit(MessageLimit.Delete),
        direct = directRules(),
        receipts = organizationPrivacy.getValue(OrganizationPrivacy.ReceiptAccess),
        broadcast = grant(OrganizationRule.MentionMany),
        move = MovePolicy(MoveGroups(grant(OrganizationRule.MoveWithin), grant(OrganizationRule.MoveAcross), grant(OrganizationRule.Resolve)),
            withinLimit = limit(MessageLimit.Within), acrossLimit = limit(MessageLimit.Across)),
        delete = DeleteGroups(grant(OrganizationRule.DeleteAny), grant(OrganizationRule.DeleteOwn))))

    override fun changes() = flow {
        emit(setOf<Change>(Change.Registered, Change.Alerts(alerts), Change.MutedUsers(mutedUsers.toSet()), Change.PrivacySettings(privacy, TypingTiming(supportsEdits = true)),
            Change.Subscriptions(subscriptions()), Change.Visibility(topicSettings.entries.values.toList()), Change.Statuses(statuses), reporting(),
            Change.Views(views()), history.unreads(), Change.StarCount(history.count { it.starred }),
            Change.DirectHistory(history.mapNotNull { row ->
                val dm = row.conversation as? Conversation.Direct ?: return@mapNotNull null
                DirectEntry(row.id, dm.people.mapTo(mutableSetOf()) { it.id } - me.id)
            }),
            Change.Reminders(outbox.values.mapNotNull(Delivery::reminderMark).associateBy(ReminderMark::id)),
            Change.Linkifiers(rules),
            Change.Playgrounds(code.sites), Change.CodeDefault(code.defaultTag), gifSource(), previewChange(),
            organizationQueue.getValue("realm_default_external_accounts").externalAccountPatterns(),
            Change.UploadLimit(uploadLimitMiB),
            Change.EmojiList(custom),
            Change.EmojiPolicy(grant(OrganizationRule.Emoji)),
            userPolicy(),
            Change.Guests(level, organizationRules.guests),
            messageRules(),
            topicPolicy(),
            Change.Retention(retention),
            channelCreation(),
            Change.AvatarSettings(5, restricted(IdentityRule.Picture)),
            accountPolicy(),
            Change.CanHideLinkPreviews,
            Change.Calls(callOptions()),
            Change.Preferences(preferences, notificationOptions(),
                level, savedFeatures.noteLimit, savedFeatures.messageLimit, initialSettings.emojiChoices()),
            Change.Folders(folders(), FolderLimits(60, 1024, true)),
            groupSettings(),
            Change.PresenceStart(PresenceConfig(presence(-1, false), 60, 140))))
        val inbox = topicKey(20, "Inbox layout")
        emit(setOf(Change.Typing(mapOf(Typist(inbox, 2) to true, Typist(inbox, 6, 111) to true))))
        coroutineScope {
            launch {
                websitePreviews.collectLatest { example ->
                    if (example) {
                        delay(1_500)
                        if (previews.websites == true) userUpdates.emit(setOf(exampleWebsite))
                    }
                }
            }
            emitAll(userUpdates)
        }
    }

    override suspend fun pending(kind: ScheduleKind): List<Delivery> {
        deliverDue()
        return outbox.values.filter { it.kind == kind }.sortedBy { it.at }
    }

    override suspend fun schedule(delivery: Delivery): ScheduleReceipt {
        deliverDue()
        if (!savedFeatures.canSchedule(delivery) || delivery.at <= now() || delivery.id != null && delivery.id !in outbox) throw ChatFailure(Problem.Server)
        (delivery.target as? DeliveryTarget.Message)?.chat?.let { checkPost(it) }
        val id = delivery.id ?: nextDeliveryId++
        outbox[id] = delivery.copy(id = id, failed = false)
        if (delivery.kind == ScheduleKind.Reminders) reminderChanged(id)
        return ScheduleReceipt(id)
    }

    override suspend fun changeDestination(original: Delivery, edited: Delivery) {
        if (!savedFeatures.canChangeDestination(original) || edited.kind != original.kind || edited.id != original.id ||
            outbox[original.id] != original) throw ChatFailure(Problem.Forbidden)
        schedule(edited)
    }

    override suspend fun unschedule(kind: ScheduleKind, id: Long) {
        deliverDue()
        if (outbox[id]?.kind != kind) throw ChatFailure(Problem.Server)
        outbox.remove(id)
        if (kind == ScheduleKind.Reminders) reminderChanged(id)
    }

    private fun reminderChanged(id: Long) {
        userUpdates.tryEmit(setOf(Change.Pending(ScheduleKind.Reminders), Change.Reminders(mapOf(id to outbox[id]?.reminderMark()))))
    }

    private suspend fun deliverDue() {
        for (delivery in outbox.values.filter { !it.failed && it.at <= now() }.sortedBy { it.at }) {
            try {
                when (val target = delivery.target) {
                    is DeliveryTarget.Message -> deliver(target.chat, delivery.content, unread = target.chat.isSelfDm(me))
                    is DeliveryTarget.Reminder -> deliver(Conversation.Direct.of(listOf(me), me),
                        "#${target.messageId} ${delivery.content}\n${versions[target.messageId]?.last()?.source.orEmpty()}", unread = true)
                }
                outbox.remove(delivery.id)
            } catch (_: ChatFailure) {
                outbox[requireNotNull(delivery.id)] = delivery.copy(failed = true)
            }
            if (delivery.kind == ScheduleKind.Reminders) reminderChanged(requireNotNull(delivery.id))
        }
    }

    override suspend fun renderPreview(text: String, destination: Conversation?): String {
        websitePreviews.emit(previews.websites == true && text == exampleWebsite.source)
        return renderAt(text, destination)
    }

    // Delivery also renders here. Keep it synchronous so a second refresh can't deliver the same due item twice.
    override suspend fun render(text: String) = renderAt(text, null)
    override suspend fun renderAt(text: String, destination: Conversation?): String {
        val channel = (destination as? Conversation.Thread)?.channel
        val tag = channel?.let { directory.channelInfo(it.id).codeTag }.orEmpty().ifEmpty { code.defaultTag }
        return localMarkdown(text, groups, EmojiCatalog(custom).names, shortcuts,
            emoticons = preferences[Preference.Emoticons] == Setting.Toggle(true), defaultCode = tag,
            imagePreviews = previews.images != false, channelLink = ::demoLink)
    }

    private fun demoLink(name: String, topic: String?): String? {
        val channel = directory.linked(name) ?: return null
        return if (topic == null) channel.fragment() else {
            val thread = Conversation.Thread(channel, topic)
            thread.fragment(me, history.lastOrNull { it.conversation.key == thread.key }?.id)
        }
    }

    private val uploadLimitMiB = 25
    override suspend fun upload(file: Upload): Attachment {
        val limit = uploadLimitMiB * 1024L * 1024
        if ((file.size ?: 0) > limit) throw ChatFailure(Problem.UploadSize)
        val size = withContext(Dispatchers.IO) {
            try { file.stream(limit) { _, _ -> ensureActive() } }
            catch (e: UploadException) { throw ChatFailure(e.problem) }
        }
        val id = nextFileId++
        val name = java.net.URLEncoder.encode(file.name, "UTF-8").replace("+", "%20").replace("*", "%2A")
        val attachment = Attachment(file.name, "/user_uploads/1/demo/$id/$name")
        uploads.add(OwnedFile(id, attachment, size, now(), emptyList()))
        documents[attachment.url] = file
        userUpdates.tryEmit(setOf(Change.Uploads))
        return attachment
    }
    override suspend fun files() = UploadSnapshot(uploads.map { file ->
        file.copy(uses = history.filter { row ->
            row.html.mayContainUpload() && row.body.uploads(uploadHost).any { it.url == file.attachment.url }
        }.map { it.id }.sortedDescending())
    }, uploads.sumOf { it.size })
    override suspend fun removeFile(id: Long) {
        uploads.find { it.id == id }?.let { documents.remove(it.attachment.url) }
        if (uploads.removeAll { it.id == id }) userUpdates.tryEmit(setOf(Change.Uploads))
    }

    override val pendingThumbnailFormat = MutableStateFlow("840x560.webp").asStateFlow()
    override suspend fun thumbnailReady(thumbnail: Thumbnail) = documents.containsKey(thumbnail.file.url)
    override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) = download(thumbnail.file.url, output) { _, _ -> }

    override suspend fun linkedMedia(media: LinkedMedia): ByteArray = withContext(Dispatchers.IO) {
        val name = when (media.href) {
            "https://media.example.org/spacing.png" -> "inter.png"
            "https://video.example.org/watch/1" -> "mono.png"
            else -> throw ChatFailure(Problem.Forbidden)
        }
        requireNotNull(javaClass.getResourceAsStream("/demo/$name")).use { it.readBytes() }
    }

    override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
        val upload = uploadPath(path) ?: throw ChatFailure(Problem.Server)
        val file = documents[upload.url] ?: throw ChatFailure(Problem.Server)
        copyDocument(file, output, progress)
    }

    private suspend fun copyDocument(file: Upload, output: OutputStream, progress: (Long, Long?) -> Unit) {
        withContext(Dispatchers.IO) {
            file.open().use { input ->
                val buffer = ByteArray(64 * 1024)
                var bytes = 0L
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    bytes += count
                    progress(bytes, file.size)
                }
            }
        }
    }

    private var topicSettings = TopicSettings()
    override suspend fun summarize(thread: Conversation.Thread): MessageBody {
        if (preferences[Preference.HideAI] != Setting.Toggle(false) ||
            !GroupDirectory(groups.associateBy { it.id }, emptyList()).allows(grant(OrganizationRule.Summarize), me.id))
            throw ChatFailure(Problem.Forbidden)
        val messages = history.filter { it.conversation.key == thread.key }
        if (messages.isEmpty()) throw ChatFailure(Problem.Server)
        if (thread.channel.id == 20L && thread.topic == "Inbox layout") return sampleSummary
        val participants = messages.distinctBy { it.sender.id }.size
        return MessageBody("<p><strong>Demo activity</strong></p><ul><li>Messages: ${messages.size}</li><li>Participants: $participants</li></ul>")
    }
    private val policies get() = topicSettings.policies
    override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) {
        val changes = listOf(thread.setting(value, now()))
        topicSettings = topicSettings.apply(changes)
        userUpdates.tryEmit(setOf(Change.Visibility(changes)))
    }

    /** Real accounts receive these decisions from Zulip in user_topic events. */
    private suspend fun participate(message: Message, sent: Boolean) {
        val chat = message.conversation as? Conversation.Thread ?: return
        val subscribed = directory.subscribed(chat.channel.id)
        if (!sent && !subscribed) return
        val current = policies[chat.key] ?: TopicVisibility.Default
        if (current == TopicVisibility.Followed) return
        fun matches(key: Preference) = when (preferences[key]) {
            Setting.Policy.Participate -> true
            Setting.Policy.Send -> sent
            Setting.Policy.Start -> sent && current == TopicVisibility.Default &&
                history.none { it.id != message.id && it.conversation.key == chat.key }
            else -> false
        }
        val next = when {
            matches(Preference.AutoFollow) -> TopicVisibility.Followed
            subscribed && directory.options(chat.channel.id).muted && matches(Preference.AutoUnmute) -> TopicVisibility.Unmuted
            else -> current
        }
        val followMention = sent && next != TopicVisibility.Followed && next != TopicVisibility.Muted &&
            preferences[Preference.FollowMentions] == Setting.Toggle(true) && message.body.blocks.mentions(me.id)
        if (followMention) visibility(chat, TopicVisibility.Followed)
        else if (next != current) visibility(chat, next)
    }

    override suspend fun channelEmail(id: Long, senderId: Long?): ChannelEmailAddress {
        val grant = channelInfo(id).post ?: throw ChatFailure(Problem.Forbidden)
        if (accounts[me.id]?.active != true || !GroupDirectory(groups.associateBy { it.id }, emptyList()).allows(grant, me.id))
            throw ChatFailure(Problem.Forbidden)
        return directory.channelEmail(id, senderId)
    }

    override suspend fun archive(id: Long, archived: Boolean) {
        directory.archive(id, archived)
        val before = notices
        if (archived && before != null && id in before.destinations.values) {
            notices = before.copy(destinations = before.destinations.mapValues { it.value?.takeUnless { value -> value == id } })
            userUpdates.emit(setOf(Change.AutomatedNoticesChanged, channelCreation()))
        }
        if (archived && moderation?.channelId == id) {
            moderation = Moderation(null)
            userUpdates.emit(setOf(reporting()))
        }
    }

    override suspend fun createChannel(input: NewChannel): Channel {
        if (input.access == ChannelAccess.Web && organizationRules.webAccess?.enabled != true) throw ChatFailure(Problem.Forbidden)
        return directory.createChannel(input)
    }

    override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
        if (!original.webPublic && updated.webPublic && organizationRules.webAccess?.enabled != true) throw ChatFailure(Problem.Forbidden)
        if (original.channel.id == moderation?.channelId && (!updated.channel.private || updated.webPublic))
            throw ChatFailure(Problem.Forbidden)
        if (updated.topics == TopicPolicy.GeneralOnly && topics(original.channel).any { it.name.isNotEmpty() })
            throw ChatFailure(Problem.Forbidden)
        directory.editChannel(original, updated)
        history = history.map { message ->
            val chat = message.conversation as? Conversation.Thread
            if (chat?.channel?.id == original.channel.id) message.copy(conversation = chat.copy(channel = updated.channel)) else message
        }
    }

    private suspend fun checkTarget(thread: Conversation.Thread) {
        directory.checkActive(thread.channel.id)
        if (topicRules.issue(thread.topic, channelInfo(thread.channel.id).topics) != null) throw ChatFailure(Problem.Forbidden)
    }

    private suspend fun checkPost(thread: Conversation) {
        if (thread is Conversation.Direct) {
            if (thread.people.none { accounts[it.id]?.active == true }) throw ChatFailure(Problem.Forbidden)
            if (thread.people.all { it.id == me.id || accounts[it.id]?.bot == true }) return
            val issue = directRules().issue(me.id, thread, GroupDirectory(groups.associateBy { it.id }, emptyList()))
            if (issue == null || issue == PostingIssue.DirectStart && history.any { it.conversation.key == thread.key }) return
            throw ChatFailure(Problem.Forbidden)
        }
        require(thread is Conversation.Thread)
        checkTarget(thread)
        val info = channelInfo(thread.channel.id)
        val directory = GroupDirectory(groups.associateBy { it.id }, emptyList())
        if (info.post?.let { directory.allows(it, me.id) } == false ||
            info.createTopic?.let { directory.allows(it, me.id) } == false && history.none { it.conversation.key == thread.key })
            throw ChatFailure(Problem.Forbidden)
    }

    override suspend fun move(move: Move) {
        directory.checkActive(move.from.channel.id)
        checkTarget(move.to)
        val anchor = history.singleOrNull { it.id == move.messageId && it.conversation.key == move.from.key }
            ?: throw ChatFailure(Problem.Server)
        val options = moveOptions(move, messageRules().policy, anchor.timestamp, confirming = true)
        if (options.issue(move, now()) != null) throw ChatFailure(Problem.Forbidden)
        val moved = mutableSetOf<Long>()
        history = history.map { message ->
            val selected = message.conversation.key == move.from.key && when (move.range) {
                MoveRange.One -> message.id == move.messageId
                MoveRange.FromHere -> message.id >= move.messageId
                MoveRange.EntireTopic -> true
            }
            if (!selected) message else {
                moved.add(message.id)
                val edits = versions.getValue(message.id)
                val crossed = move.from.channel.id != move.to.channel.id
                edits.add(Revision(me.id, now(), move.to.topic, edits.last().source,
                    move.from.channel.id.takeIf { crossed }, move.to.channel.id.takeIf { crossed }))
                message.copy(conversation = move.to, moved = message.moved || crossed || move.from.toggleResolved().topic != move.to.topic)
            }
        }
        val topic = move.to.topic
        val urls = shortcuts.links(topic).mapNotNull { TopicUrl.parse(topic, topic.substring(it.start, it.end), it.url) }.distinctBy { it.url }
        val relocation = MessageMoveUpdate(moved, move.from.channel.id, move.from.topic, move.to.channel.id, topic, urls)
        userUpdates.emit(buildSet {
            add(Change.History)
            add(Change.MessageUpdates(listOf(MessageUpdate.Edit(anchor.id, MessageFlags(anchor), move = relocation))))
            add(Change.MessageLinks(listOf(LinkUpdate(moved.toList(), move.to.channel.id, topic))))
            if (move.range != MoveRange.One && move.from.key != move.to.key)
                add(Change.TopicMoves(listOf(TopicMove(move.from.key, move.to.channel.id, topic, anchor.id, move.range))))
        })
    }

    override suspend fun deleteTopic(thread: Conversation.Thread) {
        directory.checkActive(thread.channel.id)
        val linked = history.any { it.conversation.key == thread.key && it.html.mayContainUpload() }
        val deleted = mutableSetOf<Long>()
        history = history.filterNot {
            val match = it.conversation.key == thread.key
            if (match) {
                versions.remove(it.id)
                deleted.add(it.id)
            }
            match
        }
        if (deleted.isNotEmpty()) userUpdates.emit(setOf(Change.History, Change.MessageUpdates(listOf(MessageUpdate.Delete(deleted))),
            Change.MessageLinks(listOf(LinkUpdate(deleted.toList(), deleted = true)))))
        if (linked) userUpdates.tryEmit(setOf(Change.Uploads))
    }
    override suspend fun people() = people
    override suspend fun mentionPeople(): MentionPeople {
        val people = people
        val searchable = fields.filter { it.searchable }.map { it.id }.toSet()
        return MentionPeople(people, people.associate { person ->
            val profile = profile(person.id)
            val aliases = profile.fields.filter { it.id in searchable && !it.empty }.map { it.value }
            person.id to (listOfNotNull(profile.email) + aliases)
        })
    }
    override suspend fun topics(channel: Channel) = history.asReversed().mapNotNull { message ->
        val thread = message.conversation as? Conversation.Thread ?: return@mapNotNull null
        if (thread.channel.id == channel.id) Topic(thread.topic, message.id) else null
    }.distinctBy { it.name.lowercase() }

    private fun matcher(feed: Feed): (Message) -> Boolean = when (feed) {
        Feed.Recent -> { _ -> true }
        Feed.Directs -> { row -> row.conversation is Conversation.Direct }
        is Feed.ChannelHistory -> { row -> (row.conversation as? Conversation.Thread)?.channel?.id == feed.channel.id }
        is Feed.Chat -> { row -> row.conversation.key == feed.conversation.key }
        is Feed.Results -> searchMatcher(feed.query)
    }

    private fun searchMatcher(search: Search): (Message) -> Boolean {
        if (search.issue(level) != null) throw ChatFailure(Problem.Server)
        var terms = search.terms
        if (search.followsMessage) {
            val id = terms.singleOrNull { it.operator == "with" }?.operand?.toLongOrNull() ?: throw ChatFailure(Problem.Server)
            val chat = history.find { it.id == id }?.conversation
            terms = terms.filterNot { it.operator == "with" }
            if (chat != null) {
                val filters = terms.filterNot { it.operator in setOf("channel", "topic", "dm") }
                return { row -> row.conversation.key == chat.key && filters.all { matches(row, it) != it.negated } }
            }
            // An inaccessible original only falls back to a complete conversation narrow.
            val scope = terms.filterNot { it.negated }.map { it.operator }
            if ("dm" !in scope && !("channel" in scope && "topic" in scope)) throw ChatFailure(Problem.Server)
        }
        return { row -> terms.all { matches(row, it) != it.negated } }
    }

    override suspend fun unstar(scope: StarScope) {
        val matches = matcher(scope.feed)
        history = history.map { if (matches(it)) it.copy(starred = false) else it }
    }

    override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
        var skipped = false
        val matches = matcher(feed)
        history = history.map { message ->
            if (start != null && message.id < start || !matches(message)) message
            else if (!read && !message.canMarkUnread()) message.also { skipped = true }
            else message.copy(unread = !read)
        }
        if (skipped) throw ChatFailure(Problem.Unsubscribed)
    }

    private fun Message.canMarkUnread() = (conversation as? Conversation.Thread)?.let { directory.subscribed(it.channel.id) } ?: true

    override val supportsMessageIds = true
    override suspend fun messagesById(ids: Set<Long>) = history.filter { it.id in ids }

    override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>): Map<Long, SearchMatch> {
        val matches = matcher(feed)
        val phrase = feed.query.terms.firstOrNull { it.operator == "search" }?.operand?.trim('"')
        return history.filter { it.id in ids && matches(it) }.associate { row ->
            row.id to (phrase?.let { SearchMatch.literal(row.html, row.topic, it) } ?: SearchMatch(null, null))
        }
    }

    override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
        deliverDue()
        val phrase = (feed as? Feed.Results)?.query?.terms?.firstOrNull { it.operator == "search" }?.operand?.trim('"')
        val matches = history.filter(matcher(feed))
        val anchor = when (position) {
            Position.FirstUnread -> matches.firstOrNull {
                it.unread && policies[it.conversation.key] != TopicVisibility.Muted
            }?.id
            is Position.Date -> matches.firstOrNull { it.timestamp >= position.at }?.id
            is Position.Around -> position.id
            else -> null
        }
        val page = when (position) {
            Position.Latest -> matches.takeLast(limit)
            Position.Oldest -> matches.take(limit)
            is Position.Before -> matches.filter { it.id < position.id }.takeLast(limit)
            is Position.After -> matches.filter { it.id > position.id }.take(limit)
            Position.FirstUnread, is Position.Date, is Position.Around -> if (anchor == null) matches.takeLast(limit / 2)
                else matches.filter { it.id < anchor }.takeLast(limit / 2) + matches.filter { it.id >= anchor }.take(limit / 2 + 1)
        }
        val urls = mutableMapOf<String, List<TopicUrl>>()
        val rows = page.map { message ->
            val topic = message.topic
            val links = urls.getOrPut(topic) {
                shortcuts.links(topic).mapNotNull { TopicUrl.parse(topic, topic.substring(it.start, it.end), it.url) }.distinctBy { it.url }
            }
            if (links.isEmpty() && phrase == null) message else message.copy(topicUrls = links,
                match = phrase?.let { SearchMatch.literal(message.html, topic, it) })
        }
        return Page(rows, page.firstOrNull() == matches.firstOrNull(), page.lastOrNull() == matches.lastOrNull(), anchor)
    }

    private fun personId(value: String): Long? = when (value) {
        "me" -> me.id
        else -> value.toLongOrNull() ?: accounts.values.singleOrNull { person ->
            person.name.equals(value, true) || (if (person.bot) person.email else addresses[person.id]).equals(value, true)
        }?.id
    }

    private fun List<Block>.mentions(id: Long): Boolean = any { block ->
        fun Run.direct() = mention == id && text.startsWith('@')
        when (block) {
            is Block.Paragraph -> block.spans.any { it.direct() }
            is Block.Item -> block.body.mentions(id)
            is Block.Table -> block.rows.any { cells -> cells.any { cell -> cell.spans.any { it.direct() } } }
            else -> false // Quotes and silent mentions do not notify.
        }
    }

    private fun matches(message: Message, term: Term): Boolean {
        val value = term.operand
        val chat = message.conversation
        return when (term.operator) {
            "id" -> message.id == value.toLongOrNull()
            "search" -> message.preview.contains(value.trim('"'), true) || message.topic.contains(value.trim('"'), true)
            "channel" -> chat is Conversation.Thread && (chat.channel.name.equals(value, true) || chat.channel.id.toString() == value)
            "channels" -> chat is Conversation.Thread && directory.matches(chat.channel.id, value)
            "in" -> value == "all" || (value == "home" && !matches(message, Term("is", "muted")))
            "topic" -> chat is Conversation.Thread && chat.topic.equals(value, true)
            "sender" -> message.sender.id == personId(value)
            "mentions" -> personId(value)?.let { it == me.id && message.mentioned || message.body.blocks.mentions(it) } == true
            "dm" -> chat is Conversation.Direct && (value.split(',').map { personId(it.trim()) ?: return false }.toSet() + me.id ==
                chat.people.map { it.id }.toSet() + me.id)
            "dm-including" -> chat is Conversation.Direct && personId(value)?.let { id -> id == me.id || chat.people.any { it.id == id } } == true
            "is" -> when (value) {
                "starred" -> message.starred
                "unread" -> message.unread
                "mentioned" -> message.mentioned
                "alerted" -> message.alerted
                "dm" -> chat is Conversation.Direct
                "resolved" -> message.topic.startsWith("✔ ")
                "followed" -> policies[chat.key] == TopicVisibility.Followed
                "muted" -> chat is Conversation.Thread && when (policies[chat.key]) {
                    TopicVisibility.Muted -> true
                    TopicVisibility.Unmuted, TopicVisibility.Followed -> false
                    else -> directory.options(chat.channel.id).muted
                }
                else -> false
            }
            "has" -> when (value) {
                "reaction" -> message.reactions.isNotEmpty()
                "attachment" -> message.html.mayContainUpload() && message.body.uploads(uploadHost).any()
                "image" -> message.body.images(uploadHost).isNotEmpty()
                "link" -> message.html.contains("https://") || message.html.mayContainUpload()
                else -> false
            }
            else -> false
        }
    }

    override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID) = deliver(to, text, unread = false)

    override val echoQueue get() = if (userUpdates.subscriptionCount.value > 0) "demo" else null
    override suspend fun send(to: Conversation, text: String, attempt: SendAttempt) =
        deliver(to, text, unread = false, echo = attempt.id.toString().takeIf { attempt.queue != null && attempt.queue == echoQueue })

    private suspend fun deliver(to: Conversation, text: String, unread: Boolean, echo: String? = null): Long {
        if (text.messageLength() !in 1..savedFeatures.messageLimit) throw ChatFailure(Problem.Rejected)
        checkPost(to)
        val id = nextId++
        val message = Message(id, me, to, now(), renderAt(text, to), unread, widget = widgetCommand(text), action = text.isActionMessage(),
            avatar = avatarPath)
        history = history + message
        if (to is Conversation.Thread) directory.posted(to.channel)
        versions[id] = mutableListOf(Revision(me.id, message.timestamp, message.topic, text))
        if (message.html.mayContainUpload()) userUpdates.tryEmit(setOf(Change.Uploads))
        participate(message, sent = true)
        if (echo != null) userUpdates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(message, echo)))))
        return id
    }

    override suspend fun markRead(ids: List<Long>) {
        history = history.map { if (it.id in ids) it.copy(unread = false) else it }
    }

    override suspend fun source(id: Long) = requireNotNull(versions.getValue(id).last().source)
    override suspend fun revisions(id: Long): List<Revision> {
        val message = history.singleOrNull { it.id == id } ?: throw ChatFailure(Problem.Server)
        if (!messageRules().policy.canInspect(message, me.id, Detail.History)) throw ChatFailure(Problem.Forbidden)
        return versions.getValue(id).toList().visibleHistory(messageSettings.history)
    }
    override suspend fun readers(id: Long): Set<Long> {
        if (!organizationPrivacy.getValue(OrganizationPrivacy.ReceiptAccess)) throw ChatFailure(Problem.Forbidden)
        val message = history.singleOrNull { it.id == id } ?: throw ChatFailure(Problem.Server)
        val recipients = when (val chat = message.conversation) {
            is Conversation.Direct -> chat.people + me
            is Conversation.Thread -> subscribers(chat.channel.id)
        }
        return recipients.mapTo(mutableSetOf()) { it.id }.apply {
            remove(message.sender.id)
            if (message.unread || privacy[Privacy.ReadReceipts] != true) remove(me.id)
        }
    }

    override suspend fun change(id: Long, change: MessageChange) {
        val message = history.single { it.id == id }
        if (change is MessageChange.Edit || change == MessageChange.Delete) {
            (message.conversation as? Conversation.Thread)?.let { directory.checkActive(it.channel.id) }
        }
        val updated = when (change) {
            MessageChange.Unread -> if (message.canMarkUnread()) message.copy(unread = true) else throw ChatFailure(Problem.Unsubscribed)
            is MessageChange.Star -> message.copy(starred = change.enabled)
            is MessageChange.Collapse -> message.copy(collapsed = change.enabled)
            is MessageChange.HidePreviews -> message.copy(previewsHidden = change.enabled)
            is MessageChange.Interact -> {
                val widget = message.widget ?: throw ChatFailure(Problem.Server)
                val next = widget.apply(change.action, me.id, message.sender.id)
                if (next == widget) throw ChatFailure(Problem.Forbidden)
                message.copy(widget = next)
            }
            is MessageChange.React -> {
                val others = message.reactions.filterNot { it.userId == me.id && it.emoji.key == change.emoji.key }
                message.copy(reactions = if (change.add) others + Reaction(change.emoji, me.id) else others)
            }
            is MessageChange.Edit -> {
                val content = change.replacement.ifEmpty { "(deleted)" }
                if (content.messageLength() !in 1..savedFeatures.messageLimit) throw ChatFailure(Problem.Rejected)
                if (!messageRules().policy.editable(message, me.id, now()) || source(id) != change.original) throw ChatFailure(Problem.Forbidden)
                versions.getValue(id).add(Revision(me.id, now(), message.topic, content))
                message.copy(html = renderAt(content, message.conversation), edited = true, action = content.isActionMessage())
            }
            MessageChange.Delete -> {
                val rules = messageRules().policy
                if (!rules.deletable(message, deleteAccess(message, rules, now), now())) throw ChatFailure(Problem.Forbidden)
                versions.remove(id)
                null
            }
        }
        history = history.mapNotNull { if (it.id == id) updated else it }
        if (change is MessageChange.Edit || change == MessageChange.Delete) {
            val event = if (updated == null) MessageUpdate.Delete(setOf(id))
                else MessageUpdate.Edit(id, MessageFlags(updated), updated.html, updated.action)
            val link = LinkUpdate(listOf(id), edited = id, deleted = updated == null)
            userUpdates.emit(setOf(Change.History, Change.MessageUpdates(listOf(event)), Change.MessageLinks(listOf(link))))
        }
        if (message.html != updated?.html && (message.html.mayContainUpload() || updated?.html.orEmpty().mayContainUpload()))
            userUpdates.tryEmit(setOf(Change.Uploads))
        if (change is MessageChange.Interact || change is MessageChange.React && change.add &&
            message.reactions.none { it.userId == me.id && it.emoji.key == change.emoji.key }) {
            participate(message, sent = false)
        }
    }
}
