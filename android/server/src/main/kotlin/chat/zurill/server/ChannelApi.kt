package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class Streams(val streams: List<Stream>)
@Serializable internal data class StreamDetails(val stream: Stream)
@Serializable private data class Subscribers(val subscribers: List<Long>)
@Serializable private data class CreatedChannel(val id: Long)

internal val MessageRetention.wire get() = when (this) {
    MessageRetention.Inherit -> json.encodeToString("realm_default")
    MessageRetention.Forever -> json.encodeToString("unlimited")
    is MessageRetention.Days -> count.toString()
}

internal val TopicPolicy.wire get() = when (this) {
    TopicPolicy.Inherit -> "inherit"
    TopicPolicy.AllowEmpty -> "allow_empty_topic"
    TopicPolicy.RequireName -> "disable_empty_topic"
    TopicPolicy.GeneralOnly -> "empty_topic_only"
}

internal class ChannelApi(private val api: Api, private val me: Person) : ChannelClient {
    override suspend fun subscriptions() = api.get<Subscriptions>("users/me/subscriptions").subscriptions
        .filterNot { it.archived }.map(Stream::subscription)

    override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
        val before = original.options
        val changes = buildJsonArray {
            fun change(name: String, value: JsonPrimitive) = add(buildJsonObject {
                put("stream_id", original.channel.id)
                put("property", name)
                put("value", value)
            })
            if (before.pinned != options.pinned) change("pin_to_top", JsonPrimitive(options.pinned))
            if (before.muted != options.muted) change("is_muted", JsonPrimitive(options.muted))
            if (before.topicOrder != options.topicOrder) {
                if (api.featureLevel < 525) throw ChatFailure(Problem.Forbidden)
                change("web_left_sidebar_topics_order", JsonPrimitive(options.topicOrder?.code ?: 0))
            }
            if (before.color != options.color) {
                require(options.validColor)
                change("color", JsonPrimitive(options.color))
            }
            for ((alert, value) in options.alerts) if (value != before.alerts[alert]) {
                val property = when (alert) {
                    ChannelAlert.Desktop -> "desktop_notifications"
                    ChannelAlert.Sound -> "audible_notifications"
                    ChannelAlert.Push -> "push_notifications"
                    ChannelAlert.Email -> "email_notifications"
                    ChannelAlert.Wildcard -> "wildcard_mentions_notify"
                }
                change(property, JsonPrimitive(value))
            }
        }
        if (changes.isEmpty()) return
        val result = api.post("users/me/subscriptions/properties", mapOf("subscription_data" to changes.toString()))
        if (result.string("result") != "success" || !result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
            throw ChatFailure(Problem.Server)
    }

    override suspend fun discover() = api.get<Streams>("streams", mapOf("include_web_public" to "true"))
        .streams.filterNot { it.archived }.map(Stream::info)

    override suspend fun defaultChannels() = api.get<Streams>("streams", mapOf(
        "include_default" to "true", "include_web_public" to "true", "include_subscribed" to "false",
    )).streams.filterNot { it.archived || it.private }.map {
        DefaultChannel(it.channel(), it.webPublic, it.isDefault ?: throw ChatFailure(Problem.Server))
    }

