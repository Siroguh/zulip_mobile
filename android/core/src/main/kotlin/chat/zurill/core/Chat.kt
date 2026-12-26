package chat.zurill.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

data class Person(val id: Long, val name: String)
data class Channel(val id: Long, val name: String, val private: Boolean = false)
data class Topic(val name: String, val lastMessageId: Long)

sealed interface Conversation {
    val key: String
    val title: String

    data class Thread(val channel: Channel, val topic: String) : Conversation {
        override val title get() = topic
        override val key = topicKey(channel.id, topic)
    }

    // Exclude the current user except for a conversation with oneself.
    class Direct private constructor(val people: List<Person>) : Conversation {
        override val title = people.joinToString { it.name }
        override val key = "dm:" + people.joinToString(",") { it.id.toString() }

        companion object {
            fun of(recipients: List<Person>, me: Person): Direct {
                require(recipients.isNotEmpty())
                val others = recipients.filterNot { it.id == me.id }.distinctBy { it.id }.sortedBy { it.id }
                return Direct(others.ifEmpty { listOf(me) })
            }
        }
    }
}

data class Message(
    val id: Long,
    val sender: Person,
    val conversation: Conversation,
    val timestamp: Long,
    val html: String,
    val unread: Boolean,
    val starred: Boolean = false,
    val reactions: List<Reaction> = emptyList(),
    val edited: Boolean = false,
    val mentioned: Boolean = false,
    val alerted: Boolean = false,
    val collapsed: Boolean = false,
    val previewsHidden: Boolean = false,
    val widget: MessageWidget? = null,
    val moved: Boolean = false,
    val match: SearchMatch? = null,
    val action: Boolean = false,
    val avatar: String? = null,
    val topicUrls: List<TopicUrl> = emptyList(),
    val wildcardMentioned: Boolean = false,
) {
    private var rendered = lazy { MessageBody(match?.content ?: html, previewsHidden, sender.takeIf { action }) }
    val body get() = rendered.value

    // Only metadata changes can share this lazy value. Ordinary copy() must parse afresh:
    // edits, search highlights, action authors and link visibility all affect the body.
    internal fun withMetadata(unread: Boolean = this.unread, starred: Boolean = this.starred,
                              collapsed: Boolean = this.collapsed, reactions: List<Reaction> = this.reactions): Message {
        if (unread == this.unread && starred == this.starred && collapsed == this.collapsed && reactions === this.reactions) return this
        return copy(unread = unread, starred = starred, collapsed = collapsed, reactions = reactions).also { it.rendered = rendered }
    }

    internal fun withChannelPrivacy(subscriptions: Map<Long, Subscription>): Message {
        val thread = conversation as? Conversation.Thread ?: return this
        val channel = thread.channel.withPrivacy(subscriptions)
        if (channel === thread.channel) return this
        return copy(conversation = thread.copy(channel = channel)).also { it.rendered = rendered }
    }
    val topicMatches by lazy { match?.topicRanges((conversation as? Conversation.Thread)?.topic.orEmpty()).orEmpty() }
    val preview get() = widget?.let { listOf(it.title).plus(it.items.map(WidgetItem::label)).joinToString(" ") } ?: body.preview
    // Filtering must never start or wait for an HTML parse on the UI thread.
    internal val cachedPreview: String? get() = when {
        widget != null -> preview
        rendered.isInitialized() -> body.cachedPreview
        else -> null
    }
}

/** Server history and its filtered subsets retain ascending, unique message IDs. */
fun List<Message>.messageById(id: Long): Message? = getOrNull(binarySearchBy(id) { it.id })

sealed interface Feed {
    data object Recent : Feed
    data object Directs : Feed
    data class Chat(val conversation: Conversation) : Feed
    data class Results(val query: Search) : Feed
    data class ChannelHistory(val channel: Channel) : Feed
}

sealed interface Position {
    data object Latest : Position
    data object Oldest : Position
    data object FirstUnread : Position
    data class Date(val at: Long) : Position
    data class Before(val id: Long) : Position
    data class Around(val id: Long) : Position
    data class After(val id: Long) : Position
}

