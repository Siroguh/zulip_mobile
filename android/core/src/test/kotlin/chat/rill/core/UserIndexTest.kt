package chat.rill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UserIndexTest {
    @Test fun `one directory pass partitions ten thousand accounts and reuses role lists across panel updates`() {
        var visits = 0
        val source = object : AbstractList<OrganizationUser>() {
            override val size = 10_000
            override fun get(index: Int): OrganizationUser {
                visits++
                val role = when (index) {
                    0, 3 -> UserRole.Owner
                    1 -> UserRole.Administrator
                    2 -> UserRole.Bot
                    else -> UserRole.Member
                }
                return OrganizationUser(Person(index + 1L, "Member $index"), role, index != 3, botOwner = 1)
            }
        }
        val index = UserIndex(source)
        val panel = UsersPanel(index)
        fun filter(role: UserFilter, inactive: Boolean = false, query: String = "") =
            panel.matching(role, inactive, query, 1, emptySet())
        assertEquals(1, index.ownerCount)
        assertEquals(9998, filter(UserFilter.People).size)
        assertEquals(listOf(1L, 2L), filter(UserFilter.Administrators).map { it.person.id })
        assertEquals(4L, filter(UserFilter.Owners, true).single().person.id)
        assertEquals(3L, filter(UserFilter.MyBots).single().person.id)
        assertEquals(5000L, filter(UserFilter.Members, query = " #5000 ").single().person.id)
        assertTrue(filter(UserFilter.Members, query = "#05000").isEmpty())
        assertTrue(panel.matching(UserFilter.Administrators, false, "", 1, setOf(1L, 2L)).isEmpty())
        assertSame(filter(UserFilter.Members), panel.copy(loading = true).matching(UserFilter.Members, false, " ", 1, emptySet()))
        assertEquals(source.size, visits)
    }

    @Test fun `large directories order names case insensitively with stable ids in each role`() = runBlocking {
        val rows = (1000L downTo 1L).map { id ->
            OrganizationUser(Person(id, if (id % 2 == 0L) "SAM" else "Sam"), UserRole.Member, true)
        }
        val ordered = rows.orderedIndex()
        assertEquals(rows.reversed(), ordered.rows)
        assertEquals(ordered.rows, ordered.matching(UserFilter.Members, false, "saM", 1, emptySet()))
    }

    @Test fun `selected subscriber searches look up only selected ids and preserve directory order`() {
        val all = (1L..10_000L).associateWith { ChannelSubscriber(Person(it, "Sam"), UserRole.Member) }
        val guarded = object : Map<Long, ChannelSubscriber> by all {
            override val values: Collection<ChannelSubscriber> get() = error("scanned the entire directory")
        }
        val selected = setOf(9000L, 10100L, 4L, 2L)
        fun rows(term: String) = guarded.matchingSubscribers(term, setOf(4L), selected).map { it.person.id }
        assertEquals(listOf(2L, 9000L), rows("sAm"))
        assertEquals(listOf(9000L), rows(" #9000 "))
        assertTrue(rows("4").isEmpty()); assertTrue(rows("#900").isEmpty())
    }
}
