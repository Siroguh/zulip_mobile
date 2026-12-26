package chat.zurill.server

import chat.zurill.core.*

internal class DemoChannels(load: (String) -> String, private val accounts: Map<Long, User>) : ChannelClient, FolderClient {
    private val people = accounts.values.filter { it.active && !it.bot }.map(User::person)
    private var me = json.decodeFromString<User>(load("profile.json")).person()
    private val joined = json.decodeFromString<Subscriptions>(load("subscriptions.json")).subscriptions
    private val streams = joined + json.decodeFromString<Streams>(load("streams.json")).streams +
        json.decodeFromString<Streams>(load("moderation-channels.json")).streams
    private val everyone = GroupPermission(emptySet(), setOf(9L))
    private val nobody = GroupPermission(emptySet(), setOf(8L))
    private fun ChannelInfo.defaults() = ChannelRule.entries.fold(this) { info, rule ->
        if (info.permission(rule) != null) info else info.withPermission(rule, when (rule) {
            ChannelRule.Post, ChannelRule.CreateTopic -> everyone
            ChannelRule.Administer -> GroupPermission(setOf(me.id), emptySet())
            ChannelRule.Remove -> GroupPermission(emptySet(), setOf(7L))
            else -> nobody
        })
    }
    private val catalog = streams.associate { stream ->
        val info = stream.info()
        stream.id to info.copy(defaultPush = info.defaultPush ?: false, retention = info.retention ?: MessageRetention.Inherit,
            codeTag = info.codeTag.orEmpty()).defaults()
    }.toMutableMap()
    private val defaults = mutableSetOf(10L)
    private val archived = streams.filter { it.archived }.mapTo(mutableSetOf()) { it.id }
    private val members = catalog.keys.associateWith { id ->
        val initial = when (id) {
            40L -> people.filter { it.id in setOf(1L, 2L, 3L) }
            60L -> people.filterNot { it.id == 2L || it.id == 6L }
            85L -> people.filter { it.id == 2L }
            else -> people
        }
        if (joined.any { it.id == id }) initial.toMutableSet() else (initial - me).toMutableSet()
    }.toMutableMap()

