package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class GroupIndexTest {
    private val team = UserGroup(11, "Design", "Product typography", setOf(2), emptySet())
    private val role = team.copy(id = 5, name = "role:members", description = "Full members", system = true)
    private val people = listOf(Person(1, "Alex"), Person(2, "Maya"), Person(3, "Theo"))

    private fun roster(root: UserGroup, vararg children: UserGroup, muted: Set<Long> = emptySet(),
                       directory: List<Person> = people) = GroupRoster(
        GroupDirectory((children.toList() + root).associateBy { it.id }, directory), root, 1, muted)

    @Test fun `direct filter and query never restrict the complete deduplicated DM audience`() {
        val branch = team.copy(subgroups = setOf(role.id), members = setOf(3))
        val other = branch.copy(id = 12)
        val root = team.copy(id = 13, members = setOf(1, 3), subgroups = setOf(branch.id, other.id))
        val list = roster(root, branch, other, role, directory = people + people.last())
        assertFalse(list.incomplete)
        assertEquals(people, list.matching(false, "").people)
        assertEquals(listOf(branch, other), list.matching(true, "").groups)
        assertEquals(listOf(role), list.matching(false, "full").groups)
        assertEquals(listOf(people.first(), people.last()), list.matching(true, "").people)
        assertTrue(list.matching(true, "Maya").people.isEmpty())
        assertEquals(listOf(people[1]), list.matching(false, "#2").people)
        assertEquals(people.drop(1), list.recipients)
    }

    @Test fun `inactive and missing branches cannot leak their descendants or produce a partial DM`() {
        val branch = team.copy(id = 12, inactive = true, subgroups = setOf(role.id))
        val root = team.copy(members = setOf(3), subgroups = setOf(branch.id))
        for (list in listOf(roster(root), roster(root, branch, role))) {
            assertTrue(list.incomplete)
            assertTrue(list.matching(false, "").groups.isEmpty())
            assertEquals(listOf(people.last()), list.matching(false, "").people)
            assertTrue(list.recipients.isEmpty())
        }
        assertTrue(roster(team.copy(inactive = true)).recipients.isEmpty())
    }

    @Test fun `muted and unresolved people block messaging even when the visible matches are complete`() {
        val root = team.copy(members = setOf(3), subgroups = setOf(role.id))
        val muted = roster(root, role, muted = setOf(2))
        assertTrue(muted.hidden)
        assertTrue(muted.matching(false, "Maya").people.isEmpty())
        assertTrue(muted.recipients.isEmpty())
        val missing = roster(root, role, directory = people.takeLast(1))
        assertTrue(missing.incomplete)
        assertTrue(missing.recipients.isEmpty())
        assertEquals(people.drop(1), roster(root.copy(members = setOf(1, 3)), role, directory = people.drop(1)).recipients)
    }

    @Test fun `cycles deep in a group tree disable messaging and do not duplicate or recurse through rows`() {
        val groups = (1L..10_000L).map { team.copy(id = it, subgroups = setOf(if (it == 10_000L) 500L else it + 1)) }
        val list = GroupRoster(GroupDirectory(groups.associateBy { it.id }, people), groups.first(), 1, emptySet())
        assertTrue(list.incomplete)
        assertTrue(list.recipients.isEmpty())
        assertEquals(9999, list.matching(false, "").groups.size)
        assertEquals(groups[1], list.matching(true, "").groups.single())
    }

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
