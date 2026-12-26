package chat.zurill.core

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class SearchFiltersTest {
    private val channel = Channel(10, "Release notes")
    private val me = Person(1, "Alex")
    private val group = listOf(Person(2, "Sam"), Person(3, "Lee"))

    @Test fun `edits address one occurrence and leave free text aliases and quoted filters untouched`() {
        val original = "\"date:2025-01-31 sender:me\"  -streams:public café -has:image https://example.org/a:b -has:image"
        val query = Search(original)
        assertEquals(listOf("channels", "has", "has"), query.filters.map { it.term.operator })
        val edited = query.editFilter(query.filters[1], Term("has", "attachment", true))
        assertEquals(original.replaceFirst("-has:image", "-has:attachment"), edited.text)
        val removed = edited.editFilter(edited.filters.last(), null)
        assertEquals(edited.text.removeSuffix(" -has:image"), removed.text)
        val toggled = removed.editFilter(removed.filters.first(), Term("channels", "public"))
        assertEquals(removed.text.replace("-streams:", "streams:"), toggled.text)
        assertEquals(query.terms.last(), toggled.terms.last())
        assertEquals(original, query.text)
    }

    @Test fun `a calendar choice replaces near and stays outside the narrow in the local time zone`() {
        val dated = Search("first near:109 -has:link last").editFilter(null, Term("date", "2026-03-08"))
        assertEquals("first date:2026-03-08 -has:link last", dated.text)
        assertEquals(SearchIssue.UnsupportedDate, dated.issue(444))
        assertNull(dated.issue(445))
        assertEquals(Position.Date(Instant.parse("2026-03-08T05:00:00Z").epochSecond),
            dated.initialPosition(ZoneId.of("America/New_York")))
        assertEquals(listOf(Term("has", "link", true), Term("search", "first last")), dated.terms)
        assertFalse(dated.canMarkRange)
        assertNull(dated.viewFragment(emptyList()))
        val changed = dated.editFilter(dated.filters.first(), Term("date", "2024-02-29"))
        assertEquals("narrow/date/2024-02-29/-has/link/search/first.20last", changed.viewFragment(emptyList(), me.id))
        val removed = changed.editFilter(changed.filters.first(), null)
        assertTrue(removed.canMarkRange)
        assertNull(removed.initialPosition())
        assertEquals(dated.terms, removed.terms)
    }

    @Test fun `the picker preserves literal topics and does not parse a partial name as search syntax`() {
        val query = Search("word").editFilter(null, Term("channel", channel.name))
        assertEquals("word channel:\"Release notes\" ", query.resumeTyping())
        val choice = query.filterCompletion("topic", true, emptyList(), "is:unread", listOf(channel), 530)!!
        assertEquals(SearchSource.Topics(channel), choice.source)
        val topic = "20%22 + \"is:unread\" -sender:me"
        val data = SearchData(choice.source, topics = listOf(Topic(topic, 109), Topic("other", 108)))
        val option = choice.options(Workspace(), data, "General chat", me.id).single()
        val result = query.editFilter(null, option.term("topic", true))
        assertEquals(listOf(Term("channel", channel.name), Term("topic", topic, true), Term("search", "word")), result.terms)
        assertEquals(query, result.editFilter(result.filters.last(), null))
        val empty = result.editFilter(result.filters.last(), Term("topic", ""))
        assertEquals("word channel:\"Release notes\" topic:\"\"", empty.text)
    }

    @Test fun `grouped DM exclusions and shared participants survive date edits and removal`() {
        val exact = Search("dm:1,2,3 -dm:1,2 -dm:1,3 -dm-including:4,5 keyword")
        val query = exact.editFilter(null, Term("date", "2025-01-31"))
        assertEquals(5, query.filters.size)
        assertEquals(exact.terms, query.terms)
        val url = "https://example.org/#${query.viewFragment(emptyList(), me.id)}"
        val link = workspaceLink(url, "https://example.org") as ConversationLink.Results
        assertTrue(link.includes(me.id))
        assertFalse(link.includes(2))
        assertEquals(setOf(1L, 2L, 3L), link.participants)
        val inclusive = link.query.filters.single { it.term.operator == "dm-including" }
        val changed = link.query.editFilter(inclusive, Term("dm-including", "4,6", true))
        assertEquals(listOf(Term("dm-including", "4", true), Term("dm-including", "6", true)),
            changed.terms.filter { it.operator == "dm-including" })
        val removed = changed.editFilter(changed.filters.single { it.term == Term("dm", "1,2", true) }, null)
        assertEquals(listOf(Term("dm", "1,2,3"), Term("dm", "1,3", true)), removed.terms.filter { it.operator == "dm" })
    }

    @Test fun `scope is never an editable filter and remains separate in the saved position`() {
        for (chat in listOf(Conversation.Direct.of(group, me), Conversation.Thread(channel, "-has:image date:2026-01-01"))) {
            val original = Search("plan", chat)
            assertTrue(original.filters.isEmpty())
            assertFalse(original.filterOperators(530, false).any { it in listOf("channel", "topic", "channels", "with", "dm") })
            val edited = original.editFilter(null, Term("is", "starred")).editFilter(null, Term("date", "2026-01-01"))
            assertEquals(original.terms.dropLast(1) + Term("is", "starred") + Term("search", "plan"), edited.terms)
            val row = Message(10, me, chat, 1, "plan", false, starred = true)
            val state = Workspace(Screen.Results(edited), listOf(row), subscriptions = mapOf(channel.id to Subscription(channel)))
            assertEquals(FeedView.Results(edited.text, true, null), state.feedPlace(row.id, 4, null)?.view)
            val noDate = edited.editFilter(edited.filters.last(), null)
            assertEquals(original, noDate.editFilter(noDate.filters.single(), null))
        }
    }

    @Test fun `picker respects feature levels exclusions participant identity and mute settings`() {
        val query = Search("\"unfinished phrase")
        assertEquals("is:starred \"unfinished phrase", query.editFilter(null, Term("is", "starred")).text)
        for ((operator, level) in listOf("dm-including" to 177, "with" to 271, "date" to 445, "mentions" to 446)) {
            assertFalse(operator in query.filterOperators(level - 1, false))
            assertTrue(operator in query.filterOperators(level, false))
        }
        assertFalse(query.filterOperators(530, true).any { it in listOf("date", "near", "id", "with") })
        val excluded = query.filterCompletion("in", true, emptyList(), "", emptyList(), 530)!!
        assertEquals(SearchSource.Filters(listOf(SearchFilter.Home), true), excluded.source)
        val people = query.filterCompletion("dm", true, listOf("2"), "", emptyList(), 530)!!
        val data = SearchData(SearchSource.People, group + me + Person(4, "Robin"))
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(3L))
        assertEquals("4", people.options(state, data, "", me.id).single().operand)
        assertNull(query.filterCompletion("dm", false, listOf("a@example.org"), "", emptyList(), 530))
    }
}
