package chat.zurill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AssignedPermissionsTest {
    private val owners = UserGroup(10, "role:owners", "Owners", setOf(1), emptySet(), system = true)
    private val nobody = UserGroup(8, "role:nobody", "Nobody", emptySet(), emptySet(), system = true)
    private val team = UserGroup(11, "Team", "", setOf(2), emptySet())
    private val parent = UserGroup(12, "Mobile", "", emptySet(), setOf(11))
    private val via = UserGroup(13, "Release", "", emptySet(), setOf(12))
    private val both = GroupPermission(setOf(11, 77), setOf(11, 13))
    private val single = GroupPermission(emptySet(), setOf(11))
    private val none = GroupPermission(emptySet(), setOf(8))
    private val option = PermissionOptions(false, true, false, true, emptySet(), nobody.name)
    private val group = UserGroup(20, "Design", "", emptySet(), emptySet(), mentionPermission = both,
        permissions = GroupPermissions(manage = GroupPermission(setOf(1), emptySet()), join = single))
    private val channel = ChannelInfo(Channel(20, "Design", true), sharedHistory = false, post = both, createTopic = single,
        permissions = SubscriberPermissions(add = single, administer = GroupPermission(setOf(1), emptySet())),
        delete = DeleteGroups(any = single))
    private val rules = OrganizationRules(mapOf(OrganizationRule.Invite to single, OrganizationRule.Emoji to both,
        OrganizationRule.Billing to single, OrganizationRule.PrivateChannel to GroupPermission(emptySet(), setOf(13)),
        OrganizationRule.PublicChannel to GroupPermission(emptySet(), setOf(10))),
        OrganizationRule.entries.associateWith { option }.plus(OrganizationRule.Billing to option.copy(nobody = false)))
    private val settings = Change.GroupSettings(null, null, GroupRule.entries.associateWith { option },
        ChannelRule.entries.associateWith { option })

    private suspend fun review(principal: UserGroup = team, role: UserRole = UserRole.Owner, level: Int = 530,
        source: UserGroup = team, target: UserGroup = group, info: ChannelInfo = channel, joined: Boolean = false,
        extra: List<UserGroup> = listOf(nobody), policy: OrganizationRules = rules, nested: UserGroup = parent): PermissionReview {
        val groups = listOf(owners, source, nested, via, target) + extra
        val users = listOf(OrganizationUser(Person(1, "Alex"), role, true))
        return PermissionReview.build(PermissionCatalog(level, 1, policy, settings, groups, users,
            listOf(info), if (joined) setOf(info.channel.id) else emptySet()), principal, 1, emptySet())
    }

    @Test fun `same numeric group channel and user IDs remain distinct and inherited grants survive`() = runBlocking {
        val review = review()
        val rows = review.assignments.associateBy { it.target }
        for (target in listOf(PermissionTarget.Organization(OrganizationRule.Emoji), PermissionTarget.Stream(channel.channel, ChannelRule.Post),
            PermissionTarget.Group(group.id, group.name, GroupRule.Mention))) {
            val row = rows.getValue(target)
            assertTrue(row.direct)
            assertEquals(listOf(via), row.inheritedFrom)
            assertEquals(GroupPermission(setOf(11, 77), setOf(13)), row.removal)
            assertTrue(review.matches(review, row))
        }
        val inherited = rows.getValue(PermissionTarget.Organization(OrganizationRule.PrivateChannel))
        assertFalse(inherited.direct)
        assertEquals(listOf(via), inherited.inheritedFrom)
        assertNull(inherited.removal)
        assertFalse(rows.containsKey(PermissionTarget.Organization(OrganizationRule.PublicChannel)))
        assertEquals(none, rows.getValue(PermissionTarget.Group(group.id, group.name, GroupRule.Join)).removal)
        assertTrue(rows.getValue(PermissionTarget.Organization(OrganizationRule.Billing)).requiresGrant)
        assertNull(rows.getValue(PermissionTarget.Organization(OrganizationRule.Billing)).removal)
        assertEquals(none, review(owners).assignments.single().removal)
        assertFalse(nobody.canReviewPermissions())
        assertNull(review(extra = emptyList()).assignments.single { it.target == PermissionTarget.Organization(OrganizationRule.Invite) }.removal)
    }

    @Test fun `recheck actor nested membership exact target grant plan and channel access`() = runBlocking {
        val before = review()
        fun PermissionReview.stream(rule: ChannelRule) = assignments.single { it.target == PermissionTarget.Stream(channel.channel, rule) }
        val post = before.stream(ChannelRule.Post)
        assertFalse(review(info = channel.copy(channel = channel.channel.copy(name = "Renamed"))).matches(before, post))
        assertFalse(review(info = channel.copy(post = single)).matches(before, post))
        assertFalse(review(nested = parent.copy(members = setOf(3))).matches(before, post))
        assertFalse(review(joined = true).matches(before, post))
        assertFalse(review(role = UserRole.Member).matches(before, post))
        assertNull(before.stream(ChannelRule.Add).removal)
        assertEquals(none, review(joined = true).stream(ChannelRule.Add).removal)
        assertNull(before.stream(ChannelRule.CreateTopic).removal)
        val delegated = review(role = UserRole.Member)
        assertNotNull(delegated.stream(ChannelRule.Post).removal)
        assertNull(delegated.stream(ChannelRule.DeleteAny).removal)
        assertNull(review(role = UserRole.Administrator).assignments.single { it.target == PermissionTarget.Organization(OrganizationRule.Invite) }.removal)
        val locked = review(policy = rules.copy(planLocked = setOf(OrganizationRule.Emoji)))
        assertNull(locked.assignments.single { it.target == PermissionTarget.Organization(OrganizationRule.Emoji) }.removal)
        val mention = before.assignments.single { it.target == PermissionTarget.Group(group.id, group.name, GroupRule.Mention) }
        assertFalse(review(target = group.copy(permissions = GroupPermissions(manage = none))).matches(before, mention))
        assertFalse(review(level = 332).assignments.any { it.target == post.target })
        assertNull(review(info = channel.copy(channel = Channel(21, "Design"))).readBack(post.target))
    }

    @Test fun `inactive paths overlapping members and unavailable principals do not give authority`() = runBlocking {
        val target = PermissionTarget.Organization(OrganizationRule.PrivateChannel)
        assertFalse(review(nested = parent.copy(inactive = true)).assignments.any { it.target == target })
        assertFalse(review(nested = parent.copy(members = team.members, subgroups = emptySet())).assignments.any { it.target == target })
        assertFalse(review(target = group.copy(inactive = true)).assignments.any { it.target is PermissionTarget.Group })
        assertTrue(runCatching { review(role = UserRole.Guest) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { review(source = team.copy(inactive = true)) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { review(extra = listOf(nobody, team)) }.exceptionOrNull() is ChatFailure)
        val workplace = rules.copy(workplace = GroupPermission(emptySet(), setOf(group.id)))
        val restricted = review(policy = workplace, target = group.copy(permissions = group.permissions.copy(join = both)))
        assertNull(restricted.assignments.single { it.target == PermissionTarget.Group(group.id, group.name, GroupRule.Join) }.removal)
    }
}