data class Page(val messages: List<Message>, val oldest: Boolean, val newest: Boolean = true, val anchor: Long? = null,
                val historyLimited: Boolean = false)

/** A queue batch can include ordered changes for simple feeds. Other narrows reconcile via REST. */
sealed interface Change {
    data object Registered : Change
    data object Disconnected : Change
    data object AccessDenied : Change
    data object NewMessage : Change
    data class MessageUpdates(val items: List<MessageUpdate>) : Change
    /** A delivery receipt still counts when a mixed batch requires fresh history. */
    data class Delivered(val receipt: MessageUpdate.New) : Change
    /** Read events still settle pending actions when edits require full history reconciliation. */
    data class ReadFlags(val items: List<MessageUpdate.Flags>) : Change
    data class StarCount(val count: Int) : Change
    data class DirectHistory(val conversations: List<DirectEntry>) : Change
    data class Unreads(val rows: List<UnreadRow>, val incomplete: Boolean = false) : Change {
        internal val byConversation by lazy { rows.associateBy { it.chat.key } }
    }
    data object History : Change
    data class TopicMoves(val moves: List<TopicMove>) : Change
    data class MessageLinks(val updates: List<LinkUpdate>) : Change
    data class MessageRules(val policy: MessagePolicy) : Change
    data object Channels : Change
    data class ChannelCreation(val policy: ChannelCreationPolicy) : Change
    data class Retention(val policy: RetentionPolicy?) : Change
    data object Onboarding : Change
    data object UserDefaults : Change
    data object ExportConsents : Change
    data object Exports : Change
    data object Joining : Change
    data object SignInMethods : Change
    data object OrganizationPermissions : Change
    data class Guests(val level: Int, val settings: Map<GuestSetting, Boolean>) : Change
    data object OrganizationProfileChanged : Change
    data object IdentityRules : Change
    data object ProfileFields : Change
    data class ExternalAccounts(val patterns: Map<String, String>) : Change
    data object PushDevices : Change
    data class Linkifiers(val items: List<Linkifier>) : Change
    data class Playgrounds(val items: List<Playground>) : Change
    data class CodeDefault(val tag: String) : Change
    data object GifSettings : Change
    data object CallSettingsChanged : Change
    data object AutomatedNoticesChanged : Change
    data class Gifs(val source: GifSource?) : Change
    data class Previews(val images: Boolean = true, val size: PreviewSize = PreviewSize.Normal) : Change
    class UrlEmbed(val source: String, val html: String) : Change
    data class Topics(val rules: TopicRules) : Change
    data object DefaultChannels : Change
    data object Invitations : Change
    data object InvitePermissions : Change
    data class Subscriptions(val items: List<Subscription>) : Change
    data object People : Change
    data class AccountKinds(val items: Map<Long, AccountKind>) : Change
    data class BotService(val id: Long) : Change
    data class UserPolicy(val level: Int, val deleteMessages: GroupPermission? = null, val bots: BotPolicy = BotPolicy(),
                          val addSubscribers: GroupPermission? = null, val subscriptionMessageLimit: Int? = null) : Change
    data class DeliveryEmails(val updates: Map<Long, String?>, val otherPeopleChanges: Boolean = false) : Change
    data class AccountPolicy(val rules: AccountRules) : Change
    data object AccountChanged : Change
    data class OwnName(val name: String) : Change
    data object Groups : Change
    data class GroupSettings(val create: GroupPermission?, val manage: GroupPermission?,
        val rules: Map<GroupRule, PermissionOptions> = emptyMap(),
        val channelRules: Map<ChannelRule, PermissionOptions> = emptyMap(), val setDeletePolicy: GroupPermission? = null,
        val waitingDays: Int? = null) : Change
    data class Saved(val kind: CollectionKind) : Change
    data class Pending(val kind: ScheduleKind) : Change
    data object Uploads : Change
    /** A registration replaces all marks. In subsequent batches null removes a reminder by ID. */
    data class Reminders(val updates: Map<Long, ReminderMark?>) : Change
    data class Visibility(val topics: List<ConfiguredTopic>) : Change
    data class PrivacySettings(val settings: Map<Privacy, Boolean>, val timing: TypingTiming? = null) : Change
    data class Typing(val updates: Map<Typist, Boolean>) : Change
    data class Statuses(val items: Map<Long, UserStatus>) : Change
    data class PresenceStart(val config: PresenceConfig) : Change
    data class Online(val items: Map<Long, LastSeen>) : Change
    data class MutedUsers(val ids: Set<Long>) : Change
    data class Moderation(val types: Map<String, String>) : Change
    data class Alerts(val words: List<String>) : Change
    data class EmojiList(val items: Map<String, CustomEmoji>) : Change
    data class EmojiPolicy(val group: GroupPermission? = null, val legacy: LegacyEmojiPolicy? = null) : Change
    data class Views(val snapshot: List<NavigationView>? = null) : Change
    data class Folders(val snapshot: List<ChannelFolder>? = null, val limits: FolderLimits? = null) : Change
    data class Preferences(val values: Map<Preference, Setting>, val notifications: NotificationOptions? = null,
                           val featureLevel: Int = 0, val noteLimit: Int? = null,
                           val messageLimit: Int = LEGACY_MESSAGE_LIMIT, val emojiChoices: List<Setting.EmojiSet> = emptyList(),
                           val draftsCleared: Boolean = false) : Change
    data class AvatarSettings(val maxMiB: Int, val restricted: Boolean) : Change
    data class UploadLimit(val maxMiB: Int) : Change
    data class Calls(val options: CallOptions?) : Change
    data object CanHideLinkPreviews : Change
}

