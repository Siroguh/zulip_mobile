package chat.zurill.core

import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Preference(val since: Int = 0) {
    Clock24, ProfileZone, SuggestZone(329), EmailVisibility, ReactionNames(125), Emoticons(80), EmojiSet(80), EnterSends(81),
    WebTheme(80), FullWidth(80), LeftUsers(80), InactiveChannels(80), UserList(141), WebFont(245), WebSpacing(245),
    AnimatedPreviews(275), HideAI(350), RightClickActions(526), DraftSync(87), Language(80), PrivateExport(293),
    HomeView, EscapeHome, GoToSent(268), ChannelView, TopicOrder, WebRead, ChannelFolders, InboxFolders, StarCount(80), ChannelCounts(210), HomeCount(398),
    DirectDesktop, DirectSound, DirectEmail, DirectPush, PushWhileOnline,
    ChannelDesktop, ChannelSound, ChannelEmail, ChannelPush, ChannelWildcard,
    FollowedDesktop(189), FollowedSound(189), FollowedEmail(189), FollowedPush(189), FollowedWildcard(189),
    AutoFollow(214), AutoUnmute(214), FollowMentions(235), ResolutionNotices(385),
    DesktopSound, DesktopPreview, DesktopBadge,
    EmailDelay, EmailSubject, EmailPreview, Digest, LoginEmails, Marketing,
}

sealed interface Setting {
    data class Toggle(val enabled: Boolean) : Setting
    data class TimeZone(val id: String) : Setting
    data class Language(val code: String) : Setting
    enum class Theme(val code: Int) : Setting { System(1), Dark(2), Light(3) }
    enum class UserList(val code: Int) : Setting { Compact(1), Status(2), Avatar(3) }
    enum class Playback(val key: String) : Setting { Always("always"), Hover("on_hover"), Never("never") }
    data class FontSize(val px: Int) : Setting {
        companion object { val choices = (12..20).map(::FontSize) }
    }
    data class LineSpacing(val percent: Int) : Setting {
        companion object { val choices = (122..158 step 9).map(::LineSpacing) }
    }
    enum class EmojiSet(val key: String) : Setting { Google("google"), Twitter("twitter"), Text("text") }
    // Audience order differs from Zulip's wire codes.
    enum class EmailAudience(val code: Int) : Setting {
        Nobody(4), Admins(3), Moderators(5), Members(2), Everyone(1),
    }
    enum class Home(val view: BuiltInView) : Setting {
        Recent(BuiltInView.Recent), Inbox(BuiltInView.Inbox), Combined(BuiltInView.Feed),
    }
    enum class ChannelView(val code: Int, val since: Int) : Setting {
        TopTopic(1, 269), Feed(2, 269), Topics(3, 383), TopUnread(4, 401),
    }
    enum class TopicOrder(val code: Int) : Setting { Recent(1), ResolvedLast(2) }
    enum class ChannelCounts(val code: Int) : Setting { All(1), Unmuted(2), None(3) }
    enum class Read(val code: Int) : Setting {
        Always(1), Conversations(2), Never(3);

        fun automatic(screen: Screen) = when (screen) {
            is Screen.Thread -> this != Never
            is Screen.Timeline -> this == Always
            else -> false
        }
    }
    data class Sound(val name: String) : Setting
    data class Delay(val seconds: Int) : Setting
    enum class Policy : Setting {
        Participate, Send, Start, Never, Always, ExceptFollowed, Automatic,
        AllUnread, DirectMentionsAndFollowed, DirectAndMentions, None,
    }
}

val Preference.policies: List<Setting.Policy> get() = when (this) {
    Preference.AutoFollow, Preference.AutoUnmute -> listOf(Setting.Policy.Participate, Setting.Policy.Send, Setting.Policy.Start, Setting.Policy.Never)
    Preference.InactiveChannels, Preference.EmailSubject -> listOf(Setting.Policy.Automatic, Setting.Policy.Always, Setting.Policy.Never)
    Preference.DesktopBadge -> listOf(Setting.Policy.AllUnread, Setting.Policy.DirectMentionsAndFollowed, Setting.Policy.DirectAndMentions, Setting.Policy.None)
    Preference.ResolutionNotices -> listOf(Setting.Policy.Always, Setting.Policy.ExceptFollowed, Setting.Policy.Never)
    else -> emptyList()
}

data class NotificationOptions(val sounds: List<String>, val push: Boolean, val digest: Boolean, val cloud: Boolean,
                               val emailContent: Boolean = true) {
    fun supports(key: Preference) = when (key) {
        Preference.DirectPush, Preference.PushWhileOnline, Preference.ChannelPush, Preference.FollowedPush -> push
        Preference.Digest -> digest
        Preference.EmailPreview -> emailContent
        Preference.Marketing -> cloud
        Preference.DesktopSound -> sounds.isNotEmpty()
        else -> true
    }
}

