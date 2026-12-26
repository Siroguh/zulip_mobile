package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class BotExportsTest {
    @Test fun `only owned webhook configurations and managed generic configurations can be exported`() {
        val admin = OrganizationUser(Person(1, "Alex"), UserRole.Owner, true)
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        val bot = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = 2, botKind = BotKind.Generic,
            botEmail = "build-bot@example.org")
        fun allowed(user: OrganizationUser, target: OrganizationUser, level: Int = 463) =
            UsersPanel(listOf(admin, member, target), level).canExport(user.person.id, target)
        assertTrue(allowed(admin, bot))
        assertTrue(allowed(member, bot))
        assertFalse(allowed(admin, bot, 462))
        assertFalse(allowed(member, bot.copy(active = false)))
        assertFalse(allowed(member, bot.copy(botEmail = null)))
        assertFalse(allowed(member, bot.copy(system = true)))
        assertFalse(allowed(member, bot.copy(botKind = BotKind.Embedded)))
        for (kind in listOf(BotKind.Incoming, BotKind.Outgoing)) {
            assertFalse(allowed(admin, bot.copy(botKind = kind)))
            assertTrue(allowed(member, bot.copy(botKind = kind)))
        }
    }
}
