package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Only ReceiptAccess applies to existing accounts. The other fields initialize new users. */
enum class OrganizationPrivacy(val level: Int, val default: Privacy? = null) {
    ReceiptAccess(137), ShareReceipts(105, Privacy.ReadReceipts), Presence(96, Privacy.Presence),
    DirectTyping(105, Privacy.DirectTyping), ChannelTyping(105, Privacy.ChannelTyping), ReceiveTyping(253, Privacy.ReceiveTyping),
}

enum class IdentityRule(val level: Int = 0) { Name, Email, Picture, UniqueNames(246) }
enum class IdentityPolicy { Off, On, ServerRequired }

enum class DefaultAvatar {
    Jdenticon, Gravatar;

    companion object { const val LEVEL = 456 }
}

data class SignInMethod(val enabled: Boolean, val available: Boolean, val reason: String? = null)

enum class GifRating(val key: String) { Disabled("disabled"), G("g"), PG("pg"), PG13("pg-13"), R("r") }

/** IDs are assigned by the organization’s server. Only offer its advertised choices. */
data class GifPolicy(val current: GifRating, val ids: Map<GifRating, Int>)

enum class PreviewSize(val percent: Int) { Normal(100), Large(150), Double(200) }

/** An absent value means this setting isn't available on this server. */
data class PreviewSettings(val images: Boolean?, val websites: Boolean?, val size: PreviewSize?) {
    fun allows(next: PreviewSettings): Boolean = when {
        images != next.images -> images != null && next == copy(images = !images)
        websites != next.websites -> websites != null && next == copy(websites = !websites)
        else -> size != null && next.size != null && size != next.size
    }
}

data class SignInMethods(val providers: Map<String, SignInMethod>) {
    val enabled get() = providers.filterValues { it.enabled }.keys

    // An enabled provider can be turned off even if the plan no longer allows enabling it.
    fun changes(selected: Set<String>): Map<String, Boolean>? {
        if (selected.isEmpty() || selected == enabled) return null
        for (name in selected) {
            val method = providers[name] ?: return null
            if (!method.enabled && !method.available) return null
        }
        return providers.mapValues { it.key in selected }
    }
}

enum class OrganizationImage { Icon, LightLogo, DarkLogo }

/** A null URL means the server default. Uploaded URLs include a revision. */
data class ImageSetting(val maxMiB: Int, val uploadedUrl: String? = null) {
    fun accepts(png: ByteArray?) = if (png == null) uploadedUrl != null else png.isNotEmpty() && png.size <= maxMiB * 1048576L
}

data class OrganizationDefaults(val retention: RetentionPolicy, val welcome: WelcomeSettings = WelcomeSettings(), val level: Int = 0,
                                val privacy: Map<OrganizationPrivacy, Boolean> = emptyMap(),
                                val newUsers: PreferenceState = PreferenceState(), val language: Setting.Language? = null,
                                val code: CodeSettings? = null, val fullContentAccess: Boolean = false, val joining: JoinPolicy? = null,
                                val signIn: SignInMethods? = null, val externalProviders: Map<String, ExternalProvider> = emptyMap(),
                                val permissions: OrganizationRules? = null, val gifs: GifPolicy? = null,
                                val previews: PreviewSettings? = null, val messages: MessageSettings? = null,
                                val profile: OrganizationProfile? = null, val identity: Map<IdentityRule, IdentityPolicy> = emptyMap(),
                                val calls: CallPolicy? = null, val defaultAvatar: DefaultAvatar? = null,
                                val moderation: Moderation? = null, val notices: AutomatedNotices? = null,
                                val notifications: NotificationPolicy? = null, val images: Map<OrganizationImage, ImageSetting> = emptyMap(),
                                val deletion: DeletionPolicy? = null, val resetLanguage: Setting.Language? = null)