    override suspend fun setDefaultChannel(id: Long, selected: Boolean) {
        val result = api.form<JsonObject>(if (selected) "POST" else "DELETE", "default_streams", mapOf("stream_id" to id.toString()))
        if (result.string("result") != "success" || !result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
            throw ChatFailure(Problem.Server)
    }

    override suspend fun archivedChannels() = api.get<Streams>("streams", mapOf("include_all" to "true", "exclude_archived" to "false"))
        .streams.filter { it.archived }.map(Stream::info)

    override suspend fun archive(id: Long, archived: Boolean) {
        if (archived) api.form<JsonObject>("DELETE", "streams/$id", emptyMap())
        else update(id, mapOf("is_archived" to "false"))
    }

    override suspend fun channelEmail(id: Long, senderId: Long?): ChannelEmailAddress? {
        if (id <= 0 || api.featureLevel < 226 || senderId != null && (senderId <= 0 || api.featureLevel < 335))
            throw ChatFailure(Problem.Forbidden)
        val fields = if (senderId == null) emptyMap() else mapOf("sender_id" to senderId.toString())
        val response = api.get<JsonObject>("streams/$id/email_address", fields)
        response.requireApplied()
        val email = (response["email"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ChatFailure(Problem.Server)
        // An unconfigured EMAIL_GATEWAY_PATTERN produces a successful response with an empty address.
        return if (email.isEmpty()) null else ChannelEmailAddress.parse(email)
    }

    override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
        require(original.channel.id == updated.channel.id)
        val changedRules = ChannelRule.entries.filter { original.permission(it) != updated.permission(it) }
        if (changedRules.isNotEmpty()) {
            val rule = changedRules.singleOrNull() ?: throw ChatFailure(Problem.Forbidden)
            val old = original.permission(rule) ?: throw ChatFailure(Problem.Server)
            val new = updated.permission(rule) ?: throw ChatFailure(Problem.Server)
            if (api.featureLevel < maxOf(326, rule.level) || original.withPermission(rule, new) != updated ||
                new.users.isEmpty() && new.groups.isEmpty()) throw ChatFailure(Problem.Forbidden)
            val change = buildJsonObject { put("old", old.wire()); put("new", new.wire()) }
            api.form<JsonObject>("PATCH", "streams/${original.channel.id}", mapOf(rule.field to change.toString())).requireApplied()
            return
        }
        val fields = buildMap {
            if (updated.channel.name != original.channel.name) put("new_name", updated.channel.name)
            if (updated.description != original.description) put("description", updated.description)
            if (updated.folder != original.folder) put("folder_id", updated.folder.toString())
            if (original.channel.private != updated.channel.private) put("is_private", updated.channel.private.toString())
            if (original.webPublic != updated.webPublic) put("is_web_public", updated.webPublic.toString())
            // Zulip defaults a newly private channel to protected history, even when it had shared history before.
            if (original.sharedHistory != updated.sharedHistory || !original.channel.private && updated.channel.private)
                put("history_public_to_subscribers", updated.sharedHistory.toString())
            if (updated.topics != original.topics) put("topics_policy", updated.topics.wire)
            if (updated.codeTag != original.codeTag) {
                if (api.featureLevel < 530 || original.codeTag == null) throw ChatFailure(Problem.Server)
                put("default_code_block_language", requireNotNull(updated.codeTag))
            }
            if (updated.retention != original.retention) put("message_retention_days", requireNotNull(updated.retention).wire)
            if (updated.defaultPush != original.defaultPush && updated.defaultPush != null)
                put("default_push_notifications", updated.defaultPush.toString())
        }
        if (fields.isNotEmpty()) update(original.channel.id, fields)
    }

    private suspend fun update(id: Long, fields: Map<String, String>) {
        val response = api.form<JsonObject>("PATCH", "streams/$id", fields)
        if (!response["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
    }

    override suspend fun channelInfo(id: Long): ChannelInfo {
        val stream = api.get<StreamDetails>("streams/$id").stream
        if (stream.id != id) throw ChatFailure(Problem.Server)
        if (stream.archived) throw ChatFailure(Problem.Forbidden)
        return stream.info()
    }

    override suspend fun subscriberIds(id: Long) = api.get<Subscribers>("streams/$id/members").subscribers.toSet()

    override suspend fun subscribers(id: Long): List<Person> {
        val ids = subscriberIds(id)
        if (ids.isEmpty()) return emptyList()
        val users = api.get<Members>("users").members.associateBy { it.id }
        return ids.map { users[it]?.person() ?: Person(it, "#$it") }
    }

    override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) {
        require(notify == null || user != null && user.id != me.id)
        // Zulip's name-based subscribe endpoint creates missing channels. Check for a stale selection first.
        if (channelInfo(channel.id).channel != channel) throw ChatFailure(Problem.Server)
        changeSubscribers(channel, join, listOfNotNull(user?.id), notify)
    }

    override suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
        require(ids.isNotEmpty() && me.id !in ids && ids.all { it > 0 })
        if (api.featureLevel < 9 || notify != null && api.featureLevel < 397) throw ChatFailure(Problem.Forbidden)
        return changeSubscribers(channel, true, ids.sorted(), notify)
    }

    override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
        // Omitting principals would unsubscribe the current account.
        require(ids.isNotEmpty() && me.id !in ids && ids.all { it > 0 })
        if (api.featureLevel < 9 || (notify != null) != (api.featureLevel >= 515)) throw ChatFailure(Problem.Forbidden)
        return changeSubscribers(channel, false, ids.sorted(), notify)
    }

    private suspend fun changeSubscribers(channel: Channel, join: Boolean, ids: List<Long>, notify: Boolean?): Boolean? {
        val fields = buildMap {
            val names = if (join) json.encodeToString(listOf(mapOf("name" to channel.name)))
                else json.encodeToString(listOf(channel.name))
            put("subscriptions", names)
            if (ids.isNotEmpty()) put("principals", json.encodeToString(ids))
            if (notify != null) put(if (join) "send_new_subscription_messages" else "send_messages_to_removed_subscribers", notify.toString())
        }
        val response = api.form<JsonObject>(if (join) "POST" else "DELETE", "users/me/subscriptions", fields)
        if (response.string("result") != "success" || !response["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
            throw ChatFailure(Problem.Server)
        val sent = if (join) "new_subscription_messages_sent" else "messages_sent_to_removed_subscribers"
        return (response[sent] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    }

    override suspend fun createChannel(input: NewChannel): Channel {
        if (api.featureLevel in 1..416) throw ChatFailure(Problem.Forbidden)
        val fields = buildMap {
            put("name", input.name)
            put("description", input.description)
            input.folder?.let { put("folder_id", it.toString()) }
            put("subscribers", json.encodeToString(input.subscribers.ids(me.id)))
            put("invite_only", input.private.toString())
            if (input.private) put("history_public_to_subscribers", input.sharedHistory.toString())
            else {
                put("announce", input.announce.toString())
                if (input.access == ChannelAccess.Web) put("is_web_public", "true")
                if (input.defaultChannel) put("is_default_stream", "true")
            }
            if (input.topics != TopicPolicy.Inherit) put("topics_policy", input.topics.wire)
            if (input.defaultPush) put("default_push_notifications", "true")
            if (input.codeTag.isNotEmpty()) {
                if (api.featureLevel < 530) throw ChatFailure(Problem.Server)
                put("default_code_block_language", input.codeTag)
            }
            if (input.retention != MessageRetention.Inherit) put("message_retention_days", input.retention.wire)
            for ((rule, grant) in input.permissions) {
                if (api.featureLevel < maxOf(417, rule.level) || grant.groups.isEmpty() && grant.users.isEmpty() ||
                    rule == ChannelRule.CreateTopic && input.private && !input.sharedHistory) throw ChatFailure(Problem.Forbidden)
                put(rule.field, grant.wire().toString())
            }
        }
        val result = api.form<CreatedChannel>("POST", "channels/create", fields)
        return Channel(result.id, input.name, input.private)
    }

    override suspend fun subscriptionCreationChoices(level: Int) = api.subscriptionCreationChoices(me.id, level)

    override suspend fun createViaSubscription(input: NewChannel, reviewed: ChannelChoices, beginWrite: () -> Unit) =
        api.createViaSubscription(me.id, input, reviewed, beginWrite)
}
