package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import java.util.TreeSet

internal fun JsonObject.ids(name: String) = (get(name) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }
private fun JsonObject.flag(name: String) = (get(name) as? JsonPrimitive)?.booleanOrNull == true
private fun JsonArray.mentions() = any { (it as? JsonPrimitive)?.content in mentionFlags }
internal val wildcardFlags = setOf("wildcard_mentioned", "stream_wildcard_mentioned", "topic_wildcard_mentioned")
private val mentionFlags = wildcardFlags + "mentioned"

/** A queue can repeat flags, remove an inaccessible message, or add and remove the same star in one batch. */
internal fun MutableSet<Long>.updateStars(batch: List<JsonObject>): Change.StarCount? {
    val previous = size
    for (event in batch) when (event.string("type")) {
        "message" -> if (JsonPrimitive("starred") in (event["flags"] as? JsonArray).orEmpty()) {
            (event["message"] as? JsonObject)?.number("id")?.let(::add)
        }
        "update_message" -> {
            val id = event.number("message_id") ?: continue
            val flags = event["flags"] as? JsonArray ?: continue
            if (JsonPrimitive("starred") in flags) add(id) else remove(id)
        }
        "delete_message" -> {
            event.number("message_id")?.let(::remove)
            event.ids("message_ids").forEach(::remove)
        }
        "update_message_flags" -> if (event.string("flag") == "starred") {
            when (event.string("op") ?: event.string("operation")) {
                "add" -> addAll(event.ids("messages"))
                "remove" -> event.ids("messages").forEach(::remove)
            }
        }
    }
    return if (size == previous) null else Change.StarCount(size)
}

/** One mutable index per event queue. Publish only immutable per-conversation summaries. */
internal class UnreadIndex(private val me: Person, initial: JsonObject) {
    private class Bucket(var chat: Conversation) {
        var revision: UnreadRevision? = null
        val ids = TreeSet<Long>()
        val mentions = mutableSetOf<Long>()
    }
    private val byId = mutableMapOf<Long, Bucket>()
    private val buckets = mutableMapOf<String, Bucket>()
    private var incomplete = initial.flag("old_unreads_missing")

    init {
        val mentions = initial.ids("mentions").toSet()
        for (kind in listOf("streams", "pms", "huddles")) {
            for (item in (initial[kind] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                val chat = when (kind) {
                    "streams" -> thread(item.number("stream_id"), item.string("topic"))
                    "pms" -> (item.number("other_user_id") ?: item.number("sender_id"))?.let { direct(listOf(it)) }
                    else -> item.string("user_ids_string")?.split(',')?.map { it.trim().toLongOrNull() }?.let {
                        if (null in it || me.id !in it) null else direct(it.filterNotNull())
                    }
                }
                for (id in item.ids("unread_message_ids")) add(id, chat, id in mentions)
            }
        }
    }

    private fun thread(channel: Long?, topic: String?) = if (channel == null || topic == null) null
        else Conversation.Thread(Channel(channel, "#$channel"), topic)

    private fun direct(ids: List<Long>) = Conversation.Direct.of(ids.map { Person(it, "#$it") }.ifEmpty { listOf(me) }, me)

    private fun recipients(values: JsonArray, includesSelf: Boolean): Conversation.Direct? {
        val ids = values.map { value ->
            if (includesSelf) (value as? JsonObject)?.number("id") ?: return null
            else (value as? JsonPrimitive)?.longOrNull ?: return null
        }
        if (ids.any { it <= 0 } || includesSelf && me.id !in ids) return null
        return direct(ids)
    }

    private fun remove(id: Long) {
        val bucket = byId.remove(id) ?: return
        bucket.ids.remove(id)
        bucket.mentions.remove(id)
        if (bucket.ids.isEmpty()) buckets.remove(bucket.chat.key) else bucket.revision = null
    }

    private fun add(id: Long, chat: Conversation?, mentioned: Boolean) {
        if (chat == null) {
            incomplete = true
            return
        }
        remove(id)
        val bucket = buckets.getOrPut(chat.key) { Bucket(chat) }
        bucket.revision = null
        if (bucket.ids.isEmpty() || id > bucket.ids.last()) bucket.chat = chat
        bucket.ids.add(id)
        if (mentioned) bucket.mentions.add(id)
        byId[id] = bucket
    }

    fun snapshot() = Change.Unreads(buckets.values.map { bucket ->
        val revision = bucket.revision ?: UnreadRevision(bucket.ids, bucket.mentions).also { bucket.revision = it }
        revision.row(bucket.chat)
    }.sortedByDescending { it.last }, incomplete)

    fun apply(batch: List<JsonObject>): Change.Unreads? {
        var changed = false
        for (event in batch) {
            when (event.string("type")) {
                "message" -> {
                    val message = event["message"] as? JsonObject ?: continue
                    val flags = event["flags"] as? JsonArray ?: continue
                    val id = message.number("id") ?: continue
                    if (JsonPrimitive("read") in flags) continue
                    val chat = when (message.string("type")) {
                        "stream" -> thread(message.number("stream_id"), message.string("subject"))
                        "private" -> (message["display_recipient"] as? JsonArray)?.let { recipients(it, includesSelf = true) }
                        else -> null
                    }
                    add(id, chat, flags.mentions())
                }
                "delete_message" -> {
                    event.ids("message_ids").forEach(::remove)
                    event.number("message_id")?.let(::remove)
                }
                "update_message_flags" -> {
                    if (event.string("flag") != "read") continue
                    when (event.string("op") ?: event.string("operation")) {
                        "add" -> if (event.flag("all")) {
                            byId.clear()
                            buckets.clear()
                            incomplete = false
                        } else event.ids("messages").forEach(::remove)
                        "remove" -> {
                            val details = event["message_details"] as? JsonObject
                            for (id in event.ids("messages")) {
                                val detail = details?.get(id.toString()) as? JsonObject
                                val chat = when (detail?.string("type")) {
                                    "stream" -> thread(detail.number("stream_id"), detail.string("topic"))
                                    "private" -> (detail["user_ids"] as? JsonArray)?.let { recipients(it, includesSelf = false) }
                                    else -> null
                                }
                                add(id, chat, detail?.flag("mentioned") == true)
                            }
                        }
                    }
                }
                "update_message" -> {
                    val edited = event.number("message_id") ?: continue
                    if ("subject" in event || "new_stream_id" in event) {
                        for (id in event.ids("message_ids").ifEmpty { listOf(edited) }) {
                            val bucket = byId[id] ?: continue
                            val old = bucket.chat as? Conversation.Thread ?: continue
                            val chat = thread(event.number("new_stream_id") ?: old.channel.id, event.string("subject") ?: old.topic)
                            add(id, chat, id in bucket.mentions)
                        }
                    }
                    val flags = event["flags"] as? JsonArray
                    val bucket = byId[edited]
                    if (flags != null && bucket != null) {
                        if (JsonPrimitive("read") in flags) remove(edited)
                        else if (flags.mentions() != (edited in bucket.mentions)) {
                            if (edited in bucket.mentions) bucket.mentions.remove(edited) else bucket.mentions.add(edited)
                            bucket.revision = null
                        }
                    }
                }
                else -> continue
            }
            changed = true
        }
        return if (changed) snapshot() else null
    }
}
