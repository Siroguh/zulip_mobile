package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

/** A partial batch could undo a later edit or resurrect a deleted message. Fall back
 * to the snapshot for the whole batch if even one history operation is unknown. */
internal fun List<JsonObject>.messageUpdates(me: Person): Change.MessageUpdates? {
    val changes = mutableListOf<MessageUpdate>()
    for (event in this) {
        val type = event.string("type")
        if (type == "submessage") return null
        if (type !in listOf("message", "reaction", "update_message_flags", "update_message", "delete_message")) continue
        val update = try { event.update(me) } catch (_: IllegalArgumentException) { null }
            catch (_: IllegalStateException) { null } catch (_: NoSuchElementException) { null } catch (_: ChatFailure) { null }
        changes += update ?: return null
    }
    return if (changes.isEmpty()) null else Change.MessageUpdates(changes)
}

private fun JsonObject.update(me: Person): MessageUpdate? {
    if (string("type") == "update_message") return edit()
    if (string("type") == "delete_message") {
        if (containsKey("message_ids") == containsKey("message_id")) return null
        val ids = if ("message_ids" in this) messageIds() ?: return null else setOf(positive("message_id") ?: return null)
        return MessageUpdate.Delete(ids)
    }
    if (string("type") == "message") {
        val data = this["message"] as? JsonObject ?: return null
        val wire = json.decodeFromJsonElement<WireMessage>(data)
        // A missing subject is not proof that this is a general chat message.
        if (wire.type == "stream" && ((data["subject"] as? JsonPrimitive)?.isString != true || (wire.streamId ?: 0) <= 0)) return null
        if (wire.contentType != "text/html" || wire.id <= 0 || wire.senderId <= 0) return null
        val flags = json.decodeFromJsonElement<List<String>>(this["flags"] ?: return null)
        return MessageUpdate.New(wire.copy(flags = flags).message(me), string("local_message_id").takeIf { wire.senderId == me.id })
    }
    val added = when (string("op")) { "add" -> true; "remove" -> false; else -> return null }
    if (string("type") == "reaction") {
        val reaction = json.decodeFromJsonElement<WireReaction>(this).reaction()
        val id = number("message_id")?.takeIf { it > 0 } ?: return null
        return MessageUpdate.React(id, reaction, added)
    }
    val flag = when (string("flag")) {
        "read" -> MessageUpdate.Flag.Read
        "starred" -> MessageUpdate.Flag.Starred
        "collapsed" -> MessageUpdate.Flag.Collapsed
        "hide_link_previews" -> MessageUpdate.Flag.HidePreviews
        else -> return null
    }
    val ids = json.decodeFromJsonElement<Set<Long>>(this["messages"] ?: return null)
    val all = (this["all"] as? JsonPrimitive)?.booleanOrNull ?: false
    if (all && (flag != MessageUpdate.Flag.Read || !added || ids.isNotEmpty()) || !all && ids.isEmpty()) return null
    return MessageUpdate.Flags(ids, flag, added, all)
}

private fun JsonElement.positive() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
private fun JsonObject.positive(key: String) = this[key]?.positive()
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.messageIds(): Set<Long>? {
    val values = this["message_ids"] as? JsonArray ?: return null
    val ids = values.mapTo(mutableSetOf()) { it.positive() ?: return null }
    return ids.takeIf { it.isNotEmpty() && it.size == values.size }
}

private fun JsonObject.edit(): MessageUpdate.Edit? {
    val id = positive("message_id") ?: return null
    val ids = messageIds()?.takeIf { id in it } ?: return null
    val flags = (this["flags"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { f -> f.isString }?.content ?: return null }
        ?: return null
    val personal = MessageFlags("read" !in flags, "starred" in flags, "mentioned" in flags, flags.any { it in wildcardFlags },
        "has_alert_word" in flags, "collapsed" in flags, "hide_link_previews" in flags)
    // Before feature level 114 the absence of user_id identified preview-only updates.
    val rendering = if ("rendering_only" in this) bool("rendering_only") ?: return null else "user_id" !in this
    val html = text("rendered_content")
    if (html == null && (rendering || "content" in this || "rendered_content" in this || "is_me_message" in this)) return null
    val action = if (!rendering && html != null) bool("is_me_message") ?: return null else null
    val move = if ("new_stream_id" in this || "subject" in this) {
        if (rendering) return null
        val source = positive("stream_id") ?: return null
        val original = text("orig_subject") ?: return null
        val target = if ("new_stream_id" in this) positive("new_stream_id") ?: return null else source
        val topic = if ("subject" in this) text("subject") ?: return null else original
        val links = if ("subject" in this) topicUrls(topic, this["topic_links"] ?: this["subject_links"]) else null
        MessageMoveUpdate(ids, source, original, target, topic, links)
    } else {
        if (html == null || ids.size != 1 || "orig_subject" in this || "propagate_mode" in this) return null
        null
    }
    return MessageUpdate.Edit(id, personal, html, action, rendering, move)
}
