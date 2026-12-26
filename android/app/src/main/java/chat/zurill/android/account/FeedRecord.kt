package chat.zurill.android.account

import chat.zurill.core.*
import org.json.JSONArray
import org.json.JSONObject

/** Local format. Keep the whole record optional: unknown options must never
 * silently turn a filtered view into a broader search. */
internal object FeedRecord {
    private const val maxBytes = 64 * 1024

    fun encode(place: FeedPlace): ByteArray? {
        val at = place.at
        val data = JSONObject().put("version", 1).put("tab", at.tab.name).put("channel", at.channel)
            .put("message", at.message).put("window", place.window)
        place.position?.let { data.put("index", it.index).put("offset", it.offset).put("key", it.conversation) }
        when (val view = place.view) {
            is FeedView.Recent -> with(view.filter) {
                data.put("view", "recent").put("query", query).put("topics", topics.name)
                    .put("direct", includeDirect).put("unread", unread).put("participated", participated)
                folder?.let { data.put("folder", it.id ?: 0L) }
            }
            is FeedView.Direct -> data.put("view", "direct").put("query", view.query)
            is FeedView.Channels -> data.put("view", "channels").put("query", view.filter.query)
                .put("folders", JSONArray(view.filter.foldedFolders))
                .put("revealedInactive", JSONArray(view.filter.revealedInactive))
            is FeedView.Topics -> data.put("view", "topics").put("query", view.filter.query)
                .put("topics", view.filter.view.name).put("status", view.filter.status.name)
            is FeedView.Inbox -> with(view.filter) {
                data.put("view", "inbox").put("query", query).put("topics", topics.name)
                    .put("folders", JSONArray(foldedFolders)).put("channels", JSONArray(foldedChannels))
            }
            is FeedView.Results -> {
                data.put("view", "results").put("query", view.text).put("scoped", view.scoped)
                view.audience?.let { data.put("audience", JSONArray(it)) }
            }
            FeedView.Thread -> data.put("view", "thread")
            FeedView.Timeline -> data.put("view", "timeline")
        }
        return data.toString().toByteArray().takeIf { it.size <= maxBytes }
    }

    fun decode(bytes: ByteArray): FeedPlace {
        require(bytes.size <= maxBytes)
        val data = JSONObject(String(bytes, Charsets.UTF_8))
        require(data.getInt("version") == 1)
        fun id(name: String) = if (data.has(name)) data.getLong(name).also { require(it > 0) } else null
        fun ids(name: String, minimum: Long = 1): Set<Long> {
            val array = data.getJSONArray(name)
            return buildSet { repeat(array.length()) { require(add(array.getLong(it).also { n -> require(n >= minimum) })) } }
        }
        fun query() = data.getString("query")
        val at = ReadingPlace(Tab.valueOf(data.getString("tab")), id("channel"), id("message"))
        val window = data.getInt("window").also { require(it in 1..999) }
        val position = if (!data.has("index")) null else BrowserPosition(data.getInt("index"), data.getInt("offset"),
            data.opt("key") as? String).also { require(it.index in 0..1_000_000 && it.offset in 0..10_000_000) }
        val view = when (data.getString("view")) {
            "recent" -> {
                val folder = if (data.has("folder")) RecentFolder(data.getLong("folder").also { require(it >= 0) }.takeIf { it != 0L }) else null
                FeedView.Recent(RecentFilter(RecentTopics.valueOf(data.getString("topics")), folder,
                    data.getBoolean("direct"), data.getBoolean("unread"), data.getBoolean("participated"), query()))
            }
            "direct" -> FeedView.Direct(query())
            "channels" -> FeedView.Channels(ChannelFilter(query(), ids("folders"),
                if (data.has("revealedInactive")) ids("revealedInactive", minimum = -1) else emptySet()))
            "topics" -> FeedView.Topics(TopicFilter(TopicView.valueOf(data.getString("topics")),
                TopicStatus.valueOf(data.getString("status")), query()))
            "inbox" -> FeedView.Inbox(InboxFilter(RecentTopics.valueOf(data.getString("topics")), query(), ids("channels"), ids("folders")))
            "results" -> FeedView.Results(query(), data.getBoolean("scoped"), if (data.has("audience")) ids("audience") else null)
            "thread" -> FeedView.Thread
            "timeline" -> FeedView.Timeline
            else -> error("Unknown reading view")
        }
        if (view == FeedView.Timeline) require((at.tab == Tab.Channels) == (at.channel != null))
        if (view == FeedView.Thread || at.message != null || view is FeedView.Results && view.scoped)
            require(at.message != null && !position?.conversation.isNullOrEmpty())
        return FeedPlace(at, view, position, window)
    }
}