private val zoneIds by lazy { ZoneId.getAvailableZoneIds() }

data class ZoneSuggestion(val profile: ZoneId, val device: ZoneId)
class ZoneDismissalStorage(val initial: ZoneSuggestion?, val save: suspend (ZoneSuggestion) -> Unit)

data class PreferenceState(
    val values: Map<Preference, Setting> = emptyMap(),
    val notifications: NotificationOptions? = null,
    val featureLevel: Int = 0,
    val emojiChoices: List<Setting.EmojiSet> = emptyList(),
    val noteLimit: Int? = null,
    val messageLimit: Int = LEGACY_MESSAGE_LIMIT,
    val saving: Preference? = null,
    val failed: Preference? = null,
    val problem: Problem? = null,
    private val draftRevision: Long = 0,
    internal val liveSettings: Boolean = false,
    internal val dismissedZone: ZoneSuggestion? = null,
) {
    internal fun afterDraftReset() = copy(draftRevision = draftRevision + 1)
    fun enabled(key: Preference) = (values[key] as? Setting.Toggle)?.enabled
    val profileZone get() = (values[Preference.ProfileZone] as? Setting.TimeZone)?.id
    val suggestZone get() = toggle(Preference.SuggestZone)

    /** Zulip compares the two clocks now, including daylight saving, not the zone names. */
    fun differingZones(device: ZoneId, now: Instant): ZoneSuggestion? {
        if (!liveSettings || suggestZone != true || saving == Preference.SuggestZone || device.id !in zoneIds) return null
        val id = profileZone?.takeIf { it in zoneIds } ?: return null
        val profile = ZoneId.of(id)
        if (device.rules.getOffset(now) == profile.rules.getOffset(now)) return null
        return ZoneSuggestion(profile, device)
    }

    fun zonePrompt(device: ZoneId, now: Instant): ZoneSuggestion? {
        val suggestion = differingZones(device, now) ?: return null
        // A renamed IANA zone should not undo a dismissal.
        if (dismissedZone != null && dismissedZone.profile.rules == suggestion.profile.rules &&
            dismissedZone.device.rules == device.rules) return null
        return suggestion
    }

    val language get() = (values[Preference.Language] as? Setting.Language)?.takeIf { available(Preference.Language) }
    val emailAudience get() = (values[Preference.EmailVisibility] as? Setting.EmailAudience)?.takeIf { featureLevel >= 163 }
    val home get() = values[Preference.HomeView] as? Setting.Home
    val channelView get() = values[Preference.ChannelView] as? Setting.ChannelView
    val topicOrder get() = (values[Preference.TopicOrder] as? Setting.TopicOrder)?.takeIf { featureLevel >= 525 }
    val channelChoices get() = Setting.ChannelView.entries.filter { it.since <= featureLevel }
    private fun toggle(key: Preference) = enabled(key)?.takeIf { available(key) }
    val reactionNames get() = toggle(Preference.ReactionNames)
    val emoticons get() = toggle(Preference.Emoticons)
    val showStarCount get() = toggle(Preference.StarCount)
    val channelCounts get() = (values[Preference.ChannelCounts] as? Setting.ChannelCounts)?.takeIf { available(Preference.ChannelCounts) }
    val showHomeCount get() = toggle(Preference.HomeCount)
    val enterSends get() = toggle(Preference.EnterSends)
    val goToSent get() = toggle(Preference.GoToSent)
    val emojiSet get() = values[Preference.EmojiSet] as? Setting.EmojiSet
    val canChooseEmoji get() = available(Preference.EmojiSet) && emojiSet in emojiChoices && emojiChoices.size > 1
    val emojiSettings get() = reactionNames != null || emoticons != null || canChooseEmoji
    val draftSync get() = toggle(Preference.DraftSync)
    val privateExport get() = toggle(Preference.PrivateExport)
    val syncComposer get() = draftSync == true && saving != Preference.DraftSync && failed != Preference.DraftSync
    val savedFeatures get() = SavedFeatures(featureLevel, noteLimit, messageLimit, serverDrafts = draftSync != false, syncComposer = syncComposer)
    fun available(key: Preference) = key in values && featureLevel >= key.since && notifications?.supports(key) != false

    fun accepts(key: Preference, value: Setting): Boolean {
        val before = values[key] ?: return false
        if (saving != null || !available(key) || before == value || before::class != value::class) return false
        return when (value) {
            is Setting.Toggle -> true
            is Setting.Theme -> key == Preference.WebTheme
            is Setting.UserList -> key == Preference.UserList
            is Setting.Playback -> key == Preference.AnimatedPreviews
            is Setting.FontSize -> key == Preference.WebFont && value in Setting.FontSize.choices
            is Setting.LineSpacing -> key == Preference.WebSpacing && value in Setting.LineSpacing.choices
            is Setting.EmojiSet -> key == Preference.EmojiSet && canChooseEmoji && value in emojiChoices
            is Setting.EmailAudience -> key == Preference.EmailVisibility && emailAudience != null
            is Setting.Home -> key == Preference.HomeView
            is Setting.ChannelView -> key == Preference.ChannelView && value in channelChoices
            is Setting.TopicOrder -> key == Preference.TopicOrder && topicOrder != null
            is Setting.ChannelCounts -> key == Preference.ChannelCounts
            is Setting.Read -> key == Preference.WebRead
            is Setting.TimeZone -> key == Preference.ProfileZone && value.id in zoneIds
            is Setting.Language -> key == Preference.Language && value in zulipLanguages
            is Setting.Policy -> value in key.policies
            is Setting.Delay -> value.seconds in 1..604800
            is Setting.Sound -> value.name in notifications?.sounds.orEmpty()
        }
    }
}

