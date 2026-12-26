package chat.zurill.core

import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

fun Channel.fragment(): String {
    val slug = "$id-${name.replace(' ', '-')}"
    val encoded = slug.hashComponent()
    val hint = encoded.takeIf { it.length <= slug.length + 10 && it.length <= slug.length * 1.5 }
    return "#narrow/channel/${hint ?: id}"
}

fun Conversation.fragment(me: Person, withMessage: Long? = null): String = when (this) {
    is Conversation.Thread -> channel.fragment() + "/topic/" + topic.hashComponent() + (withMessage?.let { "/with/$it" } ?: "")
    is Conversation.Direct -> {
        // A DM permalink must identify the same conversation for every participant.
        val ids = (people.map { it.id } + me.id).toSortedSet()
        "#narrow/dm/" + ids.joinToString(",") + if (ids.size >= 3) "-group" else "-dm"
    }
}

fun Message.fragment(me: Person) = conversation.fragment(me) + "/near/$id"

fun Profile.link(origin: String): String? {
    val url = "$origin/#user/${person.id}"
    val link = ExternalConversation.parse(url) ?: return null
    return url.takeIf { link.origin == origin && link.panel == PanelLink.Profile(person.id) }
}

sealed interface ConversationLink {
    data class ChannelLink(val id: Long, val topic: String?) : ConversationLink
    data class Direct(val ids: Set<Long>, val selfOnly: Boolean = false) : ConversationLink {
        // Only a legacy single-recipient link can be relative to the selected account.
        internal fun includes(userId: Long) = userId in ids || ids.size == 1 && !selfOnly
    }
    data class Anchored(val id: Long, val highlight: Boolean, val direct: Direct?) : ConversationLink
    data class View(val destination: BuiltInView) : ConversationLink
    class Results internal constructor(val query: Search, internal val participants: Set<Long>?,
                                       private val eligibleAccounts: Set<Long>? = participants) : ConversationLink {
        internal fun includes(id: Long) = eligibleAccounts?.contains(id) != false
    }
}

sealed interface PanelLink : ConversationLink {
    /** A name in an object URL may predate a rename. */
    sealed interface Identified : PanelLink { val id: Long }
    data class Profile(override val id: Long) : Identified
    data class Group(override val id: Long, val permissions: Boolean) : Identified
    data class ChannelSettings(override val id: Long, val tab: Tab) : Identified {
        enum class Tab { General, Personal, Subscribers, Permissions }
    }
}

private val panelFragments = setOf("user", "groups", "channels", "streams")

private fun panelLink(hash: String): PanelLink? {
    if ('?' in hash) return null
    val parts = hash.split('/', limit = 5)
    val id = parts.getOrNull(1)?.positiveId() ?: return null
    if (parts.first() == "user") return if (parts.size == 2) PanelLink.Profile(id) else null
    if (parts.size > 4 || parts.size >= 3 && parts[2].unescape().isNullOrBlank()) return null
    val tab = parts.getOrNull(3) ?: "general"
    return when (parts.first()) {
        "groups" -> when (tab) {
            "general", "members" -> PanelLink.Group(id, permissions = false)
            "permissions" -> PanelLink.Group(id, permissions = true)
            else -> null
        }
        "channels", "streams" -> PanelLink.ChannelSettings(id, when (tab) {
            "general" -> PanelLink.ChannelSettings.Tab.General
            "personal" -> PanelLink.ChannelSettings.Tab.Personal
            "subscribers" -> PanelLink.ChannelSettings.Tab.Subscribers
            "permissions" -> PanelLink.ChannelSettings.Tab.Permissions
            else -> return null
        })
        else -> null
    }
}

/** A Channels-tab selection has a configurable destination. Explicit topic and feed actions bypass it. */
internal data class ChannelSelection(val channel: Channel, val unread: Boolean, val order: Setting.TopicOrder) : ConversationLink
internal data class UnreadSelection(val row: UnreadRow) : ConversationLink

