package chat.zurill.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlanManagementTest {
    private val account = WorkspaceId("https://office.example.org:8443", 1)
    private val free = PlanAccess(account, UserRole.Member, OrganizationPlan.Free, OrganizationType.OpenSource, false)

    @Test fun `each plan and sponsorship state only offers its own organization web pages`() {
        assertEquals(listOf(PlanPage.Pricing, PlanPage.Upgrade, PlanPage.Sponsorship), free.pages)
        assertEquals("${account.origin}/plans/", free.url(PlanPage.Pricing))
        assertEquals("${account.origin}/upgrade/", free.url(PlanPage.Upgrade))
        assertEquals("${account.origin}/sponsorship/", free.url(PlanPage.Sponsorship))
        assertNull(free.url(PlanPage.Billing))
        for (type in listOf(OrganizationType.CommercialEducation, OrganizationType.NonprofitEducation)) {
            val school = free.copy(type = type)
            assertEquals(listOf(PlanPage.Pricing, PlanPage.Upgrade, PlanPage.Education), school.pages)
            assertEquals("${account.origin}/sponsorship/", school.url(PlanPage.Education))
        }
        for (type in listOf(null, OrganizationType.Business)) {
            assertEquals(listOf(PlanPage.Pricing, PlanPage.Upgrade), free.copy(type = type).pages)
        }
        for (plan in listOf(OrganizationPlan.Standard, OrganizationPlan.Plus)) {
            val paid = free.copy(plan = plan)
            assertEquals(listOf(PlanPage.Billing), paid.pages)
            assertEquals("${account.origin}/billing/", paid.url(PlanPage.Billing))
            assertEquals(listOf(PlanPage.Billing, PlanPage.Pending), paid.copy(pending = true).pages)
        }
        val own = free.copy(plan = OrganizationPlan.SelfHosted)
        assertEquals(listOf(PlanPage.Manage), own.pages)
        assertEquals("${account.origin}/self-hosted-billing/", own.url(PlanPage.Manage))
        assertNull(free.copy(role = UserRole.Guest).url(PlanPage.Upgrade))
        for (origin in listOf("http://example.org", "https://fake@example.org", "https://example.org:0", "https://example.org:65536",
            "https://example.org/path/..", "https://example.org?token=bogus", "https://example.org#fragment", "https://example.org%2f")) {
            assertNull(free.copy(account = account.copy(origin = origin)).url(PlanPage.Upgrade))
        }
    }

    @Test fun `browser opens once only after the same account role and plan are verified again`() = runTest {
        var snapshot: PlanAccess? = free
        val plans = PlanManagement(account, this) { delay(10); snapshot }
        val opened = mutableListOf<String>()
        fun review(): PlanPanel {
            plans.start(530)
            advanceUntilIdle()
            plans.review(plans.state.value, PlanPage.Billing)
            assertNull(plans.state.value.review)
            plans.review(plans.state.value, PlanPage.Upgrade)
            return plans.state.value.also { assertEquals(PlanPage.Upgrade, it.review) }
        }
        for (changed in listOf(null, free.copy(role = UserRole.Owner), free.copy(pending = true), free.copy(plan = OrganizationPlan.Standard),
            free.copy(account = account.copy(userId = 2)), free.copy(account = account.copy(origin = "https://other.example.org")))) {
            snapshot = free
            val reviewed = review()
            snapshot = changed
            plans.confirm(reviewed, opened::add)
            advanceUntilIdle()
            assertTrue(plans.state.value.changed)
            assertNull(plans.state.value.review)
            plans.confirm(reviewed, opened::add)
        }
        assertTrue(opened.isEmpty())
        snapshot = free
        val reviewed = review()
        plans.confirm(reviewed) { false }
        advanceUntilIdle()
        assertEquals(Problem.NoBrowser, plans.state.value.problem)
        val retry = plans.state.value
        plans.confirm(retry, opened::add)
        plans.confirm(retry, opened::add)
        assertTrue(opened.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("${account.origin}/upgrade/"), opened)
        assertNull(plans.state.value.review)
    }

    @Test fun `background dismissal and live permission changes cancel a pending launch`() = runTest {
        val plans = PlanManagement(account, this) { delay(20); free }
        val opened = mutableListOf<String>()
        for (change in listOf(null, Change.Groups, Change.AccountChanged, Change.OrganizationPermissions, Change.OrganizationProfileChanged,
            Change.Registered, Change.Disconnected, Change.AccessDenied)) {
            plans.start(530)
            advanceUntilIdle()
            plans.review(plans.state.value, PlanPage.Sponsorship)
            plans.confirm(plans.state.value, opened::add)
            runCurrent()
            if (change == null) plans.cancel() else plans.apply(setOf(change))
            advanceUntilIdle()
            assertNull(plans.state.value.review)
        }
        plans.start(530)
        advanceUntilIdle()
        plans.review(plans.state.value, PlanPage.Sponsorship)
        plans.confirm(plans.state.value, opened::add)
        runCurrent()
        plans.stop()
        advanceUntilIdle()
        assertNull(plans.state.value.access)
        assertTrue(opened.isEmpty())
    }
}
