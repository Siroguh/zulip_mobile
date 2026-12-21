package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class GroupIndexTest {
    private val team = UserGroup(11, "Design", "Product typography", setOf(2), emptySet())
    private val role = team.copy(id = 5, name = "role:members", description = "Full members", system = true)

    @Test fun `browsing reuses sorted active and inactive groups and refreshes on a new snapshot`() {
        val former = team.copy(id = 10, inactive = true)
        val same = team.copy(id = 12, name = "DESIGN", description = "")
        val mobile = team.copy(id = 13, name = "Mobile", description = "Android")
        val directory = GroupDirectory(listOf(mobile, same, former, role, team).associateBy { it.id }, emptyList())
        val browser = directory.browser
        val active = browser.matching(false, "")
        assertEquals(listOf(team, same, mobile), active)
        assertSame(active, directory.browser.matching(false, "  "))
        assertEquals(listOf(team), browser.matching(false, " TYPO "))
        assertEquals(listOf(former), browser.matching(true, "Des"))
        assertTrue(browser.matching(false, "members").isEmpty())
        val next = directory.copy(groups = directory.groups - team.id)
        assertEquals(listOf(same), next.browser.matching(false, "design"))
    }

    @Test fun `reverse traversal rejects the same ancestors as per candidate closure including inactive paths and cycles`() {
        val rows = listOf(team, role, role.copy(id = 6, name = "role:nobody"), role.copy(id = 7, name = "role:internet"),
            team.copy(id = 12, subgroups = setOf(11, 13), inactive = true), team.copy(id = 13, subgroups = setOf(12)),
            team.copy(id = 14, subgroups = setOf(5, 13)), team.copy(id = 15, subgroups = setOf(5, 16)),
            team.copy(id = 16, subgroups = setOf(15)))
        val data = GroupDirectory(rows.associateBy { it.id }, emptyList())
        for (id in data.groups.keys + 0L) {
            val expected = rows.filter { !it.inactive && it.name !in setOf("role:internet", "role:nobody") && id !in data.closure(it.id) }
            assertEquals(expected.toSet(), data.browser.candidates(id).toSet())
        }
    }

    @Test fun `ten thousand nested groups need one pass over subgroup edges across repeated member edits`() {
        var visited = 0
        val rows = (1L..10_000L).map { id ->
            val edges = object : AbstractSet<Long>() {
                override val size = 1
                override fun iterator(): Iterator<Long> {
                    visited++
                    return listOf(id + 1).iterator()
                }
            }
            team.copy(id = id, subgroups = edges)
        }
        val index = GroupIndex(rows)
        assertEquals(10_000, index.candidates(0).size)
        assertEquals(5001L, index.candidates(5000).first().id)
        assertTrue(index.candidates(10_000).isEmpty())
        assertEquals(rows.size, visited)
    }

    @Test fun `member search matches visible ids and role labels without changing the audience`() {
        val rows = GroupRows(listOf(team, role), listOf(Person(3, "Sam"), Person(30, "Sam")))
        assertSame(rows, rows.matching("  "))
        assertEquals(3L, rows.matching(" #3 ").people.single().id)
        assertTrue(rows.matching("#2").people.isEmpty())
        assertEquals(listOf(role), rows.matching("FULL").groups)
        assertEquals(rows.people, rows.matching("sam").people)
    }
}