data class OrganizationPanel(
    val policy: RetentionPolicy? = null, val owner: Boolean = false, val loading: Boolean = false,
    val saving: Boolean = false, val problem: Problem? = null, val failed: Problem? = null,
    val changed: Boolean = false, val welcome: WelcomeSettings? = null, val level: Int = 0,
    val privacy: Map<OrganizationPrivacy, Boolean> = emptyMap(),
    val newUsers: PreferenceState = PreferenceState(),
    val resetValues: Map<Preference, Setting> = emptyMap(),
    val language: Setting.Language? = null,
    val code: CodeSettings? = null,
    val gifs: GifPolicy? = null,
    val calls: CallPolicy? = null,
    val defaultAvatar: DefaultAvatar? = null,
    val moderation: Moderation? = null,
    val notices: AutomatedNotices? = null,
    val notifications: NotificationPolicy? = null,
    val previews: PreviewSettings? = null,
    val messages: MessageSettings? = null,
    val profile: OrganizationProfile? = null,
    val images: Map<OrganizationImage, ImageSetting> = emptyMap(),
    val identity: Map<IdentityRule, IdentityPolicy> = emptyMap(),
    val canReviewExports: Boolean = false,
    val canManageExports: Boolean = false,
    val canViewJoining: Boolean = false,
    val canManageFields: Boolean = false,
    val canViewPermissions: Boolean = false,
    val canViewUsage: Boolean = false,
    val deletion: DeletionPolicy? = null,
    val signIn: SignInMethods? = null,
    val signInSaved: Boolean = false,
    // Distinguish identical refreshes so a conflated UI collector gets the new review target.
    val revision: Long = 0,
    val initialSection: OrganizationLink = OrganizationLink.Settings,
) {
    val canChangeRetention get() = owner && policy?.customizable == true && problem == null
    val hasDefaults get() = newUsers.values.isNotEmpty() || defaultAvatar != null

    internal fun available(section: OrganizationLink) = when (section) {
        OrganizationLink.Settings -> true
        OrganizationLink.Profile -> profile != null
        OrganizationLink.Permissions -> canViewPermissions
        OrganizationLink.Linkifiers -> level >= 176
        OrganizationLink.Playgrounds -> code != null
        OrganizationLink.Fields -> canManageFields
        OrganizationLink.Defaults -> hasDefaults
        OrganizationLink.Authentication -> signIn != null
        OrganizationLink.Exports -> canManageExports
    }
}