    private val preferences = joined.associate { it.id to it.subscription().options }.toMutableMap()
    private val activity = joined.associate { it.id to it.recentlyActive }.toMutableMap()
    fun posted(channel: Channel) { activity[channel.id] = true }
    fun rename(before: Person, person: Person) {
        members.values.forEach { if (it.remove(before)) it.add(person) }
        if (me == before) me = person
    }
    private var folders = json.decodeFromString<FolderList>(load("channel-folders.json")).items.ordered()
    override suspend fun folders() = folders
    override suspend fun folderAdmin() = true
    override suspend fun createFolder(name: String, description: String): Long {
        val id = (folders.maxOfOrNull { it.id } ?: 0) + 1
        folders = folders + ChannelFolder(id, name, description)
        return id
    }
    override suspend fun updateFolder(before: ChannelFolder, after: ChannelFolder) {
        if (after.archived && catalog.values.any { it.folder == before.id }) throw ChatFailure(Problem.Server)
        folders = folders.map { if (it.id == before.id) after.copy(rendered = "") else it }
    }
    override suspend fun orderFolders(ids: List<Long>) {
        val byId = folders.associateBy { it.id }
        if (ids.size != folders.size || ids.toSet() != byId.keys) throw ChatFailure(Problem.Server)
        folders = ids.map(byId::getValue)
    }
    fun options(id: Long) = preferences[id] ?: ChannelOptions()
    fun subscribed(id: Long) = me in members.getValue(id)
    fun linked(name: String): Channel? = catalog.values.singleOrNull { info ->
        val channel = info.channel
        channel.id !in archived && (!channel.private || subscribed(channel.id)) && channel.name.equals(name, true)
    }?.channel
    fun matches(id: Long, filter: String): Boolean {
        val info = catalog[id] ?: return false
        val public = !info.channel.private && info.sharedHistory
        return when (filter) {
            "public" -> public
            "web-public" -> public && info.webPublic
            "archived" -> id in archived
            else -> false
        }
    }
    override suspend fun subscriptions() = catalog.values.filter { it.channel.id !in archived && me in members.getValue(it.channel.id) }
        .map { Subscription(it.channel, options(it.channel.id), it.topics, it.folder, it.posting, it.codeTag.orEmpty(), activity[it.channel.id]) }
    override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
        preferences[original.channel.id] = options
    }
    override suspend fun discover() = catalog.values.filter { it.channel.id !in archived && (!it.channel.private || me in members.getValue(it.channel.id)) }
        .map { if (it.subscriberCount == null) it else it.copy(subscriberCount = members.getValue(it.channel.id).size) }
    fun moderationChannels() = catalog.values.filter { it.channel.private && !it.webPublic && it.channel.id !in archived }.map { it.channel }
    fun noticeChannels() = catalog.values.filterNot { it.channel.id in archived }.map { NoticeChannel(it.channel, it.webPublic) }
    fun permissionChannels() = catalog.values.filterNot { it.channel.id in archived }
    fun webPublicChannels() = catalog.values.filter { it.webPublic }.map { WebPublicChannel(it.channel.id, it.channel.name, it.channel.id in archived) }
    override suspend fun defaultChannels() = discover().filterNot { it.channel.private }.map {
        DefaultChannel(it.channel, it.webPublic, it.channel.id in defaults)
    }
    override suspend fun setDefaultChannel(id: Long, selected: Boolean) {
        checkActive(id)
        if (catalog[id]?.channel?.private != false) throw ChatFailure(Problem.Server)
        if (selected) defaults.add(id) else defaults.remove(id)
    }
    override suspend fun archivedChannels() = archived.map { catalog.getValue(it) }
    override suspend fun archive(id: Long, archived: Boolean) {
        if (archived) {
            this.archived.add(id)
            defaults.remove(id)
        } else this.archived.remove(id)
    }
    fun checkActive(id: Long) {
        if (id in archived) throw ChatFailure(Problem.Forbidden)
    }
    override suspend fun channelEmail(id: Long, senderId: Long?): ChannelEmailAddress {
        checkActive(id)
        if (!subscribed(id) || senderId != null && senderId != me.id && accounts[senderId]?.let {
                it.active && it.bot && it.owner == me.id && !it.system && !it.crossRealm && !it.deleted && !it.imported
            } != true) throw ChatFailure(Problem.Forbidden)
        return ChannelEmailAddress.parse("channel-$id.demo-${senderId ?: "gateway"}.show-sender@example.invalid")
    }
    private fun renderDescription(text: String) = localMarkdown(text) { name, topic ->
        linked(name)?.let { channel ->
            if (topic == null) channel.fragment() else Conversation.Thread(channel, topic).fragment(me)
        }
    }
    override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
        checkActive(original.channel.id)
        if (catalog.values.any { it.channel.id != original.channel.id && it.channel.name.equals(updated.channel.name, true) })
            throw ChatFailure(Problem.Server)
        if (updated.channel.private) defaults.remove(original.channel.id)
        catalog[original.channel.id] = if (original.description == updated.description) updated else
            updated.copy(renderedDescription = renderDescription(updated.description))
    }
    override suspend fun channelInfo(id: Long): ChannelInfo {
        checkActive(id)
        val info = catalog[id] ?: throw ChatFailure(Problem.MissingChannel)
        return info.copy(subscriberCount = members.getValue(id).size, isDefault = id in defaults)
    }
    override suspend fun subscribers(id: Long) = members.getValue(id).toList()

    override suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
        val selected = ids.mapNotNull { accounts[it]?.takeIf(User::active)?.person() }
        if (channelInfo(channel.id).channel != channel || !subscribed(channel.id) || ids.isEmpty() || me.id in ids || selected.size != ids.size)
            throw ChatFailure(Problem.Forbidden)
        members.getValue(channel.id).addAll(selected)
        return if (notify == true) false else null
    }

    override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
        val current = subscriberIds(channel.id)
        if (channelInfo(channel.id).channel != channel || me.id !in current || ids.isEmpty() || me.id in ids ||
            !current.containsAll(ids) || ids.any { accounts[it]?.active != true }) throw ChatFailure(Problem.Forbidden)
        members.getValue(channel.id).removeAll { it.id in ids }
        return if (notify == true) false else null
    }

    override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) {
        val group = members.getValue(channel.id)
        if (join) {
            group.add(user ?: me)
            if (user == null && channel.id !in preferences) preferences[channel.id] = initialOptions(channel.id)
        } else group.remove(user ?: me)
    }

    private fun initialOptions(id: Long) = if (catalog.getValue(id).defaultPush == true)
        ChannelOptions(alerts = mapOf(ChannelAlert.Push to true)) else ChannelOptions()

    override suspend fun createChannel(input: NewChannel): Channel {
        input.subscribers.ids(me.id)
        if (catalog.values.any { it.channel.name.equals(input.name, true) }) throw ChatFailure(Problem.Server)
        val channel = Channel(catalog.keys.max() + 1, input.name, input.private)
        catalog[channel.id] = ChannelInfo(channel, input.description, input.access == ChannelAccess.Web,
            !input.private || input.sharedHistory, input.topics, input.folder, input.defaultPush, retention = input.retention,
            codeTag = input.codeTag, renderedDescription = renderDescription(input.description)).defaults()
            .let { defaults -> input.permissions.entries.fold(defaults) { info, (rule, grant) -> info.withPermission(rule, grant) } }
        if (input.defaultChannel && !input.private) defaults.add(channel.id)
        members[channel.id] = input.subscribers.others.mapTo(mutableSetOf()) { it.person }
        if (input.subscribers.includeMe) {
            members.getValue(channel.id).add(me)
            preferences[channel.id] = initialOptions(channel.id)
        }
        return channel
    }
}