/** Use only settings actually returned by the organization. Live events supersede pending writes. */
class Preferences(private val client: ChatClient, private val scope: CoroutineScope,
                  private val zoneStorage: ZoneDismissalStorage? = null, private val draftsDisabled: () -> Unit = {}) {
    private val mutable = MutableStateFlow(PreferenceState(dismissedZone = zoneStorage?.initial))
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var received = false

    internal fun apply(change: Change.Preferences, replace: Boolean) {
        if (replace || current.saving in change.values) received = true
        val next = current.copy(values = if (replace) change.values else current.values + change.values,
            liveSettings = replace || current.liveSettings,
            emojiChoices = if (replace) change.emojiChoices else current.emojiChoices,
            featureLevel = if (replace) change.featureLevel else current.featureLevel,
            noteLimit = if (replace) change.noteLimit else current.noteLimit,
            messageLimit = if (replace) change.messageLimit else current.messageLimit,
            notifications = change.notifications ?: current.notifications.takeUnless { replace })
        // Off followed by on in a single poll still destroys all previously reviewed server copies.
        current = if (change.draftsCleared) next.afterDraftReset() else next
        if (change.draftsCleared || current.draftSync == false) draftsDisabled()
    }

    internal fun disconnect() {
        if (current.liveSettings) current = current.copy(liveSettings = false)
    }

    fun dismissZone(reviewed: ZoneSuggestion, device: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()) {
        if (current.zonePrompt(device, now) != reviewed) return
        current = current.copy(dismissedZone = reviewed)
        if (zoneStorage != null) scope.launch {
            try { zoneStorage.save(reviewed) } catch (_: Exception) { ensureActive() } // Hidden in memory on a storage failure.
        }
    }

    fun acceptZone(reviewed: ZoneSuggestion, device: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()) {
        // Keep the review visible until success so a failed save can be retried explicitly.
        if (current.zonePrompt(device, now) == reviewed) save(Preference.ProfileZone, Setting.TimeZone(reviewed.device.id), optimistic = false)
    }

    fun set(key: Preference, value: Setting) {
        // Turning sync off permanently deletes every server draft. Require a separate review.
        if (key == Preference.DraftSync && value == Setting.Toggle(false)) return
        if (key == Preference.PrivateExport && value == Setting.Toggle(true)) return
        save(key, value)
    }

    fun allowPrivateExport(reviewed: PreferenceState) {
        if (reviewed === current && reviewed.privateExport == false) save(Preference.PrivateExport, Setting.Toggle(true))
    }

    fun disableDraftSync(reviewed: PreferenceState) {
        if (reviewed === current && reviewed.draftSync == true) save(Preference.DraftSync, Setting.Toggle(false))
    }

    private fun save(key: Preference, value: Setting,
                     optimistic: Boolean = key !in setOf(Preference.PrivateExport, Preference.DraftSync, Preference.EmailVisibility)) {
        if (!current.accepts(key, value)) return
        received = false
        val before = current.values.getValue(key)
        current = current.copy(saving = key, failed = null, problem = null,
            values = if (optimistic) current.values + (key to value) else current.values)
        scope.launch {
            try {
                client.setPreference(key, value)
                ensureActive()
                if (!received) {
                    current = current.copy(values = current.values + (key to value))
                    if (key == Preference.DraftSync && current.draftSync == false) draftsDisabled()
                }
            } catch (e: Exception) {
                ensureActive()
                if (!received) current = current.copy(failed = key, problem = (e as? ChatFailure)?.problem ?: Problem.Server,
                    values = current.values + (key to before))
            } finally {
                current = current.copy(saving = null)
            }
        }
    }
}
