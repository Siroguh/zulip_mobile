package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

/** A partial batch could undo a later edit or resurrect a deleted message. Fall back
 * to the snapshot for the whole batch if even one history operation is unknown. */
internal fun List<JsonObject>.messageUpdates(me: Person): Change.MessageUpdates? {
    val changes = mutableListOf<MessageUpdate>()
    for (event in this) {
        val type = event.string("type")
        if (type in listOf("update_message", "delete_message", "submessage")) return null
        if (type !in listOf("message", "reaction", "update_message_flags")) continue
        val update = try { event.update(me) } catch (_: IllegalArgumentException) { null }
            catch (_: IllegalStateException) { null } catch (_: NoSuchElementException) { null } catch (_: ChatFailure) { null }
        changes += update ?: return null
    }
    return if (changes.isEmpty()) null else Change.MessageUpdates(changes)
}

private fun JsonObject.update(me: Person): MessageUpdate? {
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