/** A selected row can disappear, move or become hidden while the destination is loading. */
private data class ContextSelection(val visit: Long, val id: Long, val chat: String, val sender: Long) : ConversationLink {
    fun visible(state: Workspace): Boolean {
        if (state.visit != visit || !state.mutesLoaded || sender in state.mutedUsers || state.inspection != null || state.moving != null) return false
        when (val screen = state.screen) {
            is Screen.Thread -> if (screen.chat.key != chat) return false
            is Screen.Results -> if (screen.inbox) return false
            is Screen.Timeline -> Unit
            else -> return false
        }
        val message = state.transcriptMessage(id) ?: return false
        return message.sender.id == sender && message.conversation.key == chat && !message.conversation.mutedDirect(state.mutedUsers)
    }
}

/** External links have no implicit base URL. Keep the verified origin attached across account
 * selection, retries and asynchronous lookups; never resolve a relative link in a guessed realm. */
class ExternalConversation private constructor(val origin: String, internal val target: ConversationLink,
                                               private val userId: Long? = null) : ConversationLink {
    val search get() = (target as? ConversationLink.Results)?.query
    val view get() = (target as? ConversationLink.View)?.destination
    val panel get() = target as? PanelLink
    fun matches(account: WorkspaceId): Boolean {
        if (!account.origin.equals(origin, ignoreCase = true) || userId != null && userId != account.userId) return false
        if (target is ConversationLink.Results) return target.includes(account.userId)
        val direct = if (target is ConversationLink.Anchored) target.direct else target as? ConversationLink.Direct
        return direct == null || direct.includes(account.userId)
    }

    companion object {
        fun alert(account: WorkspaceId, target: AlertTarget) = ExternalConversation(account.origin, target.link(), account.userId)

        fun parse(url: String): ExternalConversation? {
            if (url.length !in 1..8192) return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val origin = uri.workspaceOrigin() ?: return null
            val fragment = uri.rawFragment ?: return null
            val target = workspaceLink("#$fragment", origin) ?: return null
            return ExternalConversation(origin, target)
        }
    }
}

private fun URI.workspaceOrigin(): String? {
    if (!scheme.equals("https", true) || host == null || rawUserInfo != null ||
        rawPath !in setOf("/", "/app", "/app/") || rawQuery != null || rawAuthority.endsWith(':') ||
        '%' in rawAuthority || port != -1 && port !in 1..65535) return null
    return "https://${host.lowercase()}" + if (port == -1 || port == 443) "" else ":$port"
}

