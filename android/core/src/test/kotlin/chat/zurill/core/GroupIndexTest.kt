package chat.zurill.core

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
        val browser = directory.browser.Listing(1, null)
        val active = browser.matching(GroupFilter.Active, "")
        assertEquals(listOf(team, same, mobile), active)
        assertSame(active, directory.browser.activeGroups())
        assertSame(active, browser.matching(GroupFilter.Active, "  "))
        assertEquals(listOf(team), browser.matching(GroupFilter.Active, " TYPO "))
        assertEquals(listOf(former), browser.matching(GroupFilter.Deactivated, "Des"))
        assertTrue(browser.matching(GroupFilter.Active, "members").isEmpty())
        val next = directory.copy(groups = directory.groups - team.id)
        assertEquals(listOf(same), next.browser.Listing(1, null).matching(GroupFilter.Active, "design"))
    }

    @Test fun `joined includes inherited members and joinable follows the join action only for nonmembers`() {
        val inherited = team.copy(id = 12, name = "Mobile", members = emptySet(), subgroups = setOf(role.id, team.id))
        val former = inherited.copy(id = 13, inactive = true)
        val grant = GroupPermission(emptySet(), setOf(inherited.id))
        val direct = GroupPermission(setOf(2), emptySet())
        val blocked = GroupPermission(emptySet(), setOf(former.id, 99))
        fun candidate(id: Long, permissions: GroupPermissions) = team.copy(id = id, name = "Team $id", members = emptySet(),
            subgroups = setOf(former.id), permissions = permissions)
        val join = candidate(20, GroupPermissions(join = grant))
        val add = candidate(21, GroupPermissions(add = direct))
        val manage = candidate(22, GroupPermissions(manage = grant))
        val denied = candidate(23, GroupPermissions(join = blocked, remove = direct, leave = direct))
        val groups = listOf(denied, inherited, former, role, team, manage, add, join)
        val data = GroupDirectory(groups.associateBy { it.id }, people)
        val viewer = data.browser.Listing(2, null)
        assertEquals(listOf(team, inherited), viewer.matching(GroupFilter.Joined, ""))
        assertEquals(listOf(inherited), viewer.matching(GroupFilter.Joined, " MOB "))
        assertEquals(listOf(join, add, manage), viewer.matching(GroupFilter.Joinable, "typography"))
        assertTrue(data.browser.Listing(1, null).matching(GroupFilter.Joinable, "").isEmpty())
        val settings = Change.GroupSettings(null, grant)
        for (rules in listOf(null, settings)) {
            val rows = data.browser.Listing(2, rules).matching(GroupFilter.Joinable, "")
            for (group in groups) {
                val state = GroupState(data, listOf(group.id), settings = rules)
                assertEquals(group != inherited && state.can(GroupAction.Join, 2), group in rows)
            }
        }
        val changed = data.copy(groups = data.groups + (join.id to join.copy(members = setOf(2))))
        val refreshed = changed.browser.Listing(2, settings)
        assertEquals(listOf(join.id), refreshed.matching(GroupFilter.Joined, "20").map { it.id })
        assertEquals(listOf(add, manage, denied), refreshed.matching(GroupFilter.Joinable, ""))
    }

    @Test fun `roles search local labels and hide permission placeholders and redundant full members`() {
        val full = role.copy(id = 6, name = "role:fullmembers")
        val owners = role.copy(id = 7, name = "role:owners", description = "Organization owners")
        val index = GroupIndex(listOf(role, full, owners, role.copy(id = 8, name = "role:nobody"),
            role.copy(id = 9, name = "role:internet"), team.copy(name = "role:moderators"),
            role.copy(id = 12, name = "role:everyone", inactive = true)))
        val noWait = Change.GroupSettings(null, null, waitingDays = 0)
        val listing = index.Listing(2, noWait)
        assertEquals(listOf(owners, role), listing.matching(GroupFilter.Roles, ""))
        assertEquals(listOf(owners), listing.matching(GroupFilter.Roles, " PROPIE ", mapOf(GroupRole.Owners to "Propietarios")))
        assertEquals(listOf(owners), listing.matching(GroupFilter.Roles, "organization"))
        assertEquals(listOf(owners, full, role), index.Listing(2, noWait.copy(waitingDays = 3)).matching(GroupFilter.Roles, ""))
    }

    @Test fun `deep cyclic membership and shared join grants reuse one reverse traversal across searches`() {
        val grant = GroupPermission(emptySet(), setOf(1))
        val chain = (1L..10_000L).map { id -> team.copy(id = id, members = if (id == 10_000L) setOf(1) else emptySet(),
            subgroups = setOf(if (id == 10_000L) 1L else id + 1)) }
        val others = (10_001L..11_000L).map { team.copy(id = it, permissions = GroupPermissions(join = grant)) }
        val listing = GroupIndex(chain + others).Listing(1, null)
        assertEquals(chain, listing.matching(GroupFilter.Joined, ""))
        val rows = listing.matching(GroupFilter.Joinable, "")
        assertEquals(others, rows)
        assertTrue(listing.matching(GroupFilter.Joinable, "absent").isEmpty())
        assertSame(rows, listing.matching(GroupFilter.Joinable, "  "))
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
