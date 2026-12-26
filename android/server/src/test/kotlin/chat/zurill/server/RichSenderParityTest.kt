package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RichSenderParityTest {
    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readText()
    private val host = "team.example.org"
    private val thread = Conversation.Thread(Channel(20, "design"), "Drafts")
    private val members = json.decodeFromString<Members>(fixture("members.json")).members
    private val human = members.single { it.id == 2L && it.accountKind == AccountKind.Human }
    private val bot = members.single { it.id == 7L && it.accountKind == AccountKind.Bot }
    private val me = json.decodeFromString<User>(fixture("profile.json")).person()
    private val senders = listOf(human.person(), bot.person(), me)
    private val direct = Conversation.Direct.of(senders, me)
    private val html = fixture("rich-sender.html").trim()

    private fun content(revision: Int, highlight: Boolean = false): String {
        val body = html.replace("v1", "v$revision")
        return if (highlight) body.replace("sketch", """<span class="highlight">sketch</span>""") else body
    }

    private fun flags(sender: Person) = buildJsonArray { if (sender == me) add("read") }

    private fun JsonObjectBuilder.message(index: Int, chat: Conversation) {
        val sender = senders[index]
        put("id", 101 + index)
        put("sender_id", sender.id)
        put("sender_full_name", sender.name)
        put("timestamp", 1782000000 + index)
        put("content_type", "text/html")
        put("content", content(1))
        when (chat) {
            is Conversation.Thread -> {
                put("type", "stream")
                put("stream_id", chat.channel.id)
                put("display_recipient", chat.channel.name)
                put("subject", chat.topic)
            }
            is Conversation.Direct -> {
                put("type", "private")
                putJsonArray("display_recipient") {
                    for (person in senders) addJsonObject {
                        put("id", person.id)
                        put("full_name", person.name)
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.match(revision: Int, chat: Conversation) {
        put("match_content", content(revision, highlight = true))
        put("match_subject", (chat as? Conversation.Thread)?.topic.orEmpty())
    }

    private fun events(revision: Int) = senders.mapIndexed { index, sender ->
        buildJsonObject {
            put("id", (revision - 1) * senders.size + index + 1)
            put("flags", flags(sender))
            if (revision == 1) {
                put("type", "message")
                putJsonObject("message") { message(index, thread) }
                if (sender == me) put("local_message_id", "local-103")
            } else {
                put("type", "update_message")
                put("message_id", 101 + index)
                putJsonArray("message_ids") { add(101 + index) }
                put("user_id", sender.id)
                put("rendering_only", false)
                put("is_me_message", false)
                put("rendered_content", content(revision))
            }
        }
    }

    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())

    private fun withClient(test: suspend MockWebServer.(ChatClient) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("profile.json"))
            val account = Account.create(host, "alex@example.org", "test-key")
            server.test(Zulip().connect(account, server.url("/").toString().dropLast(1)))
        }
    }

    private fun checkRows(state: Workspace, chat: Conversation, revision: Int) {
        val rows = state.transcriptMessages()
        val search = state.screen is Screen.Results
        assertEquals(listOf(101L, 102L, 103L), rows.map { it.id })
        assertEquals(senders, rows.map { it.sender })
        val blocks = rows.first().body.liveBlocks(host)
        for (row in rows) {
            assertEquals(chat.key, row.conversation.key)
            assertEquals(row.sender != me, row.unread)
            assertEquals(content(revision), row.html)
            assertEquals(if (search) content(revision, highlight = true) else null, row.match?.content)
            assertEquals("sender ${row.sender.id}", blocks, row.body.liveBlocks(host))
            assertEquals(rows.first().body.previewRuns, row.body.previewRuns)
        }

        // Equality alone would also pass if all senders fell back to plain text.
        val spans = blocks.filterIsInstance<Block.Paragraph>().flatMap { it.spans }
        assertEquals(Run("sketch", bold = true, highlight = search), spans.first())
        val equations = spans.mapNotNull { it.math }
        assertEquals(2, equations.size)
        assertTrue(equations.first().layout is MathNode.Fraction)
        assertFalse(equations.first().display)
        assertEquals(MathExpression("""\left(\frac{x}{y}\right)""", true, null), equations.last())
        val code = blocks.filterIsInstance<Block.Code>()
        assertEquals(Block.Code("python", "sketch()", listOf(CodeSpan(0, 6, Syntax.Function, match = search))), code.first())
        val (table, native) = blocks.filterIsInstance<Block.Table>()
        assertEquals(listOf(TableAlignment.Right), table.alignments)
        assertEquals("v$revision", table.rows.last().single().spans.single().text)
        assertEquals(Run("sketch", highlight = search), native.rows.last().first().spans.single())
        assertEquals("v$revision", native.rows.last().last().spans.single().text)
        assertEquals(listOf(null, native, native), code.map { it.pipeTable() })
        val gif = "/user_uploads/7/ab/sketch.gif"
        val wave = "/user_uploads/7/ab/wave.gif"
        assertEquals(listOf("/user_uploads/7/ab/v$revision.svg", gif, wave),
            blocks.filterIsInstance<Block.ImagePreview>().map { it.image.original })
        val target = spans.single { it.text == "https://$host$wave" }.href
        assertEquals(wave, uploadLink(requireNotNull(target), host)?.url)
        val link = spans.filter { it.href == "https://$host$gif" }
        assertEquals("https://$host$gif", link.joinToString("") { it.text })
        assertEquals(if (search) listOf("sketch") else emptyList<String>(), link.filter { it.highlight }.map { it.text })
    }

    @Test fun `human bot and self retain rich bodies in history feeds and keyword searches`() = withClient { client ->
        suspend fun page(screen: Screen, chat: Conversation = thread) {
            val state = Workspace(screen = screen, subscriptions = mapOf(thread.channel.id to Subscription(thread.channel)))
            reply(buildJsonObject {
                put("result", "success")
                put("found_oldest", true)
                put("found_newest", true)
                putJsonArray("messages") {
                    for ((index, sender) in senders.withIndex()) addJsonObject {
                        message(index, chat)
                        put("flags", flags(sender))
                        if (screen is Screen.Results) match(1, chat)
                    }
                }
            }.toString())
            val page = client.messages(requireNotNull(state.feed))
            checkRows(state.copy(messages = page.messages, loading = false), chat, 1)
        }
        page(Screen.Home(Tab.Recent))
        page(Screen.Thread(thread))
        page(Screen.Timeline(thread.channel))
        page(Screen.Timeline())
        page(Screen.Thread(direct), direct)
        page(Screen.Timeline(direct = true), direct)
        page(Screen.Results(Search("sketch")))
        page(Screen.Results(Search("sketch", direct)), direct)
    }

    @Test fun `topic renders arrivals and replaces cached bodies on edits`() = live(Action.Open(thread), Screen.Thread(thread))

    @Test fun `channel feed renders arrivals and replaces cached bodies on edits`() =
        live(Action.OpenFeed(thread.channel), Screen.Timeline(thread.channel))

    @Test fun `live search restores highlights and rich bodies after arrivals and edits`() =
        live(Action.Find("sketch"), Screen.Results(Search("sketch")))

    private fun live(action: Action, screen: Screen) = withClient { serverClient ->
        val batches = MutableSharedFlow<Set<Change>>()
        val client = object : ChatClient by serverClient {
            override fun changes() = batches
            // Only events can supply these rows. Search membership still goes through matches_narrow.
            override suspend fun messages(feed: Feed, position: Position, limit: Int) = Page(emptyList(), oldest = true)
        }
        withTimeout(10_000) {
            val store = WorkspaceStore(client, this)
            val sync = store.startRefreshing()
            try {
                batches.subscriptionCount.first { it > 0 }
                batches.emit(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(listOf(Subscription(thread.channel)))))
                store.state.first { it.mutesLoaded && !it.loading }
                store.dispatch(action)
                assertEquals(screen, store.state.first { !it.loading }.screen)

                for (revision in 1..2) {
                    val updates = requireNotNull(events(revision).messageUpdates(client.me))
                    if (revision == 1) assertEquals(listOf(null, null, "local-103"),
                        updates.items.filterIsInstance<MessageUpdate.New>().map { it.localId })
                    if (screen is Screen.Results) reply(buildJsonObject {
                        put("result", "success")
                        putJsonObject("messages") {
                            for (index in senders.indices) putJsonObject((101 + index).toString()) { match(revision, thread) }
                        }
                    }.toString())
                    batches.emit(setOf(Change.History, updates))
                    val state = store.state.first { state ->
                        state.messages.isNotEmpty() && state.messages.all {
                            it.edited == (revision == 2) && (screen !is Screen.Results || it.match != null)
                        }
                    }
                    checkRows(state, thread, revision)
                }
            } finally {
                sync.cancelAndJoin()
            }
        }
    }
}
