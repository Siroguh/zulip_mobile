package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class PermissionListTest {
    private val team = UserGroup(11, "Mobile", "Team", emptySet(), emptySet())
    private val role = team.copy(id = 5, name = "role:members", description = "Members", system = true)
    private val options = PermissionOptions(false, false, false, true, emptySet(), role.name)
    private val groups = listOf(team, role, team.copy(id = 12, inactive = true)).associateBy { it.id }

    @Test fun `search keeps role order and makes unavailable selections removable without exposing hidden names`() {
        val sam = Person(2, "Sam")
        val directory = GroupDirectory(groups, listOf(sam, Person(3, "Sam"), Person(4, "Sam")))
        val choices = PermissionChoices(directory, mapOf(1 to options), setOf(3), emptySet(), 1, UserRole.Owner)
        val list = PermissionList(choices.choices(1), options, setOf(4))
        val selected = GroupPermission(setOf(2L, 3L, 4L, 99L), emptySet())
        assertSame(list.matching(""), list.matching("  "))
        assertEquals(listOf(role, team), list.matching(" M ").groups)
        assertEquals(listOf(role), list.matching("MEMbers").groups)
        assertEquals(listOf(sam), list.matching("Sam").people)
        assertEquals(listOf(sam), list.matching(" #2 ").people)
        assertTrue(list.matching("#4").people.isEmpty())
        assertEquals(listOf(3L, 4L, 99L), list.unavailableUsers(selected))
        val roles = PermissionList(directory, options.copy(systemOnly = true), emptySet())
        assertEquals(listOf(role), roles.matching("").groups)
        assertTrue(roles.matching("").people.isEmpty())
        assertEquals(selected.users.toList(), roles.unavailableUsers(selected))
    }

    @Test fun `ten thousand people are visited once across filtering and repeated selection checks`() {
        var visits = 0
        val source = object : AbstractList<Person>() {
            override val size = 10_000
            override fun get(index: Int): Person {
                visits++
                return Person(index + 1L, "Member $index")
            }
        }
        val directory = GroupDirectory(groups, source)
        val list = PermissionList(directory, options, setOf(999L))
        val value = GroupPermission((1L..1000L).toSet(), emptySet())
        repeat(10) { assertEquals(listOf(999L), list.unavailableUsers(value)) }
        assertEquals(9999, list.matching("mem").people.size)
        assertEquals(10000L, list.matching("#10000").people.single().id)
        assertEquals(source.size, visits)
        val choices = PermissionChoices(directory, mapOf(1 to options), setOf(4), setOf(3), 1, UserRole.Owner)
        val grant = GroupPermission(emptySet(), setOf(team.id))
        assertTrue(choices.valid(1, grant)); assertTrue(choices.sameAudience(choices, 1, grant))
        assertFalse(choices.valid(1, grant.copy(users = setOf(3))))
        assertFalse(choices.valid(1, grant.copy(users = setOf(4))))
        assertEquals(source.size, visits)
        assertTrue(choices.valid(1, grant.copy(users = setOf(2, 4)), grant.copy(users = setOf(4))))
        assertEquals(source.size + 2, visits)
        assertFalse(choices.valid(1, grant.copy(users = setOf(10001))))
    }
}