class OrganizationSettings(private val client: ChatClient, private val scope: CoroutineScope, muted: () -> Set<Long> = { emptySet() },
                           now: () -> Long = { System.currentTimeMillis() / 1000 },
                           groupsChanged: () -> Unit = {},
                           private val updated: (RetentionPolicy) -> Unit) {
    private val mutable = MutableStateFlow<OrganizationPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var revision = 0L
    val onboarding = Onboarding(client, scope) { open() }
    val linkifiers = Linkifiers(client, scope)
    val consents = ExportConsents(client, scope)
    val exports = OrganizationExports(client, scope)
    val joining = Joining(client, scope)
    val fields = ProfileFieldSettings(client, scope)
    val permissions = OrganizationPermissions(client, scope, groupsChanged, muted)
    val usage = UsageStatistics(client, scope) { mutable.value?.let { it.canViewUsage && !it.loading && !it.saving } == true }
    val plans = PlanManagement(WorkspaceId(client.webOrigin, client.me.id), scope, client::planAccess)
    val deactivation = OrganizationDeactivation(client, scope, now) { open() }
    val reset = PreferenceReset(client, scope) { open() }

    fun openReset(panel: OrganizationPanel, key: Preference) {
        if (panel === mutable.value) reset.open(panel, key)
    }

    fun openDeactivation(panel: OrganizationPanel) {
        if (panel === mutable.value) deactivation.open(panel)
    }

    fun openUsage() = usage.open()

    fun openPermissions() {
        val panel = mutable.value ?: return
        if (panel.canViewPermissions && !panel.loading && !panel.saving) permissions.open()
    }

    fun openFields() {
        val panel = mutable.value ?: return
        if (panel.canManageFields && !panel.loading && !panel.saving) fields.open()
    }

    fun openJoining() {
        val panel = mutable.value ?: return
        if (panel.canViewJoining && !panel.loading && !panel.saving) joining.open()
    }

    fun openExports() {
        val panel = mutable.value ?: return
        if (panel.canManageExports && !panel.loading && !panel.saving) exports.open()
    }

    fun openConsents() {
        val panel = mutable.value ?: return
        if (panel.canReviewExports && !panel.loading && !panel.saving) consents.open()
    }

    fun openLinkifiers() {
        val panel = mutable.value ?: return
        if (!panel.saving && !panel.loading) linkifiers.open(panel.level)
    }

    fun editWelcome() {
        val panel = mutable.value ?: return
        if (!panel.saving && !panel.loading) panel.welcome?.let { onboarding.open(it) }
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Registered in changes || Change.AccountChanged in changes || Change.AccessDenied in changes ||
            Change.Disconnected in changes || Change.UserDefaults in changes || Change.SignInMethods in changes ||
            Change.OrganizationProfileChanged in changes || changes.any { it is Change.Playgrounds }) revision++
        val panel = mutable.value ?: return
        if (Change.AccountChanged in changes || Change.Registered in changes || Change.Disconnected in changes ||
            Change.AccessDenied in changes || Change.UserDefaults in changes || Change.People in changes) reset.invalidate()
        linkifiers.apply(changes)
        consents.apply(changes)
        exports.apply(changes)
        joining.apply(changes)
        fields.apply(changes)
        permissions.apply(changes)
        plans.apply(changes)
        if (changes.any { it == Change.AccountChanged || it == Change.Registered || it == Change.Disconnected || it == Change.AccessDenied }) usage.close()
        if (Change.AccountChanged in changes || Change.Registered in changes || Change.Disconnected in changes ||
            Change.AccessDenied in changes || Change.OrganizationProfileChanged in changes) deactivation.invalidate()
        if (Change.Registered !in changes && Change.AccountChanged !in changes && Change.Onboarding !in changes &&
            Change.UserDefaults !in changes && Change.SignInMethods !in changes && Change.GifSettings !in changes &&
            Change.OrganizationProfileChanged !in changes && Change.IdentityRules !in changes && Change.CallSettingsChanged !in changes &&
            Change.AutomatedNoticesChanged !in changes &&
            !((panel.moderation?.channels != null || panel.notices?.channels != null) && Change.Channels in changes) &&
            changes.none { it is Change.Retention || it is Change.MessageRules || it is Change.Playgrounds || it is Change.Previews || it is Change.Moderation }) return
        if (onboarding.state.value != null) {
            onboarding.refresh()
            return
        }
        if (panel.saving || panel.loading) stale = true else open()
    }

    fun open() {
        val panel = mutable.value ?: OrganizationPanel()
        if (panel.loading || panel.saving) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch { refresh(panel) }
    }

    /** Check the same fresh, role-filtered snapshot as the menu before opening a specific section. */
    internal suspend fun openLinked(section: OrganizationLink, checkReady: () -> Unit) {
        val before = revision
        val panel = snapshot(OrganizationPanel())
        currentCoroutineContext().ensureActive()
        if (before != revision || mutable.value != null || !panel.available(section)) throw ChatFailure(Problem.Forbidden)
        checkReady()
        mutable.value = panel.copy(revision = ++revision, initialSection = section)
        panel.policy?.let(updated)
        when (section) {
            OrganizationLink.Permissions -> openPermissions()
            OrganizationLink.Linkifiers -> openLinkifiers()
            OrganizationLink.Fields -> openFields()
            OrganizationLink.Exports -> openExports()
            else -> Unit // The remaining sections are local dialogs over this snapshot.
        }
    }

    private suspend fun snapshot(before: OrganizationPanel): OrganizationPanel {
        val defaults = client.organizationDefaults()
        val role = client.currentRole()
        val admin = role == UserRole.Owner || role == UserRole.Administrator
        val moderation = defaults.moderation?.takeIf { admin && defaults.level >= Moderation.LEVEL }?.let { setting ->
            if (before.moderation?.channels == null) setting else {
                val channels = client.moderationChannels(defaults.level)
                if (channels.any { !it.private || it.id <= 0 || it.name.isBlank() } || channels.distinctBy { it.id }.size != channels.size)
                    throw ChatFailure(Problem.Server)
                setting.copy(channels = channels.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }))
            }
        }
        val notices = defaults.notices?.takeIf { admin }?.supported(defaults.level)?.let { setting ->
            if (before.notices?.channels == null) setting else {
                val channels = if (setting.destinations.isEmpty()) emptyList() else client.noticeChannels(defaults.level)
                val ids = mutableSetOf<Long>()
                for ((channel, web) in channels) {
                    if (channel.id <= 0 || !ids.add(channel.id) || channel.name.isBlank() || web && channel.private)
                        throw ChatFailure(Problem.Server)
                }
                setting.copy(channels = channels.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.channel.name }))
            }
        }
        val welcome = defaults.welcome.takeIf { !it.empty && admin }
        val privacy = defaults.privacy.filterKeys { admin && defaults.level >= it.level }
        val newUsers = if (admin) defaults.newUsers.copy(featureLevel = defaults.level).newUserSettings() else PreferenceState()
        return OrganizationPanel(defaults.retention, role == UserRole.Owner, welcome = welcome, level = defaults.level,
            privacy = privacy, newUsers = newUsers, language = defaults.language.takeIf { admin },
            resetValues = if (admin) newUsers.resetValues(defaults.level, defaults.resetLanguage) else emptyMap(),
            code = defaults.code.takeIf { admin && defaults.level >= 196 }, canReviewExports = admin && defaults.level >= 295,
            canManageExports = admin, canViewJoining = admin && defaults.joining != null, canManageFields = admin,
            signIn = defaults.signIn.takeIf { admin }, canViewPermissions = admin && defaults.permissions != null,
            canViewUsage = admin || role == UserRole.Member || role == UserRole.Moderator,
            deletion = defaults.deletion?.takeIf { role == UserRole.Owner && defaults.level >= DeletionPolicy.LEVEL && it.valid },
            gifs = defaults.gifs.takeIf { admin && defaults.level >= 55 }, previews = defaults.previews.takeIf { admin },
            calls = defaults.calls?.takeIf { admin && defaults.level >= CallPolicy.LEVEL &&
                (defaults.level >= CallPolicy.CUSTOM_JITSI_LEVEL || !it.canCustomize && it.customJitsi == null) },
            defaultAvatar = defaults.defaultAvatar.takeIf { admin && defaults.level >= DefaultAvatar.LEVEL },
            moderation = moderation, notices = notices,
            images = if (admin) defaults.images else emptyMap(),
            notifications = defaults.notifications?.takeIf { admin }?.supported(defaults.level),
            messages = defaults.messages.takeIf { admin && defaults.level >= 162 },
            identity = defaults.identity.filterKeys { admin && defaults.level >= it.level },
            profile = defaults.profile?.takeIf { admin && it.valid }?.let { profile ->
                profile.copy(type = profile.type.takeIf { defaults.level >= OrganizationType.LEVEL },
                    directoryConsent = profile.directoryConsent.takeIf { defaults.level >= OrganizationProfile.DIRECTORY_LEVEL })
            })
    }

    private suspend fun refresh(before: OrganizationPanel, applied: ((OrganizationPanel) -> Boolean)? = null,
                                failure: Problem? = null, savingSignIn: Boolean = false) {
        do {
            stale = false
            val result = try {
                val latest = snapshot(before)
                val changed = before.policy != null && (before.policy != latest.policy || before.owner != latest.owner ||
                    before.privacy != latest.privacy || before.newUsers != latest.newUsers || before.language != latest.language ||
                    before.resetValues != latest.resetValues ||
                    before.code != latest.code || before.signIn != latest.signIn || before.gifs != latest.gifs ||
                    before.previews != latest.previews || before.messages != latest.messages || before.profile != latest.profile ||
                    before.identity != latest.identity || before.calls != latest.calls || before.defaultAvatar != latest.defaultAvatar || before.images != latest.images ||
                    before.notifications != latest.notifications || before.moderation?.channelId != latest.moderation?.channelId ||
                    before.notices?.destinations != latest.notices?.destinations || before.notices?.events != latest.notices?.events ||
                    !before.notices?.channels.isNullOrEmpty() && before.notices != latest.notices ||
                    !before.moderation?.channels.isNullOrEmpty() && before.moderation != latest.moderation)
                val confirmed = applied?.invoke(latest) == true
                // A realm event echoing the write may arrive after reconciliation.
                val saved = if (applied == null) before.signInSaved && !changed else savingSignIn && confirmed
                latest.copy(revision = ++revision, changed = changed && !confirmed, signInSaved = saved,
                    failed = if (applied == null || confirmed || changed) null else failure ?: Problem.Server)
            } catch (e: ChatFailure) {
                // Keep the public profile editor open during transient failures. A retry must
                // reload the profile and permissions before the next review.
                OrganizationPanel(problem = e.problem, profile = before.profile.takeIf { e.problem == Problem.Network })
            }
            currentCoroutineContext().ensureActive()
            if (!stale) {
                if (!result.canReviewExports) consents.close()
                if (!result.canManageExports) exports.close()
                if (!result.canViewJoining) joining.close()
                if (!result.canManageFields) fields.close()
                if (!result.canViewPermissions) permissions.dismiss()
                if (!result.canViewUsage) usage.close()
                mutable.value = result
                result.policy?.let(updated)
            }
        } while (stale)
    }

    fun changeRetention(reviewed: OrganizationPanel, next: MessageRetention) {
        if (!reviewed.canChangeRetention || next == MessageRetention.Inherit || next == reviewed.policy?.organization) return
        save(reviewed, allowed = { it.canChangeRetention && it.policy == reviewed.policy },
            applied = { it.policy?.organization == next }) { client.setOrganizationRetention(next) }
    }

    fun changeLanguage(reviewed: OrganizationPanel, value: Setting.Language) {
        if (reviewed.language == null || value == reviewed.language || value !in zulipLanguages) return
        save(reviewed, allowed = { it.language == reviewed.language }, applied = { it.language == value }) {
            client.setOrganizationLanguage(value)
        }
    }

    fun changeSignInMethods(reviewed: OrganizationPanel, selected: Set<String>) {
        if (!reviewed.owner) return
        val methods = reviewed.signIn ?: return
        val next = methods.changes(selected) ?: return
        save(reviewed, allowed = { it.owner && it.level == reviewed.level && it.signIn == methods },
            applied = { it.signIn?.providers?.mapValues { row -> row.value.enabled } == next }, savingSignIn = true) {
            client.setSignInMethods(next)
        }
    }

    suspend fun previewImage(kind: OrganizationImage, setting: ImageSetting): ByteArray {
        if (mutable.value?.images?.get(kind) != setting) throw ChatFailure(Problem.DirectoryChanged)
        val url = setting.uploadedUrl ?: throw ChatFailure(Problem.Server)
        val output = PreviewBuffer()
        client.downloadAvatar(url, output)
        if (mutable.value?.images?.get(kind) != setting) throw ChatFailure(Problem.DirectoryChanged)
        return output.toByteArray()
    }

    fun changeImage(reviewed: OrganizationPanel, kind: OrganizationImage, png: ByteArray?) {
        val before = reviewed.images[kind] ?: return
        if (!before.accepts(png)) return
        val bytes = png?.copyOf()
        // A different URL alone can't confirm our upload if another admin changed the same image.
        var accepted = false
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.images[kind] == before },
            applied = { latest -> latest.images[kind]?.let {
                if (bytes == null) it.uploadedUrl == null
                else accepted && it.uploadedUrl != null && it.uploadedUrl != before.uploadedUrl
            } == true }) {
            client.setOrganizationImage(kind, bytes)
            accepted = true
        }
    }

    fun changeDefaultAvatar(reviewed: OrganizationPanel, next: DefaultAvatar) {
        val before = reviewed.defaultAvatar ?: return
        if (before == next) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.defaultAvatar == before },
            applied = { it.defaultAvatar == next }) { client.setDefaultAvatar(next, reviewed.level) }
    }

    fun changeIdentity(reviewed: OrganizationPanel, rule: IdentityRule) {
        val next = when (reviewed.identity[rule]) {
            IdentityPolicy.On -> IdentityPolicy.Off
            IdentityPolicy.Off -> IdentityPolicy.On
            else -> return
        }
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.identity == reviewed.identity },
            applied = { it.identity[rule] == next }) {
            client.setIdentityRule(rule, next == IdentityPolicy.On, reviewed.level)
        }
    }

    fun changeProfile(reviewed: OrganizationPanel, next: OrganizationProfile) {
        val before = reviewed.profile ?: return
        if (!before.canChangeTo(next)) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.profile == before },
            applied = { it.profile == next }) { client.setOrganizationProfile(before, next) }
    }

    fun changeMessageSetting(reviewed: OrganizationPanel, change: MessageSetting) {
        val before = reviewed.messages ?: return
        val next = before.applying(change, reviewed.level) ?: return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.messages == before },
            applied = { it.messages == next }) { client.setMessageSetting(before, change, reviewed.level) }
    }

    fun changePreviews(reviewed: OrganizationPanel, next: PreviewSettings) {
        val before = reviewed.previews ?: return
        if (!before.allows(next) || before.size != next.size && reviewed.level < 469) return
        save(reviewed, allowed = { it.level == reviewed.level && it.previews == before }, applied = { it.previews == next }) {
            client.setPreviews(before, next, reviewed.level)
        }
    }

    fun openNotices() {
        val panel = mutable.value ?: return
        val policy = panel.notices ?: return
        if (panel.saving || panel.loading || policy.channels != null || panel.moderation?.channels != null) return
        mutable.value = panel.copy(notices = policy.copy(channels = emptyList()), failed = null)
        open()
    }

    fun closeNotices() {
        val panel = mutable.value ?: return
        if (panel.saving || panel.notices?.channels == null) return
        request?.cancel()
        mutable.value = panel.copy(notices = panel.notices.copy(channels = null), loading = false, failed = null)
        if (panel.loading) open()
    }

    fun changeAnnouncement(reviewed: OrganizationPanel, kind: Announcement, next: NoticeChannel?) {
        val before = reviewed.notices ?: return
        if (!before.accepts(kind, next)) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.notices == before },
            applied = { it.notices?.destinations?.containsKey(kind) == true && it.notices.destinations[kind] == next?.channel?.id }) {
            client.setAnnouncement(kind, next, reviewed.level)
        }
    }

    fun changeChannelEvents(reviewed: OrganizationPanel) {
        val before = reviewed.notices?.takeIf { it.channels != null } ?: return
        val next = !(before.events ?: return)
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.notices?.events == before.events },
            applied = { it.notices?.events == next }) { client.setChannelEvents(next, reviewed.level) }
    }

    fun openModeration() {
        val panel = mutable.value ?: return
        val policy = panel.moderation ?: return
        if (panel.saving || panel.loading || policy.channels != null || panel.notices?.channels != null) return
        mutable.value = panel.copy(moderation = policy.copy(channels = emptyList()), failed = null)
        open()
    }

    fun closeModeration() {
        val panel = mutable.value ?: return
        if (panel.saving || panel.moderation?.channels == null) return
        request?.cancel()
        mutable.value = panel.copy(moderation = panel.moderation.copy(channels = null), loading = false, failed = null)
        if (panel.loading) open()
    }

    fun changeModeration(reviewed: OrganizationPanel, next: Channel?) {
        val before = reviewed.moderation ?: return
        if (!before.accepts(next)) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.moderation == before },
            applied = { it.moderation != null && it.moderation.channelId == next?.id }) {
            client.setModerationChannel(next, reviewed.level)
        }
    }

    fun changeCalls(reviewed: OrganizationPanel, next: CallPolicy) {
        val before = reviewed.calls ?: return
        if (!before.allows(next)) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.calls == before },
            applied = { it.calls == next }) { client.setCallPolicy(before, next) }
    }

    fun changeGifRating(reviewed: OrganizationPanel, value: GifRating) {
        val before = reviewed.gifs ?: return
        if (value == before.current || value !in before.ids) return
        save(reviewed, allowed = { it.level == reviewed.level && it.gifs == before },
            applied = { it.gifs == before.copy(current = value) }) {
            client.setGifRating(before, value, reviewed.level)
        }
    }

    fun changeCode(reviewed: OrganizationPanel, change: CodeChange) {
        val previous = reviewed.code ?: return
        if (!previous.allows(change)) return
        var created: Long? = null
        save(reviewed, allowed = { it.code == previous }, applied = { it.code?.applied(change, previous, created) == true }) {
            created = client.changeCodeSettings(change)
        }
    }

    fun changeNotifications(reviewed: OrganizationPanel, next: NotificationPolicy) {
        val before = reviewed.notifications ?: return
        if (before.change(next) == null) return
        save(reviewed, allowed = { it.level == reviewed.level && it.owner == reviewed.owner && it.notifications == before },
            applied = { it.notifications == next }) {
            client.setNotificationPolicy(before, next, reviewed.level)
        }
    }

    fun changePrivacy(reviewed: OrganizationPanel, setting: OrganizationPrivacy) {
        val next = !(reviewed.privacy[setting] ?: return)
        save(reviewed, allowed = { it.privacy == reviewed.privacy }, applied = { it.privacy[setting] == next }) {
            client.setOrganizationPrivacy(setting, next)
        }
    }

    fun changeDefault(reviewed: OrganizationPanel, key: Preference, value: Setting) {
        if (!reviewed.newUsers.accepts(key, value)) return
        save(reviewed, allowed = {
            it.newUsers.values[key] == reviewed.newUsers.values[key] && it.newUsers.accepts(key, value)
        }, applied = { it.newUsers.values[key] == value }) { client.setUserDefault(key, value) }
    }

    private fun save(reviewed: OrganizationPanel, allowed: (OrganizationPanel) -> Boolean,
                     applied: (OrganizationPanel) -> Boolean, savingSignIn: Boolean = false, write: suspend () -> Unit) {
        if (reviewed !== mutable.value || reviewed.saving || reviewed.loading || reviewed.problem != null) return
        mutable.value = reviewed.copy(saving = true, failed = null)
        request = scope.launch {
            var attempted = false
            val failure = try {
                val current = snapshot(reviewed)
                ensureActive()
                if (!stale && allowed(current)) {
                    attempted = true
                    write()
                }
                null
            } catch (e: ChatFailure) { e.problem }
            ensureActive()
            refresh(reviewed, applied, failure, savingSignIn && attempted)
        }
    }

    fun close() {
        if (mutable.value?.saving == true || deactivation.state.value?.locked == true || reset.state.value?.stage == ResetStage.Saving) return
        reset.close(reloadChanged = false)
        deactivation.close()
        permissions.dismiss()
        usage.close()
        plans.stop()
        onboarding.close()
        linkifiers.close()
        consents.close()
        exports.close()
        joining.close()
        fields.close()
        request?.cancel()
        mutable.value = null
    }
}
