package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class MessageRenderingTest {
    private val chat = Conversation.Thread(Channel(10, "design"), "Layout")
    private val row = Message(10, Person(1, "Alex"), chat, 1, "<p><strong>Heading</strong></p>", true)

    @Test fun `preview updates retain action status and a deletion settles outstanding reads and stars`() {
        val action = row.copy(action = true, avatar = "/avatar", previewsHidden = true)
        val preview = MessageUpdate.Edit(row.id, MessageFlags(action), "<p>Preview</p>", renderingOnly = true)
        val revised = listOf(action).updated(Feed.Chat(chat), listOf(preview), true).single()
        assertEquals(action.copy(html = preview.html!!), revised)
        assertFalse(revised.edited)
        assertSame(revised, preview.applyTo(revised))
        val pending = PendingChanges()
        pending.read(listOf(row.id))
        pending.start(row, MessageChange.Star(true), 1, null, null)
        pending.receive(listOf(preview, MessageUpdate.Delete(setOf(row.id))))
        assertTrue(pending.finishRead(listOf(row.id)).isEmpty())
        assertEquals(0, pending.confirmedStars(row.id, 0))
        assertNull(pending.finish(row.id))
    }

    @Test fun `bulk moves preserve secondary content reaction and personal flags and respect page boundaries`() {
        val target = chat.copy(topic = "Review")
        val extra = row.copy(id = 12, action = true, starred = true)
        val reaction = Reaction(Emoji("smile"), 2)
        val move = MessageMoveUpdate(setOf(12L, 10L), 10, chat.topic, 10, target.topic, emptyList())
        val original = listOf(row, extra)
        val updates = listOf(MessageUpdate.React(12, reaction, true),
            MessageUpdate.Edit(10, MessageFlags(row).copy(unread = false), "changed", false, move = move),
            MessageUpdate.Flags(setOf(12), MessageUpdate.Flag.HidePreviews, true)).resolveMoves(emptyMap(), original::messageById)
        assertTrue(original.updated(Feed.Chat(chat), updates, true).isEmpty())
        val rows = original.updated(Feed.ChannelHistory(chat.channel), updates, true)
        assertTrue(rows.all { it.moved && it.conversation == target })
        assertEquals("changed", rows.first().html)
        assertFalse(rows.first().unread)
        assertEquals(extra.copy(conversation = target, moved = true, reactions = listOf(reaction), previewsHidden = true), rows.last())
        val middle = listOf(row.copy(id = 11, conversation = target))
        assertSame(middle, middle.updated(Feed.Chat(target), updates, tail = false))
        assertEquals(listOf(10L, 11L, 12L), middle.updated(Feed.Chat(target), updates, tail = true, oldest = true).map { it.id })
        assertEquals(rows, rows.updated(Feed.Chat(target), updates, true, true))
        assertEquals(chat, original.first().conversation)
    }

    @Test fun `an unverified channel never inherits content or privacy from the source`() {
        val move = MessageMoveUpdate(setOf(row.id), chat.channel.id, chat.topic, 12, "private", emptyList())
        val batch = listOf(MessageUpdate.Edit(row.id, MessageFlags(row), move = move)).resolveMoves(emptyMap()) { row }
        val destination = Conversation.Thread(Channel(12, "unverified"), move.topic)
        assertTrue(listOf(row).updated(Feed.Recent, batch, true).isEmpty())
        assertTrue(emptyList<Message>().updated(Feed.Chat(destination), batch, true, true).isEmpty())
        assertTrue(Feed.Chat(destination).needsDestination(batch))
        assertFalse(Feed.Chat(chat).needsDestination(batch))
        val cache = WorkspaceCache()
        cache.invalidate(setOf(Change.Registered))
        cache.rememberLatest(Feed.Chat(chat), Page(listOf(row), true), cache.revision)
        cache.rememberLatest(Feed.Recent, Page(listOf(row), true), cache.revision)
        cache.update(batch)
        assertNull(cache.recent)
        assertTrue(cache.latest(Feed.Chat(chat))!!.messages.isEmpty())
    }

    @Test fun `channel privacy requires a matching ID and exact name and preserves the rendered message`() {
        val joined = chat.channel.copy(private = true)
        val rows = listOf(row)
        for (different in listOf(joined.copy(id = 11), joined.copy(name = "Design"), chat.channel)) {
            assertSame(rows, rows.withChannelPrivacy(mapOf(10L to Subscription(different))))
        }
        val subscriptions = mapOf(10L to Subscription(joined))
        val resolved = rows.withChannelPrivacy(subscriptions)
        assertSame(resolved, resolved.withChannelPrivacy(subscriptions))
        assertEquals(chat.copy(channel = joined), resolved.single().conversation)
        assertSame(row.body, resolved.single().body)
        assertSame(chat, row.conversation)
        for (screen in listOf(Screen.Timeline(chat.channel), Screen.Topics(chat.channel))) {
            val state = Workspace(screen = screen, subscriptions = subscriptions, mutesLoaded = true).withChannelPrivacy()
            assertEquals(joined, state.screen.channelContext)
            assertNull(state.newTopicIssue(joined))
            assertEquals(PostingIssue.Unavailable, state.newTopicIssue(chat.channel))
        }
        val updates = listOf(MessageUpdate.New(row, "local"), MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Read, true))
        val events = updates.resolveArrivals(subscriptions)
        assertEquals(MessageUpdate.New(resolved.single(), "local"), events.first())
        assertSame(updates.last(), events.last())
    }

    @Test fun `viewport reads and edit reviews access only the requested rows in long feeds`() {
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size = 10_000
            override fun get(index: Int): Message {
                check(++reads <= 70)
                return row.copy(id = index * 2L + 1, unread = index != 2)
            }
        }
        val state = Workspace(screen = Screen.Timeline(), messages = window, changing = 3L, mutesLoaded = true,
            messageRules = MessagePolicy(editing = true))
        assertEquals(listOf(1L, 19999L), state.visibleReads(listOf(19999, 5, 5, 3, 10, 7, 1, 19999), setOf(7)))
        reads = 0
        assertEquals(19999L, state.unreadFrom(19999, 530)?.id)
        val editor = state.copy(inspection = Inspection(19999, Detail.Edit, MessageInfo.Source("Heading", chat.key)))
        assertEquals(19999L, editor.editTarget(row.sender.id)?.id)
        assertNull(editor.copy(topicSettings = TopicSettings().apply(listOf(chat.setting(TopicVisibility.Muted)))).editTarget(row.sender.id))
        reads = 0
        assertTrue(state.visibleReads(emptyList(), emptySet()).isEmpty())
        assertEquals(0, reads)
    }

    @Test fun `individual lookups and viewport reads use the same visible rows as timelines and searches`() {
        val other = chat.copy(channel = Channel(12, "other"))
        val muted = chat.copy(topic = "Muted")
        val followed = chat.copy(topic = "Followed")
        val sender = Person(3, "Sam")
        val dm = Conversation.Direct.of(listOf(sender), row.sender)
        val rows = listOf(chat, other, muted, followed, dm).mapIndexed { index, target -> row.copy(id = index + 1L, conversation = target) }
        val state = Workspace(messages = rows, mutedUsers = setOf(sender.id),
            subscriptions = mapOf(10L to Subscription(chat.channel, ChannelOptions(muted = true))),
            topicSettings = TopicSettings().apply(listOf(muted.setting(TopicVisibility.Muted), followed.setting(TopicVisibility.Followed))))
        fun check(screen: Screen, vararg expected: Long) {
            val view = state.copy(screen = screen)
            assertEquals(expected.toList(), view.transcriptMessages().map { it.id })
            assertEquals(expected.toList(), rows.mapNotNull { view.transcriptMessage(it.id)?.id })
            assertEquals(expected.toList(), view.visibleReads(rows.map { it.id }, emptySet()))
        }
        check(Screen.Timeline(), 2, 4)
        check(Screen.Timeline(chat.channel), 1, 4)
        check(Screen.Results(Search("is:unread")), 1, 2, 3, 4)
        check(Screen.Results(Search("dm:3")), 1, 2, 3, 4, 5)
        check(Screen.Results(Search("dm:3 with:5")), 1, 2, 3, 4)
        check(Screen.Results(Search("-dm:3")), 1, 2, 3, 4)
    }

    @Test fun `composer lookup locates a search hit and restores the first visible message without scanning history`() {
        val hit = row.copy(id = 10001)
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size = 10_000
            override fun get(index: Int): Message {
                check(++reads <= 65)
                return if (index == 5000) hit else row.copy(id = index * 2L + 1)
            }
        }
        val page = LookupPage(Feed.Results(Search("word")), messages = window)
        val state = Workspace(mutesLoaded = true)
        val results = page.visible(state)
        assertTrue(page.canOpen(hit, state))
        assertFalse(page.canOpen(hit.copy(), state))
        assertFalse(page.canOpen(hit, state.copy(mutesLoaded = false)))
        val position = LookupPosition(10009, 42)
        assertEquals(4995, position.indexIn(results))
        assertTrue(position.copy(id = 10008).indexIn(results) < 0)
    }

    @Test fun `lookup opens only current Recent headings and keeps search hits distinct under new mutes`() {
        val other = Person(2, "Sam")
        val dm = row.copy(id = 11, conversation = Conversation.Direct.of(listOf(other), row.sender))
        val latest = row.copy(id = 12)
        val page = LookupPage(Feed.Recent, messages = listOf(row, dm, latest))
        val state = Workspace(mutesLoaded = true)
        assertEquals(listOf(latest, dm), page.visible(state))
        assertTrue(page.canOpen(latest, state))
        assertFalse(page.canOpen(row, state))
        assertFalse(page.canOpen(latest.copy(), state))
        assertTrue(page.canOpen(dm, state))
        val muted = state.copy(mutedUsers = setOf(other.id), topicSettings = TopicSettings().apply(listOf(chat.setting(TopicVisibility.Muted))))
        assertTrue(page.visible(muted).isEmpty())
        assertFalse(page.canOpen(dm, muted))
        assertFalse(page.canOpen(latest, muted))
        val search = page.copy(feed = Feed.Results(Search("word")))
        assertEquals(listOf(latest, row), search.visible(muted))
        assertTrue(search.canOpen(row, muted))
        assertFalse(search.canOpen(dm, muted))
        assertFalse(page.copy(feed = Feed.Chat(chat)).canOpen(latest, state))
    }

    @Test fun `single message events locate the row without rebuilding unrelated history`() {
        val reaction = Reaction(Emoji("wave"), 2)
        val pages = List(10_000) { row.copy(id = it * 2L + 1) }
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size get() = pages.size
            override fun get(index: Int): Message {
                check(++reads <= 20)
                return pages[index]
            }
        }
        for (event in listOf(MessageUpdate.React(6200, reaction, true), MessageUpdate.React(6201, reaction, false),
            MessageUpdate.Flags(setOf(6201), MessageUpdate.Flag.Read, false), MessageUpdate.Flags(setOf(6200), MessageUpdate.Flag.Starred, true),
            MessageUpdate.New(pages[3100]), MessageUpdate.Delete(setOf(6200L)), MessageUpdate.Edit(6200, MessageFlags(row), "edited", false))) {
            reads = 0
            assertSame(window, window.updated(Feed.Recent, listOf(event), true))
        }
        val changed = pages.updated(Feed.Recent, listOf(MessageUpdate.React(6201, reaction, true)), true)
        assertEquals(listOf(reaction), changed[3100].reactions)
        assertTrue(pages[3100].reactions.isEmpty())
        assertSame(pages[3101], changed[3101])
    }

    @Test fun `sparse flag batches skip unrelated paged history and keep the original window`() {
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size = 10_000
            override fun get(index: Int): Message {
                check(++reads <= 160)
                return row.copy(id = index * 2L + 1)
            }
        }
        val read = MessageUpdate.Flags(setOf(4, 250, 400, 9500, 19998), MessageUpdate.Flag.Read, true)
        val echoed = read.copy(ids = setOf(1, 295, 997, 15999, 19999), enabled = false)
        assertSame(window, window.updated(Feed.Recent, listOf(read, echoed), tail = true))
    }

    @Test fun `mixed batches preserve arrival order and isolate the original history from later changes`() {
        val initial = listOf(row, row.copy(id = 12))
        val other = row.copy(id = 14, conversation = chat.copy(topic = "Other"))
        val reaction = Reaction(Emoji("wave"), 2)
        val updates = listOf(MessageUpdate.Flags(setOf(10, 11), MessageUpdate.Flag.Read, true),
            MessageUpdate.New(row.copy(id = 13)), MessageUpdate.New(row.copy(id = 11)), MessageUpdate.New(other),
            MessageUpdate.New(row.copy(id = 9)), MessageUpdate.React(11, reaction, true),
            MessageUpdate.New(row.copy(id = 11, unread = false)), MessageUpdate.Flags(setOf(10, 13), MessageUpdate.Flag.Starred, true))
        val feed = Feed.Chat(chat)
        val rows = initial.updated(feed, updates, tail = true)
        assertEquals(listOf(10L, 11L, 12L, 13L), rows.map { it.id })
        assertEquals(listOf(false, true, true, true), rows.map { it.unread })
        assertEquals(listOf(true, false, false, true), rows.map { it.starred })
        assertEquals(listOf(reaction), rows[1].reactions)
        assertSame(initial.last(), rows[2])
        assertEquals(listOf(rows.first(), rows[2]), initial.updated(feed, updates, tail = false))
        assertEquals(rows + other, initial.updated(Feed.Recent, updates, tail = true))
        assertTrue(initial.all { it.unread && !it.starred })
    }

    @Test fun `a burst of arrivals trims each cached feed independently and discards invalid Combined membership`() {
        val cache = WorkspaceCache()
        val sub = Subscription(chat.channel)
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(listOf(sub))))
        val state = Workspace(screen = Screen.Timeline(), subscriptions = mapOf(chat.channel.id to sub), mutesLoaded = true)
        val page = Page(listOf(row), oldest = true, historyLimited = true)
        val topic = Feed.Chat(chat)
        val channel = Feed.ChannelHistory(chat.channel)
        for (feed in listOf(Feed.Recent, topic, channel)) cache.rememberLatest(feed, page, cache.revision)
        cache.rememberCombined(state, page, cache.revision)
        val saved = cache.recent!!
        val updates = buildList {
            for (id in 11L..210L) {
                add(MessageUpdate.New(row.copy(id = id)))
                add(MessageUpdate.Flags(setOf(id), MessageUpdate.Flag.Read, true))
            }
            add(MessageUpdate.New(row.copy(id = 211, conversation = chat.copy(channel = Channel(12, "Missing")))))
        }
        cache.update(updates, state)
        val exact = cache.latest(topic)!!
        assertEquals(exact, cache.latest(channel))
        assertFalse(exact.oldest || exact.historyLimited)
        assertEquals((61L..210L).toList(), exact.messages.map { it.id })
        assertTrue(exact.messages.none { it.unread })
        assertEquals((62L..211L).toList(), cache.recent!!.messages.map { it.id })
        assertNull(cache.combined(state, Landing.Newest))
        assertEquals(page, saved)
    }

    @Test fun `bulk updates and echoes reuse unchanged pages and respect the order of arrivals`() {
        val cache = WorkspaceCache().apply { clear(registered = true) }
        val rows = listOf(row, row.copy(id = 12))
        cache.rememberLatest(Feed.Recent, Page(rows, true), cache.revision)
        cache.rememberLatest(Feed.Chat(chat), Page(rows, true), cache.revision)
        val other = Feed.Chat(chat.copy(topic = "Other"))
        cache.rememberLatest(other, Page(listOf(row.copy(id = 90, conversation = other.conversation)), true), cache.revision)
        val untouched = cache.latest(other)
        val flags = MessageUpdate.Flags(setOf(10, 11, 12), MessageUpdate.Flag.Starred, true)
        val arrival = MessageUpdate.New(row.copy(id = 11))
        val all = MessageUpdate.Flags(emptySet(), MessageUpdate.Flag.Read, true, all = true)
        cache.update(listOf(flags, arrival, all))
        val page = cache.recent!!
        assertEquals(listOf(10L, 11L, 12L), page.messages.map { it.id })
        assertEquals(listOf(true, false, true), page.messages.map { it.starred })
        assertTrue(page.messages.none { it.unread })
        assertEquals(page, cache.latest(Feed.Chat(chat)))
        assertNotSame(untouched, cache.latest(other))
        val otherPage = cache.latest(other)
        cache.update(listOf(arrival, all, flags.copy(ids = setOf(10, 12))))
        assertSame(page, cache.recent)
        cache.update(listOf(flags))
        assertSame(otherPage, cache.latest(other))
        assertTrue(cache.recent!!.messages.all { it.starred })
        assertFalse(page.messages[1].starred)
    }

    @Test fun `metadata changes share parsed content and repeated events keep the same row`() {
        val body = row.body
        var current = row
        for (flag in listOf(MessageUpdate.Flag.Read, MessageUpdate.Flag.Starred, MessageUpdate.Flag.Collapsed)) {
            val update = MessageUpdate.Flags(setOf(row.id), flag, true)
            val changed = current.apply(update)
            assertNotSame(current, changed)
            assertSame(changed, changed.apply(update))
            assertSame(body, changed.body)
            current = changed
        }
        val reaction = MessageUpdate.React(row.id, Reaction(Emoji("wave"), 2), true)
        val reacted = current.apply(reaction)
        assertSame(body, reacted.body)
        assertSame(reacted, reacted.apply(reaction))
        assertSame(body, reacted.apply(reaction.copy(add = false)).body)
        assertNotSame(body, current.apply(MessageUpdate.Flags(setOf(row.id), MessageUpdate.Flag.HidePreviews, true)).body)
        assertNotSame(body, current.copy(html = "<p>New text</p>").body)
        assertTrue(row.unread)
        assertFalse(row.starred)
    }

    @Test fun `a single pending action outside ten thousand rows skips their traversal even while typing`() {
        val pages = List(10_000) { row.copy(id = it + 100L) }
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size get() = pages.size
            override fun get(index: Int): Message {
                check(++reads <= 20)
                return pages[index]
            }
        }
        val pending = PendingChanges()
        val state = Workspace(messages = window)
        fun checkTyping() {
            reads = 0
            repeat(20) { assertSame(window, pending.display(state.copy(draft = "draft $it")).messages) }
        }
        pending.read(listOf(row.id))
        checkTyping()
        pending.finishRead(listOf(row.id))
        pending.start(row, MessageChange.Delete, 1, null, ContentChange(row, null))
        checkTyping()
        reads = 0
        assertSame(state, ContentChange(row, null).apply(state))
        pending.finish(row.id)
        pending.start(row, MessageChange.Star(true), 1, null, null)
        checkTyping()
    }

    @Test fun `live flags and moved messages replace cached previews while other changes continue`() {
        val pending = PendingChanges()
        val other = row.copy(id = 12)
        val third = row.copy(id = 14)
        val state = Workspace(messages = listOf(row, other, third), starCount = 0)
        pending.start(row, MessageChange.Star(true), 1, null, null)
        pending.readRange(RangeReads(mutableSetOf(other.id, third.id)))
        val preview = pending.display(state)
        assertTrue(preview.messages.first().starred)
        assertEquals(1, preview.starCount)
        assertSame(preview.messages, pending.display(state.copy(draft = "typed")).messages)
        pending.relocated(listOf(LinkUpdate(listOf(other.id), topic = "Elsewhere")))
        val moved = pending.display(state)
        assertSame(other, moved.messages[1])
        assertFalse(moved.messages.last().unread)
        pending.receive(listOf(MessageUpdate.Flags(setOf(row.id), MessageUpdate.Flag.Starred, false)))
        val settled = pending.display(state)
        assertSame(row, settled.messages.first())
        assertEquals(0, settled.starCount)
        assertFalse(settled.messages.last().unread)
        pending.finishRange()
        assertSame(state.messages, pending.display(state).messages)
        pending.finish(row.id)
        assertSame(state, pending.display(state))
    }

    @Test fun `unread reconciliation invalidates the displayed window independently of a pending deletion`() {
        val pending = PendingChanges()
        val other = row.copy(id = 12, unread = false)
        val state = Workspace(messages = listOf(row, other), newer = true, more = true)
        pending.start(row, MessageChange.Delete, 1, null, ContentChange(row, null))
        assertSame(other, pending.display(state).messages.single())
        val snapshot = pending.confirmedReads.confirm(Change.Unreads(emptyList()), setOf(other.id), UnreadMark(other))
        val preview = pending.display(state)
        assertTrue(preview.messages.single().unread)
        assertTrue(preview.more && preview.newer)
        pending.confirmedReads.reconcile(snapshot)
        assertSame(other, pending.display(state).messages.single())
        val last = pending.display(state.copy(messages = listOf(row)))
        assertTrue(last.messages.isEmpty())
        assertFalse(last.more || last.newer)
        pending.finish(row.id)
        assertSame(state, pending.display(state))
    }

    @Test fun `typing during a pending read or edit keeps the rendered message until the content changes`() {
        val pending = PendingChanges()
        val state = Workspace(messages = listOf(row))
        pending.read(listOf(row.id))
        val preview = pending.display(state).messages.single()
        assertFalse(preview.unread)
        assertSame(row.body, preview.body)
        val edit = ContentChange(row, "<p>Revised</p>")
        pending.start(row, MessageChange.Edit("Heading", "Revised"), row.sender.id, null, edit)
        val rows = pending.display(state).messages
        val edited = rows.single().body
        assertEquals("Revised", edited.preview)
        repeat(10) { assertSame(rows, pending.display(state.copy(draft = "draft $it")).messages) }
        val live = row.copy(html = "<p>Another edit</p>")
        assertSame(live.body, pending.display(state.copy(messages = listOf(live))).messages.single().body)
        pending.finish(row.id)
        assertSame(row.body, pending.display(state).messages.single().body)
    }
}