private fun String.positiveId() = takeIf { all { it in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }

/** Recognize complete conversation narrows only. Never reinterpret a different realm's IDs. */
fun conversationLink(href: String, origin: String): ConversationLink? = parseLink(href, origin)?.target

/** A URL's topic is only a display hint when an anchor can follow a moved message. */
internal data class ParsedLink(val base: ConversationLink, val operand: String, val anchor: ConversationLink.Anchored? = null) {
    val target get() = anchor ?: base
}

private fun fragment(href: String, origin: String): String? {
    val uri = runCatching { URI("$origin/").resolve(href) }.getOrNull() ?: return null
    if (!"${uri.scheme}://${uri.rawAuthority}".equals(origin, true) || uri.rawQuery != null ||
        uri.rawPath !in setOf("/", "/app/", "/app")) return null
    return uri.rawFragment
}

/** Additional filters must stay a search. Never let a malformed permalink fall back to
 * a broader result list, or follow a dynamic `with` filter across DM audiences. */
fun workspaceLink(href: String, origin: String): ConversationLink? {
    if (href.length > 8192) return null
    val hashPart = href.substringAfter('#', "")
    val settings = settingsLinks[hashPart]
    if (settings != null || hashPart.substringBefore('/') in panelFragments) {
        // Check the original path before URI.resolve can normalize traversal or extra slashes.
        val uri = runCatching { URI(href) }.getOrNull() ?: return null
        if (uri.isAbsolute) {
            if (!origin.equals(uri.workspaceOrigin(), true)) return null
        } else if (href.substringBefore('#') !in setOf("", "/", "/app", "/app/", "app", "app/")) return null
        return settings ?: panelLink(hashPart)
    }
    val hash = fragment(href, origin) ?: return null
    if ('/' !in hash) {
        val name = when (hash) {
            "recent_topics" -> BuiltInView.Recent.fragment
            "all_messages" -> BuiltInView.Feed.fragment
            else -> hash
        }
        return BuiltInView.entries.find { it.fragment == name }?.let { ConversationLink.View(it) }
    }
    parseConversation(hash)?.let { return it.target }
    val query = fragmentSearch(hash) ?: return null
    if (query.followsMessage) {
        // Zulip replaces all three operators when it finds the anchor. Only a complete,
        // unambiguous fallback is safe if a different account cannot see that message.
        val scope = query.terms.filter { it.operator in setOf("channel", "topic", "dm") }
        if (scope.any { it.negated } || scope.map { it.operator }.sorted() !in
            listOf(emptyList(), listOf("dm"), listOf("channel", "topic"))) return null
    }
    // Adding the viewing account changes an exact DM, even when excluding it.
    // Bind links to participants common to every exact DM, but only use a
    // positive DM filter to decide whether the destination itself is muted.
    var eligible: Set<Long>? = null
    var participants: Set<Long>? = null
    for (term in query.terms) {
        if (term.operator != "dm") continue
        val ids = term.operand.split(',').map { it.positiveId() ?: return null }
        val group = ids.toSet().takeIf { it.size == ids.size } ?: return null
        eligible = eligible?.intersect(group) ?: group
        if (eligible.isEmpty()) return null
        if (!term.negated) {
            if (participants != null || query.fragmentTerms.size == 1) return null
            participants = group
        }
    }
    return ConversationLink.Results(query, participants, eligible)
}

internal fun parseLink(href: String, origin: String): ParsedLink? = fragment(href, origin)?.let(::parseConversation)

private fun parseConversation(hash: String): ParsedLink? {
    val parts = hash.split('/')
    val topics = parts.first() == "topics" && parts.size == 3 && parts[1] == "channel"
    if (!topics && (parts.first() != "narrow" || parts.size !in listOf(3, 5, 7))) return null
    val operand = parts[2].unescape() ?: return null
    val slug = operand.substringBefore('-')
    val link = when (parts[1]) {
        "stream", "channel" -> {
            val id = slug.positiveId() ?: return null
            if (parts.size == 3) return ParsedLink(ConversationLink.ChannelLink(id, null), operand)
            if (parts[3] != "topic") return null
            ConversationLink.ChannelLink(id, parts[4].unescape() ?: return null)
        }
        "dm", "pm-with" -> {
            if (parts.size > 5) return null
            val ids = slug.split(',').map { it.positiveId() ?: return null }
            if (ids.distinct().size != ids.size) return null
            // A copied self-DM permalink is absolute, unlike a single recipient's name slug.
            ConversationLink.Direct(ids.toSet(), ids.size == 1 && operand == "$slug-dm")
        }
        else -> return null
    }
    if (parts.size == (if (link is ConversationLink.Direct) 3 else 5)) return ParsedLink(link, operand)
    val op = parts[parts.lastIndex - 1]
    if (op != "near" && op != "with") return null
    val anchor = ConversationLink.Anchored(parts.last().positiveId() ?: return null, op == "near", link as? ConversationLink.Direct)
    return ParsedLink(link, operand, anchor)
}

data class LinkRequest(val link: ConversationLink, val problem: Problem? = null)

/** A bare with: may refer to a DM. Only look up its audience after an explicit copy action. */
fun interface SharedLink { suspend fun url(): String }

/** A with: link can follow a topic across channels. A DM must still have exactly
 * the advertised participants. Check every page before indexing or displaying it. */
internal fun Screen.Results.checkAudience(page: Page, me: Long, muted: Set<Long>) {
    val expected = sharedAudience ?: return
    val chat = page.messages.firstOrNull()?.conversation ?: return
    val actual = if (chat is Conversation.Direct) chat.people.map { it.id }.toSet() + me else emptySet()
    if (actual != expected || chat.mutedDirect(muted) || page.messages.any { it.conversation.key != chat.key })
        throw ChatFailure(Problem.Forbidden)
}

class ConversationLinks internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                        private val cache: WorkspaceCache,
                        private val workspace: () -> Workspace,
                        private val featureLevel: () -> Int,
                        private val awaitRegistration: suspend () -> Workspace,
                        private val openView: (BuiltInView) -> Unit,
                        private val openPanel: suspend (PanelLink) -> Unit,
                        private val verifyExternal: suspend (Screen) -> Unit,
                        private val navigate: (screen: Screen, messageLink: Boolean, returnAnchor: Long?) -> Unit) {
    private val mutable = MutableStateFlow<LinkRequest?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    val origin = client.webOrigin
    val topics = TopicLinks(origin)

    fun url(message: Message) = "$origin/${message.fragment(client.me)}"
    fun viewLink(view: NavigationView): SharedLink? {
        if (!view.available(featureLevel())) return null
        view.builtIn?.let { return SharedLink { "$origin/#${it.fragment}" } }
        // A saved topic or DM may resolve directly to its conversation.
        return view.query?.let { sharedLink(it, allowConversation = true) }
    }
    fun searchLink(query: Search) = sharedLink(query, allowConversation = false)
    private fun sharedLink(query: Search, allowConversation: Boolean): SharedLink? {
        if (query.issue(featureLevel()) != null) return null
        val fragment = query.viewFragment(workspace().channels, sharingAs = client.me.id) ?: return null
        val url = "$origin/#$fragment"
        val link = workspaceLink(url, origin) ?: return null
        if (!allowConversation && link !is ConversationLink.Results) return null
        if (!query.followsMessage || query.terms.any { it.operator == "channel" || it.operator == "dm" }) return SharedLink { url }
        val id = query.terms.single { it.operator == "with" }.operand
        return SharedLink {
            val chat = client.messageConversation(id.toLong())
            currentCoroutineContext().ensureActive()
            val state = workspace()
            if (query.issue(featureLevel()) != null || !state.mutesLoaded || chat.mutedDirect(state.mutedUsers))
                throw ChatFailure(Problem.Forbidden)
            if (chat is Conversation.Direct) {
                val people = chat.people.joinToString(",") { it.id.toString() }
                val scoped = Search("dm:$people ${query.text}")
                sharedLink(scoped, allowConversation)?.url() ?: throw ChatFailure(Problem.Forbidden)
            } else url
        }
    }
    fun url(screen: Screen, anchor: Long?) = when (screen) {
        is Screen.Topics -> "$origin/${screen.channel.fragment()}"
        is Screen.Timeline -> screen.channel?.let { "$origin/${it.fragment()}" }
        is Screen.Thread -> "$origin/${screen.chat.fragment(client.me, anchor?.takeIf { it > 0 && featureLevel() >= 271 })}"
        else -> null
    }

    fun cancel() {
        request?.cancel()
        mutable.value = null
    }

    fun context(message: Message, visit: Long) {
        val source = ContextSelection(visit, message.id, message.conversation.key, message.sender.id)
        if (source.visible(workspace())) open(source)
    }

    fun open(link: ConversationLink) {
        cancel()
        mutable.value = LinkRequest(link)
        request = scope.launch {
            val screen = try { resolve(link) } catch (e: Exception) {
                ensureActive()
                mutable.value = LinkRequest(link, (e as? ChatFailure)?.problem ?: Problem.Server)
                return@launch
            }
            ensureActive()
            mutable.value = null
            if (screen == null) return@launch
            val target = (link as? ExternalConversation)?.target ?: link
            navigate(screen, target is ContextSelection || target is ConversationLink.Anchored && target.highlight,
                (target as? ContextSelection)?.id)
        }
    }

    // Personal views can open a panel over the current screen, without pushing a new screen.
    private suspend fun resolve(link: ConversationLink): Screen? = when (link) {
        is ExternalConversation -> {
            if (!link.matches(WorkspaceId(origin, client.me.id))) throw ChatFailure(Problem.Forbidden)
            resolve(link.target)?.also { screen ->
                currentCoroutineContext().ensureActive()
                verifyExternal(screen)
            }
        }
        is ConversationLink.View -> {
            awaitRegistration()
            currentCoroutineContext().ensureActive()
            openView(link.destination)
            null
        }
        is PanelLink -> {
            openPanel(link)
            null
        }
        is UnreadSelection -> {
            val chat = client.messageConversation(link.row.last)
            if (chat.key != link.row.chat.key) throw ChatFailure(Problem.Forbidden)
            Screen.Thread(chat, firstUnread = true)
        }
        is ChannelSelection -> selectTopic(link)
        is ConversationLink.Results -> {
            if (!link.includes(client.me.id)) throw ChatFailure(Problem.Forbidden)
            // Account selection can activate a fresh workspace before the first registration.
            val ready = awaitRegistration()
            if (link.query.issue(featureLevel()) != null || ready.inspection?.detail == Detail.Edit ||
                link.participants?.minus(client.me.id)?.singleOrNull() in ready.mutedUsers) throw ChatFailure(Problem.Forbidden)
            Screen.Results(link.query, sharedAudience = if (link.query.followsMessage) link.participants.orEmpty() else null)
        }
        is ContextSelection -> {
            if (!link.visible(workspace())) throw ChatFailure(Problem.Forbidden)
            val chat = client.messageConversation(link.id)
            currentCoroutineContext().ensureActive()
            if (!link.visible(workspace()) || chat.key != link.chat) throw ChatFailure(Problem.Forbidden)
            Screen.Thread(chat, link.id)
        }
        is ConversationLink.ChannelLink -> {
            val channel = client.channelInfo(link.id).channel
            if (link.topic == null) Screen.Topics(channel) else Screen.Thread(Conversation.Thread(channel, link.topic))
        }
        is ConversationLink.Direct -> {
            if (!link.includes(client.me.id)) throw ChatFailure(Problem.Forbidden)
            val people = client.people().associateBy { it.id } + (client.me.id to client.me)
            val participants = link.ids.map { people[it] ?: throw ChatFailure(Problem.Forbidden) }
            Screen.Thread(Conversation.Direct.of(participants, client.me))
        }
        is ConversationLink.Anchored -> {
            // A moved message may now be in a different topic or channel. Never cross into a DM
            // or change DM participants based on a mismatched anchor in an untrusted link.
            val chat = client.messageConversation(link.id)
            if (chat is Conversation.Direct) {
                if (link.direct == null || !link.direct.includes(client.me.id) ||
                    chat.people.map { it.id }.toSet() + client.me.id != link.direct.ids + client.me.id)
                    throw ChatFailure(Problem.Forbidden)
            } else if (link.direct != null) throw ChatFailure(Problem.Forbidden)
            Screen.Thread(chat, link.id.takeIf { link.highlight })
        }
    }

    private suspend fun selectTopic(selection: ChannelSelection): Screen {
        val channel = selection.channel
        var topics = cache.lookupTopics(channel, client)
        var ordered = topics.orderedBy(selection.order)
        val revision = cache.revision
        currentCoroutineContext().ensureActive()
        fun visible(): Sequence<Conversation.Thread> {
            val policies = workspace().policies
            val latest = cache.cachedTopics(channel)
            if (latest != null && latest !== topics) {
                topics = latest
                ordered = latest.orderedBy(selection.order)
            }
            return ordered.asSequence().map { Conversation.Thread(channel, it.name) }
                .filterNot { policies[it.key] == TopicVisibility.Muted }
        }
        val initial = visible()
        val top = initial.firstOrNull() ?: return Screen.Timeline(channel)
        if (selection.unread) {
            val state = workspace()
            val index = state.unreads
            if (cache.indexedUnreads && index != null && !index.incomplete && state.subscriptions[channel.id]?.channel == channel) {
                for (chat in initial) {
                    val unread = index.byConversation[chat.key] ?: continue
                    return Screen.Thread(chat, unread.first)
                }
                return Screen.Thread(top)
            }
            // A topic's newest message may already be read. Rank by the topic list, not by
            // the date of the newest unread message, and don't assume one page is complete.
            val feed = Feed.Results(Search("channel:${channel.id} is:unread"))
            val unread = mutableMapOf<String, Long>()
            var before: Long? = null
            while (true) {
                val page = client.messages(feed, before?.let(Position::Before) ?: Position.Latest, 250)
                currentCoroutineContext().ensureActive()
                if (revision != cache.revision) throw ChatFailure(Problem.Network)
                for (message in page.messages.asReversed()) if (message.unread) unread[message.conversation.key] = message.id
                val candidates = visible()
                val next = page.messages.firstOrNull()?.id
                if (page.oldest || next == null || before != null && next >= before || candidates.firstOrNull()?.key in unread) {
                    candidates.firstOrNull { it.key in unread }?.let { return Screen.Thread(it, unread[it.key]) }
                    return candidates.firstOrNull()?.let { Screen.Thread(it) } ?: Screen.Timeline(channel)
                }
                before = next
            }
        }
        return Screen.Thread(top)
    }
}
