package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val json = Json { ignoreUnknownKeys = true }

@Serializable
internal data class User(
    @SerialName("user_id") val id: Long,
    @SerialName("full_name") val name: String,
    @SerialName("is_active") val active: Boolean = true,
    val role: Int = 0,
    @SerialName("is_bot") val botFlag: Boolean? = null,
    // As on profiles, explicit null means no owner; omission leaves the owner unknown.
    @SerialName("bot_owner_id") val owner: Long? = 0,
    @SerialName("is_imported_stub") val imported: Boolean = false,
    @SerialName("bot_type") val botType: Int? = null,
    @SerialName("is_system_bot") val system: Boolean = false,
    @SerialName("is_cross_realm_bot") val crossRealm: Boolean = false,
    @SerialName("is_deleted") val deleted: Boolean = false,
    val email: String? = null,
    @SerialName("avatar_url") val avatar: String? = null,
    @SerialName("date_joined") val joined: String = "",
    @SerialName("delivery_email") val deliveryEmail: String? = null,
) {
    val bot get() = botFlag == true
    val accountKind get() = displayKind(id, botFlag, botType, owner, system || crossRealm, joined)
    fun person() = Person(id, name)
    fun entry(): OrganizationUser {
        val kind = accountKind
        val verified = botFlag != null && kind != null && kind != AccountKind.Conflict
        return OrganizationUser(person(), userRole(role, bot), active, owner?.takeIf { bot && it > 0 && it != id }, imported,
            if (kind == AccountKind.Bot) botType.botKind() else null,
            system || crossRealm, deleted, if (bot) userRole(role, false) else null, email.takeIf { bot }, avatar.takeIf { bot },
            botIdentityKnown = verified, botOwnerKnown = kind != AccountKind.Bot || bot && (owner == null || owner > 0 && owner != id),
            displayIdentity = kind.takeUnless { verified },
            deliveryEmail = deliveryEmail?.takeIf { it.isNotBlank() && verified && !deleted && !system && !crossRealm })
    }
}

// Older Zulip servers return synthetic guest-inaccessible users with the Unix epoch as date_joined.
internal fun String.isPlaceholderDate() = startsWith("1970-01-01T00:00:00")

internal fun Int?.botKind() = when (this) {
    1 -> BotKind.Generic
    2 -> BotKind.Incoming
    3 -> BotKind.Outgoing
    4 -> BotKind.Embedded
    else -> BotKind.Unknown
}

// GET users, users/{id}, users/me and partial realm_user events share these fields. Never use
// this display fallback for permissions, bot storage, ownership or the bot-only DM exemption.
internal fun displayKind(id: Long, flag: Boolean?, type: Int?, owner: Long?, system: Boolean, joined: String): AccountKind? {
    if (id <= 0 || joined.isPlaceholderDate()) return null
    val metadata = system || type != null && type > 0 || owner != null && owner > 0 && owner != id
    return when {
        flag == true -> AccountKind.Bot
        flag == false && metadata -> AccountKind.Conflict
        flag == false -> AccountKind.Human
        metadata -> AccountKind.Bot
        else -> null
    }
}

internal fun userRole(role: Int, bot: Boolean) = if (bot) UserRole.Bot else when (role) {
    100 -> UserRole.Owner
    200 -> UserRole.Administrator
    300 -> UserRole.Moderator
    400 -> UserRole.Member
    600 -> UserRole.Guest
    else -> UserRole.Unknown
}

@Serializable internal data class Members(val members: List<User>)
@Serializable internal data class Subscriptions(val subscriptions: List<Stream>)
internal fun retention(days: Int?): MessageRetention? = when {
    days == null -> MessageRetention.Inherit
    days == -1 -> MessageRetention.Forever
    days > 0 -> MessageRetention.Days(days)
    else -> null
}