/** Capture the foreground queue once. Even a manual retry after reconnect must send identical fields. */
interface EchoClient {
    val echoQueue: String?
    suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long
}

interface ChatClient : MessageClient, ComposerClient, DownloadClient, LibraryClient, ScheduleClient, TopicClient, ChannelClient, AvailabilityClient, ProfileClient, GroupClient, ViewClient, FolderClient, EmojiClient, AccountClient, InvitationClient, LinkifierClient, ExportClient, PushClient {
    val me: Person
    val myKind: AccountKind? get() = null
    val organization: String
    val webOrigin: String get() = "https://$organization"
    suspend fun createCall(options: CallOptions, name: String, voice: Boolean): String
    suspend fun messageConversation(id: Long): Conversation
    suspend fun editSource(id: Long) = MessageInfo.Source(source(id), messageConversation(id).key)
    suspend fun topics(channel: Channel): List<Topic>
    suspend fun people(): List<Person>
    suspend fun mentionPeople() = MentionPeople(people())
    suspend fun peopleById(ids: Set<Long>) = people().filter { it.id in ids }
    suspend fun organizationUsers(): List<OrganizationUser>
    suspend fun organizationUsersById(ids: Set<Long>) = organizationUsers().filter { it.person.id in ids }
    suspend fun organizationDefaults(): OrganizationDefaults
    suspend fun permissionCatalog(): PermissionCatalog = throw ChatFailure(Problem.Forbidden)
    suspend fun planAccess(level: Int): PlanAccess? = null
    suspend fun usageHistory(chart: UsageChart): UsageHistory = throw ChatFailure(Problem.Forbidden)
    suspend fun deactivateOrganization(days: Int?): Unit = throw ChatFailure(Problem.Forbidden)
    suspend fun domains(): List<AllowedDomain>
    suspend fun changeJoining(change: JoinChange)
    suspend fun exportConsents(): List<ExportConsent>
    suspend fun setOrganizationRetention(value: MessageRetention)
    suspend fun setOrganizationLanguage(value: Setting.Language)
    suspend fun setGifRating(policy: GifPolicy, rating: GifRating, level: Int)
    suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy)
    suspend fun setPreviews(before: PreviewSettings, next: PreviewSettings, level: Int)
    suspend fun setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int)
    suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile)
    suspend fun setIdentityRule(rule: IdentityRule, enabled: Boolean, level: Int)
    suspend fun setDefaultAvatar(value: DefaultAvatar, level: Int)
    suspend fun setOrganizationImage(kind: OrganizationImage, png: ByteArray?)
    suspend fun moderationChannels(level: Int): List<Channel>
    suspend fun setModerationChannel(channel: Channel?, level: Int)
    suspend fun noticeChannels(level: Int): List<NoticeChannel>
    suspend fun setAnnouncement(kind: Announcement, next: NoticeChannel?, level: Int)
    suspend fun setChannelEvents(enabled: Boolean, level: Int)
    suspend fun setNotificationPolicy(before: NotificationPolicy, next: NotificationPolicy, level: Int)
    suspend fun setSignInMethods(enabled: Map<String, Boolean>)
    suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission)
    suspend fun setWaitingPeriod(days: Int)
    suspend fun setGuestSetting(setting: GuestSetting, enabled: Boolean)
    suspend fun webPublicChannels(): List<WebPublicChannel>
    suspend fun setWebAccess(enabled: Boolean)
    suspend fun customFields(): List<CustomField>
    suspend fun changeCustomFields(change: FieldChange, level: Int): Long?
    suspend fun changeCodeSettings(change: CodeChange): Long?
    suspend fun setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean)
    suspend fun setUserDefault(key: Preference, value: Setting)
    suspend fun resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean): Unit = throw ChatFailure(Problem.Forbidden)
    suspend fun setWelcome(changes: WelcomeSettings)
    suspend fun sendWelcomeTest(text: String): Long
    suspend fun welcomeTestBody(id: Long): MessageBody
    suspend fun subscriptionUsers(id: Long) = organizationUsers().filter { it.person.id == id || it.person.id == me.id }
    suspend fun updateUser(id: Long, change: UserMutation)
    suspend fun createUser(input: NewMember, password: String): Long?
    suspend fun botKey(id: Long, regenerate: Boolean): BotKey
    suspend fun createBot(input: NewBot): Long
    suspend fun webhook(id: Long): WebhookService
    suspend fun webhooks(ids: Set<Long>): Map<Long, WebhookService> = ids.associateWith { webhook(it) }
    suspend fun embeddedBot(id: Long): EmbeddedSnapshot? = throw ChatFailure(Problem.Forbidden)
    suspend fun updateEmbeddedBot(before: EmbeddedSnapshot, field: String, value: String): Unit = throw ChatFailure(Problem.Forbidden)
    suspend fun integrations(bot: OrganizationUser): IntegrationCatalog
    suspend fun integrationUrl(id: Long, form: IntegrationForm): String
    suspend fun messages(feed: Feed, position: Position = Position.Latest, limit: Int = 75): Page
    suspend fun directDeletionPage(chat: Conversation.Direct, position: Position, limit: Int): Page =
        messages(Feed.Chat(chat), position, limit)
    suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>): Map<Long, SearchMatch>? = null
    val supportsMessageIds: Boolean get() = false
    suspend fun messagesById(ids: Set<Long>): List<Message> = throw ChatFailure(Problem.Server)
    fun changes(): Flow<Set<Change>> = emptyFlow()
    suspend fun typing(target: TypingTarget, start: Boolean)
    suspend fun setPrivacy(setting: Privacy, value: Boolean)
    suspend fun setPreference(key: Preference, value: Setting)
    suspend fun muteUser(id: Long, mute: Boolean)
    suspend fun alertWords(): List<String>
    suspend fun changeAlertWord(word: String, add: Boolean): List<String>
    suspend fun send(to: Conversation, text: String, requestId: java.util.UUID = java.util.UUID.randomUUID()): Long
    suspend fun markRead(ids: List<Long>)
    suspend fun markRange(feed: Feed, read: Boolean, start: Long? = null)
    suspend fun unstar(scope: StarScope)
}

enum class Problem { Address, Credentials, BrowserLogin, NoBrowser, Forbidden, RateLimit, Network, Server, Storage, Send, Rejected, MissingChannel, BroadcastDenied, SendPending, Unsubscribed, LastOwner, LastUser, PartialDeactivation, QuoteUnavailable, DirectoryChanged, EditChanged, EditInterrupted, TopicDeletion, ChatDeletion, Unstar, UploadSize, UploadAccess, UploadLost }
class ChatFailure(val problem: Problem, val retryInMillis: Long? = null) : Exception(problem.name)
