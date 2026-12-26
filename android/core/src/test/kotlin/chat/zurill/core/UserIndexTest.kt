package chat.zurill.core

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
        assertEquals(ordered.rows, rows.orderedUsers(UserOrder.Email).rows)
    }

    @Test fun `directory sections partition humans before applying roles search and mutes`() = runBlocking {
        val index = listOf(
            OrganizationUser(Person(1, "Zed"), UserRole.Owner, true),
            OrganizationUser(Person(2, "Dia"), UserRole.Member, true, imported = true, deliveryEmail = "import@example.org"),
            OrganizationUser(Person(3, "Cam"), UserRole.Administrator, true, imported = true),
            OrganizationUser(Person(4, "Ash"), UserRole.Member, false, imported = true),
            OrganizationUser(Person(5, "Bot"), UserRole.Bot, true, botOwner = 1, imported = true, botRole = UserRole.Member),
            OrganizationUser(Person(6, "Unknown"), UserRole.Member, true, botIdentityKnown = false),
            OrganizationUser(Person(7, "Bea"), UserRole.Member, true),
        ).orderedIndex()
        fun ids(tab: DirectoryLink, role: UserFilter = UserFilter.People, search: String = "", muted: Set<Long> = emptySet()) =
            index.matching(tab.filter, tab.inactive, search, 1, muted, role).map { it.person.id }
        assertEquals(listOf(7L, 1L), ids(DirectoryLink.Active))
        assertEquals(listOf(7L), ids(DirectoryLink.Active, UserFilter.Members))
        assertEquals(listOf(3L, 2L), ids(DirectoryLink.Imported))
        assertEquals(listOf(2L), ids(DirectoryLink.Imported, UserFilter.Members, " IMPORT@ "))
        assertTrue(ids(DirectoryLink.Imported, UserFilter.Administrators, muted = setOf(3)).isEmpty())
        assertEquals(listOf(4L), ids(DirectoryLink.Deactivated, UserFilter.Members, "#4"))
        assertEquals(listOf(5L), ids(DirectoryLink.MyBots, UserFilter.Guests))
        assertEquals(listOf(5L), ids(DirectoryLink.Bots))
    }

    @Test fun `bot filters intersect exact ownership type role search and activity independently of people filters`() = runBlocking {
        val first = OrganizationUser(Person(1, "Sam"), UserRole.Owner, true)
        val second = OrganizationUser(Person(2, "Sam"), UserRole.Member, false, deliveryEmail = "sam2@example.org")
        val bot = OrganizationUser(Person(20, "Build"), UserRole.Bot, true, botOwner = 2, botKind = BotKind.Incoming,
            botRole = UserRole.Administrator, botEmail = "ci-bot@example.org")
        val panel = UsersPanel(listOf(first, second, bot,
            bot.copy(person = Person(21, "Build mine"), botOwner = 1),
            bot.copy(person = Person(22, "Build owner"), botRole = UserRole.Owner),
            bot.copy(person = Person(23, "Build embedded"), botKind = BotKind.Embedded),
            bot.copy(person = Person(24, "Build retired"), active = false),
        ).orderedIndex())
        val other = ProfileOwner.Assigned(2)
        val listing = UserListing(DirectoryLink.Bots, role = UserFilter.Owners, search = " BuILd ",
            botOwner = other, botKind = BotKind.Incoming, botRole = UserRole.Administrator)
        fun ids(selection: UserListing, muted: Set<Long> = emptySet()) = panel.matching(selection, 1, muted).map { it.person.id }
        assertEquals(listOf(ProfileOwner.Assigned(1), other), panel.botOwners(false, emptySet(), "SAM"))
        assertEquals(listOf(other), panel.botOwners(false, emptySet(), "SAM2@"))
        assertEquals(listOf(other), panel.botOwners(true, emptySet(), " #2 "))
        assertEquals(listOf(20L), ids(listing))
        assertEquals(listOf(20L), ids(listing.copy(search = "CI-bot@")))
        assertEquals(listOf(20L), ids(listing.copy(search = "#20")))
        assertTrue(ids(listing.copy(search = "Sam")).isEmpty())
        assertTrue(ids(listing, setOf(20)).isEmpty())
        assertEquals(listOf(21L), ids(listing.copy(directory = DirectoryLink.MyBots)))
        assertEquals(listOf(22L), ids(listing.copy(botRole = UserRole.Owner)))
        assertEquals(listOf(23L), ids(listing.copy(botKind = BotKind.Embedded)))
        assertEquals(listOf(24L), ids(listing.copy(inactiveBots = true)))
        assertEquals(listOf(1L), ids(listing.copy(directory = DirectoryLink.Active, search = "")))
        assertEquals(listOf(20L, 23L, 21L, 22L), ids(UserListing(DirectoryLink.Bots)))
    }

    @Test fun `unavailable owners never appear by name email or ID and do not match a stale identity`() = runBlocking {
        val owner = OrganizationUser(Person(2, "Lee"), UserRole.Member, true, deliveryEmail = "private@example.org")
        val bot = OrganizationUser(Person(20, "Reports"), UserRole.Bot, true, botOwner = 2)
        val listing = UserListing(DirectoryLink.Bots, botOwner = ProfileOwner.Assigned(2))
        for (row in listOf(owner, owner.copy(deleted = true), owner.copy(imported = true), owner.copy(system = true),
            owner.copy(role = UserRole.Bot), owner.copy(botIdentityKnown = false), owner.copy(person = Person(2, " ")), null)) {
            val panel = UsersPanel(listOfNotNull(row, bot))
            val muted = if (row == owner) setOf(2L) else emptySet()
            assertNull(panel.visibleOwner(2, muted))
            assertTrue(panel.matching(listing, 1, muted).isEmpty())
            assertEquals(listOf(bot), panel.matching(listing.copy(botOwner = ProfileOwner.Unavailable), 1, muted))
            for (query in listOf("Lee", "#2", "private@")) assertTrue(panel.botOwners(false, muted, query).isEmpty())
        }
        val panel = UsersPanel(listOf(owner, bot))
        assertTrue(panel.botOwners(false, setOf(20L), "").isEmpty())
        assertEquals(listOf(ProfileOwner.Unavailable), panel.botOwners(false, setOf(2L), ""))
    }

    @Test fun `people sort by authority numeric id or visible address with stable name and id ties`() = runBlocking {
        val rows = listOf(
            OrganizationUser(Person(20, "Sam"), UserRole.Member, true, deliveryEmail = "a@example.org"),
            OrganizationUser(Person(3, "SAM"), UserRole.Member, true, deliveryEmail = "A@example.org"),
            OrganizationUser(Person(12, "Zoë"), UserRole.Owner, true, deliveryEmail = "B@example.org"),
            OrganizationUser(Person(6, "Mia"), UserRole.Guest, true, deliveryEmail = " "),
            OrganizationUser(Person(9, "Ada"), UserRole.Moderator, true),
            OrganizationUser(Person(4, "Ben"), UserRole.Administrator, true, deliveryEmail = "a@example.org"),
        )
        for (input in listOf(rows, rows.reversed())) {
            val ordered = input.orderedIndex().rows
            suspend fun ids(order: UserOrder) = ordered.orderedUsers(order).rows.map { it.person.id }
            assertEquals(listOf(9L, 4L, 6L, 3L, 20L, 12L), ids(UserOrder.Name))
            assertEquals(listOf(12L, 4L, 9L, 3L, 20L, 6L), ids(UserOrder.Role))
            assertEquals(listOf(4L, 3L, 20L, 12L, 9L, 6L), ids(UserOrder.Email))
            assertEquals(listOf(3L, 4L, 6L, 9L, 12L, 20L), ids(UserOrder.Id))
        }
    }

    @Test fun `selected subscriber searches look up only selected ids and preserve directory order`() {
        val all = (1L..10_000L).associateWith { ChannelSubscriber(Person(it, "Sam"), UserRole.Member) }
        val guarded = object : Map<Long, ChannelSubscriber> by all {
            override val values: Collection<ChannelSubscriber> get() = error("scanned the entire directory")
        }
        val selected = setOf(9000L, 10100L, 4L, 2L)
        val directory = SubscriberDirectory(guarded, mapOf(2L to "sam+ux@example.org", 4L to "other@example.org",
            9000L to null, 8L to "unselected@example.org"))
        fun rows(term: String) = directory.matchingSubscribers(term, setOf(4L), selected).map { it.person.id }
        assertEquals(listOf(2L, 9000L), rows("sAm"))
        assertEquals(listOf(9000L), rows(" #9000 "))
        assertTrue(rows("4").isEmpty()); assertTrue(rows("#900").isEmpty())
        assertEquals(listOf(2L), rows("  +UX@EXAM  "))
        assertEquals(listOf(2L), rows("@example.org"))
    }
}