@Serializable internal data class Stream(
    @SerialName("stream_id") val id: Long,
    val name: String,
    @SerialName("invite_only") val private: Boolean = false,
    val description: String = "",
    @SerialName("is_web_public") val webPublic: Boolean = false,
    @SerialName("is_default") val isDefault: Boolean? = null,
    @SerialName("default_push_notifications") val defaultPush: Boolean? = null,
    @SerialName("default_code_block_language") val codeTag: String? = null,
    // Explicit null means inherit; zero is invalid on the wire and marks an omitted field.
    @SerialName("message_retention_days") val retentionDays: Int? = 0,
    @SerialName("history_public_to_subscribers") val sharedHistory: Boolean = !private,
    @SerialName("is_archived") val archived: Boolean = false,
    @SerialName("topics_policy") val policy: String = "inherit",
    @SerialName("folder_id") val folder: Long? = null,
    @SerialName("pin_to_top") val pinned: Boolean = false,
    @SerialName("is_recently_active") val recentlyActive: Boolean? = null,
    @SerialName("web_left_sidebar_topics_order") val topicOrder: Int? = null,
    @SerialName("is_muted") val muted: Boolean = false,
    val color: String = "",
    @SerialName("desktop_notifications") val desktop: Boolean? = null,
    @SerialName("audible_notifications") val sound: Boolean? = null,
    @SerialName("push_notifications") val push: Boolean? = null,
    @SerialName("email_notifications") val email: Boolean? = null,
    @SerialName("wildcard_mentions_notify") val wildcard: Boolean? = null,
    @SerialName("can_add_subscribers_group") val add: JsonElement? = null,
    @SerialName("can_remove_subscribers_group") val remove: JsonElement? = null,
    @SerialName("can_administer_channel_group") val administer: JsonElement? = null,
    @SerialName("can_subscribe_group") val subscribe: JsonElement? = null,
    @SerialName("can_delete_any_message_group") val deleteAny: JsonElement? = null,
    @SerialName("can_delete_own_message_group") val deleteOwn: JsonElement? = null,
    @SerialName("can_move_messages_within_channel_group") val moveWithin: JsonElement? = null,
    @SerialName("can_move_messages_out_of_channel_group") val moveAcross: JsonElement? = null,
    @SerialName("can_resolve_topics_group") val resolve: JsonElement? = null,
    @SerialName("can_send_message_group") val post: JsonElement? = null,
    @SerialName("can_create_topic_group") val createTopic: JsonElement? = null,
    @SerialName("stream_post_policy") val legacyPost: Int? = null,
    @SerialName("rendered_description") val renderedDescription: String = "",
    @SerialName("subscriber_count") val subscriberCount: Int? = null,
    @SerialName("stream_weekly_traffic") val weeklyTraffic: Int? = null,
) {
    fun channel() = Channel(id, name, private)
    private val topics get() = when (policy) {
        "allow_empty_topic" -> TopicPolicy.AllowEmpty
        "disable_empty_topic" -> TopicPolicy.RequireName
        "empty_topic_only" -> TopicPolicy.GeneralOnly
        else -> TopicPolicy.Inherit
    }
    fun info() = ChannelInfo(channel(), description, webPublic, sharedHistory, topics, folder, defaultPush,
        SubscriberPermissions(add?.permission(), remove?.permission(), administer?.permission(), subscribe?.permission()), retention(retentionDays),
        DeleteGroups(deleteAny?.permission(), deleteOwn?.permission()),
        MoveGroups(moveWithin?.permission(), moveAcross?.permission(), resolve?.permission()), post?.permission(), createTopic?.permission(),
        legacyPost.takeIf { post == null }, codeTag, renderedDescription, subscriberCount?.takeIf { it >= 0 }, isDefault,
        weeklyTraffic?.takeIf { it >= 0 })
    fun subscription() = Subscription(channel(), ChannelOptions(pinned, muted, color, buildMap {
        desktop?.let { put(ChannelAlert.Desktop, it) }
        sound?.let { put(ChannelAlert.Sound, it) }
        push?.let { put(ChannelAlert.Push, it) }
        email?.let { put(ChannelAlert.Email, it) }
        wildcard?.let { put(ChannelAlert.Wildcard, it) }
    }, Setting.TopicOrder.entries.find { it.code == topicOrder }), topics, folder,
        PostingRules(post?.permission(), createTopic?.permission(), legacyPost.takeIf { post == null }), codeTag.orEmpty(), recentlyActive)
}

