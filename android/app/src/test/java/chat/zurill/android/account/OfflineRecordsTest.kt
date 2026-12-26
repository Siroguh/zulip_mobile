package chat.zurill.android.account

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OfflineRecordsTest {
    private val me = Person(1, "Alex")
    private val offline = Person(me.id, "")
    private val topic = Conversation.Thread(Channel(20, "Design › Mobile", true), "Inbox: Aa › Bb")
    private val group = Conversation.Direct.of(listOf(me, Person(7, "Pat"), Person(4, "Pat")), me)
    private val self = Conversation.Direct.of(listOf(me), me)

    @Test fun `rich copies preserve visible blocks and ignore layout fields in earlier versions`() {
        val math = MessageBody(localMarkdown("```math\n\\frac{x_2}{\\sqrt{2}}\n```")).blocks
        assertNotNull((math.single() as Block.Paragraph).spans.single().math?.layout)
        val blocks = math + listOf(Block.Rule, Block.Quote(listOf(Block.Item("•", listOf(
            Block.Paragraph(listOf(Run("Styled", true, true, true), Run("time", time = java.time.Instant.EPOCH),
                Run("🙂", unicode = Emoji("slight_smile", "1f642"))), heading = 2))))),
            Block.Code("kotlin", "val a", listOf(CodeSpan(0, 3, Syntax.Keyword))),
            Block.Table(listOf(listOf(Cell(true, listOf(Run("A")))))))
        val row = OfflineRow(1, topic.key, "title", "Sam", 1, "Sample", false, blocks = blocks)
        val poll = MessageWidget(WidgetKind.Poll, "Vote", listOf(WidgetItem("0", "Yes", savedVotes = 2)))
        val rows = listOf(row, row.copy(id = 2, blocks = emptyList(), widget = poll))
        val copy = OfflineCopy(10, rows, mapOf(topic.key to topic))
        val bytes = OfflineRecords.encode(copy)
        assertEquals(copy, OfflineRecords.decode(bytes, OfflineSize.Small, offline))
        val legacy = org.json.JSONArray(String(bytes)).put(0, 5)
        val plain = OfflineRecords.decode(legacy.toString().toByteArray(), OfflineSize.Small, offline)
        assertTrue(plain.rows.all { it.blocks.isEmpty() && it.widget == null && it.text == "Sample" })
    }

    @Test fun `offline tables restore alignment and accept older v6 rows without metadata`() {
        val blocks = MessageBody(localMarkdown("A | B | C\n:--- | :---: | ---:\n1 | | 3")).blocks
        val row = OfflineRow(1, topic.key, "title", "Sam", 1, "Sample", false, blocks = blocks)
        val copy = OfflineCopy(10, listOf(row), mapOf(topic.key to topic))
        val bytes = OfflineRecords.encode(copy)
        assertEquals(copy, OfflineRecords.decode(bytes, OfflineSize.Small, offline))
        val data = org.json.JSONArray(String(bytes))
        val table = data.getJSONArray(2).getJSONArray(0).getJSONArray(8).getJSONArray(1).getJSONArray(0)
        fun restored() = OfflineRecords.decode(data.toString().toByteArray(), OfflineSize.Small, offline)
            .rows.single().blocks.single() as Block.Table
        table.getJSONArray(2).put(1, "future").put("Right")
        assertEquals(listOf(TableAlignment.Left, TableAlignment.Default, TableAlignment.Right), restored().alignments)
        table.remove(2)
        assertEquals((blocks.single() as Block.Table).copy(alignments = emptyList()), restored())
    }

    @Test fun `offline equations retain labels blank rows and one sided braces`() {
        val blocks = listOf("""\begin{align}a&=1\tag{A}\\b&=2\notag\\c&=3\end{align}""",
            """\begin{cases}x&x>0\\0&x<0\end{cases}""").flatMap { MessageBody(localMarkdown("```math\n$it\n```")).blocks }
        val row = OfflineRow(1, topic.key, "title", "Sam", 1, "Sample", false, blocks = blocks)
        val copy = OfflineCopy(10, listOf(row), mapOf(topic.key to topic))
        val restored = OfflineRecords.decode(OfflineRecords.encode(copy), OfflineSize.Small, offline)
        assertEquals(copy, restored)
        val nodes = restored.rows.single().blocks.map { (it as Block.Paragraph).spans.single().math!!.layout }
        assertEquals(listOf("(A)", "", "(1)"), (nodes.first() as MathNode.Aligned).labels)
        assertEquals(MatrixFence.Cases, (nodes.last() as MathNode.Matrix).fence)
    }

    @Test fun `only positions inside the saved conversation set survive a restart`() {
        val chats = listOf(topic, group)
        val rows = chats.mapIndexed { i, chat -> OfflineRow(i + 1L, chat.key, "title", "Pat", 1, "Sample", false) }
        val original = OfflineCopy(10, rows, chats.associateBy { it.key })
        fun restored(place: ReadingPlace): ReadingPlace = OfflineRecords.decode(
            OfflineRecords.encode(original.copy(place = place)), OfflineSize.Small, offline).place
        for (place in listOf(ReadingPlace(Tab.Direct, message = 2), ReadingPlace(Tab.Channels, 20, 1),
            ReadingPlace(Tab.Channels, 20), ReadingPlace(message = 1))) assertEquals(place, restored(place))
        for (place in listOf(ReadingPlace(Tab.Direct, message = 1), ReadingPlace(Tab.Channels, 21, 1),
            ReadingPlace(Tab.Channels, 20, 2), ReadingPlace(message = 3))) assertEquals(ReadingPlace(), restored(place))
        val legacy = org.json.JSONArray(String(OfflineRecords.encode(original))).put(0, 3)
        legacy.remove(5)
        assertEquals(ReadingPlace(), OfflineRecords.decode(legacy.toString().toByteArray(), OfflineSize.Small, offline).place)
    }

    @Test fun `only selected file references survive storage and version four still restores the last place`() {
        val saved = OfflineAttachment("file.txt", "a".repeat(64), OfflineBlob(UUID.randomUUID(), 100))
        val other = OfflineAttachment("skip.txt", "b".repeat(64))
        val row = OfflineRow(12, topic.key, "title", "Sam", 4, "Download", true, listOf(saved, other))
        val copy = OfflineCopy(10, listOf(row), mapOf(topic.key to topic), place = ReadingPlace(message = 12))
        val bytes = OfflineRecords.encode(copy)
        assertFalse(String(bytes).contains("skip.txt"))
        val restored = OfflineRecords.decode(bytes, OfflineSize.Small, offline)
        assertEquals(listOf(saved), restored.rows.single().files)
        assertEquals(copy.place, restored.place)
        val legacy = org.json.JSONArray(String(bytes)).put(0, 4)
        legacy.getJSONArray(2).getJSONArray(0).remove(7)
        val previous = OfflineRecords.decode(legacy.toString().toByteArray(), OfflineSize.Small, offline)
        assertTrue(previous.savedFiles.isEmpty())
        assertEquals(copy.place, previous.place)
    }

    @Test fun `reject duplicate files unsafe names and selections above either budget`() {
        fun item(size: Int) = OfflineAttachment("file.txt", "c".repeat(64), OfflineBlob(UUID.randomUUID(), size))
        val file = item(2)
        for (files in listOf(listOf(file, file), listOf(file.copy(name = "../test")), listOf(file.copy(name = "fake\u202egif.svg")), List(9) { item(1) },
            List(5) { item(OfflineBlob.maxBytes) })) {
            val row = OfflineRow(12, topic.key, "title", "Sam", 4, "Download", true, files)
            val bytes = OfflineRecords.encode(OfflineCopy(10, listOf(row), mapOf(topic.key to topic)))
            assertThrows(IllegalArgumentException::class.java) { OfflineRecords.decode(bytes, OfflineSize.Small, offline) }
        }
    }

    @Test fun `preserve exact topics and DM participants even without a loaded profile`() {
        val chats = listOf(topic, topic.copy(topic = ""), group, self)
        val rows = chats.mapIndexed { i, chat -> OfflineRow(i + 1L, chat.key, "display", "Pat", 1, "Sample", true) }
        val bytes = OfflineRecords.encode(OfflineCopy(10, rows, chats.associateBy { it.key }))
        val restored = OfflineRecords.decode(bytes, OfflineSize.Small, offline)
        assertEquals(rows, restored.rows)
        assertEquals(topic, restored.destinations[topic.key])
        assertEquals(topic.copy(topic = ""), restored.destinations[topic.copy(topic = "").key])
        assertEquals(group.people, (restored.destinations[group.key] as Conversation.Direct).people)
        assertEquals(listOf(me), (restored.destinations[self.key] as Conversation.Direct).people)
    }

    @Test fun `legacy copies remain readable and invalid destinations are rejected`() {
        val legacy = """[1,10,[[1,"dm:4","Pat","Pat",5,"Sample",true]]]""".toByteArray()
        val copy = OfflineRecords.decode(legacy, OfflineSize.Small, offline)
        assertTrue(copy.destinations.isEmpty())
        assertEquals("dm:4", copy.rows.single().key)
        val bad = OfflineRecords.encode(copy.copy(destinations = mapOf(topic.key to topic)))
        assertThrows(IllegalArgumentException::class.java) { OfflineRecords.decode(bad, OfflineSize.Small, offline) }
    }

    @Test fun `restore bounded earlier context separately from Recent and accept existing version two copies`() {
        val rows = (1L..150L).map { OfflineRow(it, group.key, "Friends", "Pat", it, "Sample", true) }
        val copy = OfflineCopy(10, rows, mapOf(group.key to group), olderCount = 75)
        fun roundTrip(value: OfflineCopy) = OfflineRecords.decode(OfflineRecords.encode(value), OfflineSize.Small, offline)
        val restored = roundTrip(copy)
        assertEquals(75, restored.olderCount)
        assertEquals(rows, restored.rows)
        assertEquals(group.people, (restored.destinations[group.key] as Conversation.Direct).people)
        for (invalid in listOf(copy.copy(olderCount = 76), copy.copy(olderCount = 74),
            copy.copy(rows = rows.take(1)), copy.copy(rows = rows.reversed()))) {
            assertThrows(IllegalArgumentException::class.java) { roundTrip(invalid) }
        }
        val data = org.json.JSONArray(String(OfflineRecords.encode(copy.copy(rows = rows.take(75), olderCount = 0))))
        data.put(0, 2)
        data.remove(4)
        val legacy = OfflineRecords.decode(data.toString().toByteArray(), OfflineSize.Small, offline)
        assertEquals(rows.take(75), legacy.rows)
        assertEquals(0, legacy.olderCount)
    }

    @Test fun `offline draft identity survives alongside delivery recovery and self messages`() {
        val active = LocalDraft(topic, "Active", SendAttempt(UUID.randomUUID(), topic.topic, uncertain = true))
        val reply = LocalDraft(topic, "  Later\n", parked = UUID.randomUUID(), offline = true)
        val own = LocalDraft(self, "Note", parked = UUID.randomUUID(), offline = true)
        val bytes = DraftRecords.encode(listOf(reply, active, own))
        val drafts = DraftRecords.decode(bytes, offline)
        assertEquals(reply, drafts.first())
        assertEquals(active, drafts[1])
        assertEquals(own.key, drafts.last().key)
        assertEquals(listOf(me), (drafts.last().chat as Conversation.Direct).people)
    }

    @Test fun `draft records retain exact mirror and pending source independently of the current text`() {
        val base = DraftVersion(7L, "base", 100, topic.topic)
        val link = DraftLink(base = base, pending = base.copy(text = "\nworking \n", timestamp = 101))
        val create = DraftLink(pending = DraftVersion(null, "unsure", 103, null))
        val drafts = listOf(LocalDraft(topic, "newer", sync = link), LocalDraft(group, "later", sync = create), LocalDraft(self, "local"))
        val restored = DraftRecords.decode(DraftRecords.encode(drafts), me)
        assertEquals(drafts.map { it.sync }, restored.map { it.sync })
        assertEquals(drafts.map { it.text }, restored.map { it.text })
        assertFalse(link.toString().contains("working"))
    }
}
