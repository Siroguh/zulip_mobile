package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val reference = Regex("""(?<![^\s'"({\[<])(?:@\*\*([^*\n]+)\*\*|@\*([^*\n]+)\*|#\*\*([^*>\n]+)(?:>[^*\n]*)?\*\*|((?:https://[^/\s]+)?(?:/app)?/?#(?:narrow|topics)/(?:channel|stream)/[0-9]+)(?![\w]))""")
private val wildcards = setOf("topic", "channel", "stream", "everyone", "all")

/** Only complete references are used for lookups. Never send the draft to the
 * server while typing, or use a channel ID supplied by another organization. */
data class AudienceQuery internal constructor(
    val chat: Conversation.Thread, internal val users: Set<String>, internal val groups: Set<String>,
    internal val links: Set<Channel>, internal val version: Long, internal val muted: Set<Long>,
    internal val level: Int,
) {
    val canNotify get() = canNotifySubscriber(level, true)
    override fun toString() = "AudienceQuery(channel=${chat.channel.id})"
}

fun Workspace.audienceQuery(chat: Conversation, text: String, origin: String, level: Int): AudienceQuery? {
    if (chat !is Conversation.Thread || !mutesLoaded || !("@*" in text || "#" in text)) return null
    val users = linkedSetOf<String>()
    val groups = linkedSetOf<String>()
    val links = linkedSetOf<Channel>()
    val code = CodeCursor(text)
    var lineEnd = -1
    var quoted = false
    for (match in reference.findAll(text)) {
        val start = match.range.first
        if (start > lineEnd) {
            lineEnd = text.indexOf('\n', start).takeIf { it >= 0 } ?: text.length
            quoted = text.substring(text.lastIndexOf('\n', start) + 1, start).trimStart().startsWith('>')
        }
        if (code.inside(start) || quoted) continue
        val (user, group, name, url) = match.destructured
        when {
            user.isNotEmpty() -> if (user !in wildcards) users.add(user)
            group.isNotEmpty() -> groups.add(group)
            else -> {
                val target = if (url.isNotEmpty()) {
                    val link = conversationLink(url, origin) as? ConversationLink.ChannelLink ?: continue
                    subscriptions[link.id]?.channel
                } else subscriptions.values.singleOrNull { it.channel.name.equals(name, true) }?.channel
                if (target != null && target.private && target.id != chat.channel.id) links.add(target)
            }
        }
    }
    if (users.isEmpty() && groups.isEmpty() && links.isEmpty()) return null
    return AudienceQuery(chat, users, groups, links, permissionVersion, mutedUsers, level)
}

data class AudienceHints(
    val people: List<Person> = emptyList(), val groups: List<String> = emptyList(), val privateLinks: List<Channel> = emptyList(),
    val addition: ChannelInfo? = null, val problem: Problem? = null, val expired: Boolean = false,
    val review: Person? = null, val saving: Boolean = false,
) {
    val count get() = people.size + groups.size + privateLinks.size
}

/** Advisory only: never block Send. A subscription is a separate, reviewed write. */
class ComposeAudience internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val access: ProfileSubscriptions, private val workspace: () -> Workspace) {
    private val mutable = MutableStateFlow(AudienceHints())
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var query: AudienceQuery? = null

    fun show(next: AudienceQuery?) {
        if (next == query) return
        query = next
        refresh()
    }

    fun refresh() {
        request?.cancel()
        mutable.value = AudienceHints()
        val input = query ?: return
        request = scope.launch {
            delay(220)
            load(input)
        }
    }

    private suspend fun load(input: AudienceQuery, failure: Problem? = null, expired: Boolean = false, attempted: Person? = null) {
        val result = try {
            val hints = inspect(input)
            hints.copy(expired = expired, problem = hints.problem ?: failure.takeIf { attempted in hints.people })
        } catch (e: ChatFailure) {
            AudienceHints(privateLinks = input.links.toList(), problem = e.problem)
        }
        currentCoroutineContext().ensureActive()
        if (current(input)) mutable.value = result
    }

    fun current(input: AudienceQuery) = query == input && workspace().permissionVersion == input.version &&
        workspace().mutedUsers == input.muted && workspace().mutesLoaded

    private suspend fun inspect(input: AudienceQuery): AudienceHints {
        val channel = input.chat.channel
        val members = client.subscriberIds(channel.id)
        var problem: Problem? = null
        val links = input.links.filterIndexed { index, link ->
            // Limit network fan-out from pasted Markdown. Unchecked links still get the warning.
            index >= 5 || try { !client.subscriberIds(link.id).containsAll(members) }
            catch (e: ChatFailure) { problem = e.problem; true }
        }
        val groups = if (input.groups.isEmpty()) emptyList() else {
            val directory = GroupDirectory(client.groups().filterNot { it.inactive }.associateBy { it.id }, emptyList())
            directory.groups.values.filter { group ->
                !group.system && group.name in input.groups && directory.closure(group.id).none { id ->
                    directory.groups[id]?.members?.any(members::contains) == true
                }
            }.map { it.name }
        }
        val ids = input.users.mapNotNull { it.substringAfterLast('|', "").toLongOrNull()?.takeIf { id -> id > 0 } }.toSet()
        val needed = ids - input.muted - members - client.me.id
        val users = when {
            input.users.any { '|' !in it } -> client.organizationUsers()
            needed.isEmpty() -> emptyList()
            else -> client.organizationUsersById(needed + client.me.id)
        }
        val names = users.groupingBy { it.person.name }.eachCount()
        val people = users.filter { user ->
            val (id, name) = user.person
            id != client.me.id && id !in input.muted && id !in members && user.active && !user.deleted && !user.imported &&
                !user.system && user.role != UserRole.Bot && ("$name|$id" in input.users || "|$id" in input.users ||
                name in input.users && names[name] == 1)
        }.map { it.person }
        // Addition permission is channel-wide for people. Recheck the selected identity on confirmation.
        val addition = if (people.isEmpty() || input.level < 132) null else try {
            val info = client.channelInfo(channel.id)
            val panel = ProfileChannelPanel(people.first(), bot = false, active = true)
            info.takeIf { info.channel == channel && access.choices(panel, listOf(ChannelMembership(info, false)), users)
                ?.singleOrNull()?.editable == true }
        } catch (_: ChatFailure) { null }
        return AudienceHints(people, groups, links, addition, problem)
    }

    fun review(person: Person?) {
        val hints = mutable.value
        if (!hints.saving && hints.addition != null && (person == null || person in hints.people))
            mutable.value = hints.copy(review = person)
    }

    fun confirm(notify: Boolean?) {
        val input = query ?: return
        val hints = mutable.value
        val person = hints.review ?: return
        val info = hints.addition ?: return
        if (!current(input) || hints.saving || input.canNotify != (notify != null)) return
        mutable.value = hints.copy(saving = true)
        request = scope.launch {
            var expired = false
            val failure = try {
                val panel = ProfileChannelPanel(person, bot = false, active = true)
                expired = !access.change(panel, ChannelMembership(info, false), notify) { current(input) }
                null
            } catch (e: ChatFailure) { e.problem }
            ensureActive()
            // Reconcile even if the response was lost. Never repeat a subscription automatically.
            load(input, failure, expired, person)
        }
    }
}