@Serializable internal data class Topics(val topics: List<Subject>)
@Serializable internal data class Subject(val name: String, @SerialName("max_id") val maxId: Long)
@Serializable internal data class SelectedMessages(val result: String, val messages: List<WireMessage>,
    @SerialName("ignored_parameters_unsupported") val ignored: List<String> = emptyList())
@Serializable internal data class Messages(
    val messages: List<WireMessage>,
    @SerialName("found_oldest") val oldest: Boolean,
    @SerialName("found_newest") val newest: Boolean? = null,
    val anchor: Long? = null,
    @SerialName("history_limited") val historyLimited: Boolean = false,
) {
    fun page(me: Person, searching: Boolean = false) = Page(messages.map { it.message(me, searching) }, oldest,
        newest ?: messages.isNotEmpty(), anchor, historyLimited)
}

@Serializable internal data class DirectDeletionPage(
    val result: String,
    val messages: List<WireMessage>,
    @SerialName("found_oldest") val oldest: Boolean,
    @SerialName("found_newest") val newest: Boolean,
    @SerialName("history_limited") val historyLimited: Boolean,
    val anchor: Long? = null,
    @SerialName("ignored_parameters_unsupported") private val ignored: List<String> = emptyList(),
) {
    fun page(chat: Conversation.Direct, me: Person): Page {
        if (result != "success" || ignored.any { it != "allow_empty_topic_name" }) throw ChatFailure(Problem.Server)
        // Check before Direct.of drops self and duplicates, which can disguise an unrelated audience.
        val expected = chat.people.mapTo(mutableSetOf()) { it.id } + me.id
        for (row in messages) {
            val recipients = row.recipient as? JsonArray ?: throw ChatFailure(Problem.Server)
            val ids = recipients.map { person ->
                ((person as? JsonObject)?.get("id") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            }
            if (row.type != "private" || row.streamId != null || row.senderId !in expected ||
                ids.size != expected.size || ids.toSet() != expected) throw ChatFailure(Problem.Server)
        }
        return Messages(messages, oldest, newest, anchor, historyLimited).page(me)
    }
}

@Serializable
internal data class WireMessage(
    val id: Long,
    val type: String,
    val content: String,
    val timestamp: Long,
    val subject: String = "",
    val flags: List<String> = emptyList(),
    val reactions: List<WireReaction> = emptyList(),
    val submessages: List<JsonObject> = emptyList(),
    @SerialName("last_edit_timestamp") val lastEdit: Long? = null,
    @SerialName("last_moved_timestamp") val lastMoved: Long? = null,
    @SerialName("stream_id") val streamId: Long? = null,
    @SerialName("sender_id") val senderId: Long,
    @SerialName("sender_full_name") val senderName: String,
    @SerialName("display_recipient") val recipient: JsonElement,
    @SerialName("match_content") val matchContent: String? = null,
    @SerialName("match_subject") val matchSubject: String? = null,
    @SerialName("topic_links") val topicLinks: JsonElement? = null,
    @SerialName("subject_links") val subjectLinks: JsonElement? = null,
    @SerialName("is_me_message") val action: Boolean = false,
    @SerialName("avatar_url") val avatar: String? = null,
    @SerialName("content_type") val contentType: String? = null,
) {
    fun conversation(me: Person): Conversation = when (type) {
        "stream" -> Conversation.Thread(Channel(requireNotNull(streamId), recipient.jsonPrimitive.content), subject)
        "private" -> Conversation.Direct.of(recipient.jsonArray.map {
            val row = it.jsonObject
            Person(row.getValue("id").jsonPrimitive.long, row.getValue("full_name").jsonPrimitive.content)
        }, me)
        else -> throw ChatFailure(Problem.Server)
    }

    fun message(me: Person, searching: Boolean = false): Message {
        return Message(id, Person(senderId, senderName), conversation(me), timestamp, content, "read" !in flags,
            starred = "starred" in flags, reactions = reactions.map(WireReaction::reaction), edited = lastEdit != null,
            mentioned = "mentioned" in flags, alerted = "has_alert_word" in flags, collapsed = "collapsed" in flags,
            wildcardMentioned = flags.any { it in wildcardFlags },
            previewsHidden = "hide_link_previews" in flags, widget = widget(), moved = lastMoved != null,
            action = action, avatar = avatar,
            topicUrls = if (type == "stream") topicUrls(subject, topicLinks ?: subjectLinks) else emptyList(),
            match = if (searching && (matchContent != null || matchSubject != null)) SearchMatch(matchContent, matchSubject) else null)
    }
}

internal fun topicUrls(subject: String, data: JsonElement?): List<TopicUrl> {
    val links = data as? JsonArray ?: return emptyList()
    fun JsonElement?.string() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    return links.mapNotNull { item ->
        if (item is JsonObject) {
            val label = item["text"].string() ?: return@mapNotNull null
            item["url"].string()?.let { TopicUrl.parse(subject, label, it) }
        } else item.string()?.let { TopicUrl.parse(subject, null, it) }
    }.distinctBy { it.url }
}

@Serializable internal data class AlertList(@SerialName("alert_words") val words: List<String>)

@Serializable internal data class WireReaction(
    @SerialName("emoji_name") val name: String,
    @SerialName("emoji_code") val code: String,
    @SerialName("reaction_type") val type: String,
    @SerialName("user_id") val userId: Long,
) {
    fun reaction() = Reaction(Emoji(name, code, type), userId)
}

private fun Conversation.Direct.ids() = JsonArray(people.map { JsonPrimitive(it.id) })

internal fun Feed.narrow(me: Person, level: Int = 0) = buildJsonArray {
    // Before registration the level is unknown. Use modern names until the queue reports one.
    if (this@narrow is Feed.Results && level > 0 && query.issue(level) != null) throw ChatFailure(Problem.Forbidden)
    fun term(operator: String, operand: JsonElement, negated: Boolean = false) = add(buildJsonObject {
        val name = when {
            operator == "dm" && level in 1..176 -> "pm-with"
            operator == "channel" && level in 1..249 -> "stream"
            operator == "channels" && level in 1..249 -> "streams"
            else -> operator
        }
        put("operator", name)
        when {
            operator == "id" && level in 1..193 -> put("operand", operand.jsonPrimitive.content)
            operator == "is" && operand == JsonPrimitive("dm") && level in 1..176 -> put("operand", "private")
            else -> put("operand", operand)
        }
        if (negated) put("negated", true)
    })
    when (this@narrow) {
        Feed.Recent -> Unit
        Feed.Directs -> term("is", JsonPrimitive("dm"))
        is Feed.ChannelHistory -> term("channel", JsonPrimitive(channel.id))
        is Feed.Results -> query.terms.forEach { filter ->
            val operand = filter.operand
            val value = when (filter.operator) {
                "channel", "id", "with" -> operand.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(operand)
                "sender", "mentions", "dm-including" -> when {
                    operand == "me" -> JsonPrimitive(me.id)
                    else -> operand.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(operand)
                }
                "dm" -> {
                    val ids = operand.split(',').map { if (it == "me") me.id else it.toLongOrNull() }
                    if (ids.all { it != null }) JsonArray(ids.map { JsonPrimitive(it) }) else JsonPrimitive(operand)
                }
                else -> JsonPrimitive(operand)
            }
            term(filter.operator, value, filter.negated)
        }
        is Feed.Chat -> when (val chat = conversation) {
            is Conversation.Direct -> term("dm", chat.ids())
            is Conversation.Thread -> {
                term("channel", JsonPrimitive(chat.channel.id))
                term("topic", JsonPrimitive(chat.topic))
            }
        }
    }
}

internal fun Conversation.destination(): Map<String, String> = when (this) {
    is Conversation.Direct -> mapOf("type" to "direct", "to" to ids().toString())
    is Conversation.Thread -> mapOf("type" to "channel", "to" to channel.id.toString(), "topic" to topic)
}
