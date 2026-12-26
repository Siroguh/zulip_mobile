package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class OrganizationPlan { SelfHosted, Free, Standard, Plus }

enum class PlanPage(internal val path: String) {
    Manage("/self-hosted-billing/"), Billing("/billing/"), Pricing("/plans/"), Upgrade("/upgrade/"),
    Sponsorship("/sponsorship/"), Education("/sponsorship/"), Pending("/sponsorship/")
}

/** A null pending flag means Zulip did not disclose the sponsorship status. */
data class PlanAccess(val account: WorkspaceId, val role: UserRole, val plan: OrganizationPlan,
                      val type: OrganizationType?, val pending: Boolean?) {
    val pages: List<PlanPage> = buildList {
        val origin = account.origin
        if (account.userId <= 0 || !origin.startsWith("https://") || origin.httpsOrigin() != origin) return@buildList
        if (role !in setOf(UserRole.Owner, UserRole.Administrator, UserRole.Moderator, UserRole.Member)) return@buildList
        when (plan) {
            OrganizationPlan.SelfHosted -> {
                add(PlanPage.Manage)
                return@buildList
            }
            OrganizationPlan.Standard, OrganizationPlan.Plus -> add(PlanPage.Billing)
            OrganizationPlan.Free -> add(PlanPage.Pricing)
        }
        if (pending == true) add(PlanPage.Pending)
        if (plan == OrganizationPlan.Free && pending == false) {
            add(PlanPage.Upgrade)
            when (type) {
                null, OrganizationType.Business -> Unit
                OrganizationType.NonprofitEducation, OrganizationType.CommercialEducation -> add(PlanPage.Education)
                else -> add(PlanPage.Sponsorship)
            }
        }
    }

    fun url(page: PlanPage): String? = if (page in pages) account.origin + page.path else null

    companion object { const val MIN_LEVEL = 237 } // Zulip 8.0 shipped the self-hosted web handoff.
}

class PlanPanel(val access: PlanAccess? = null, val review: PlanPage? = null, val loading: Boolean = false,
                val changed: Boolean = false, val problem: Problem? = null)

/** Scoped to the visible organization menu. Never queue a browser launch for a later resume. */
class PlanManagement internal constructor(private val account: WorkspaceId, private val scope: CoroutineScope,
                                          private val load: suspend (Int) -> PlanAccess?) {
    private val mutable = MutableStateFlow(PlanPanel())
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var level: Int? = null

    fun start(featureLevel: Int) {
        stop()
        if (featureLevel < PlanAccess.MIN_LEVEL) return
        level = featureLevel
        refresh()
    }

    fun stop() {
        level = null
        request?.cancel()
        mutable.value = PlanPanel()
    }

    internal fun apply(changes: Set<Change>) {
        if (level == null) return
        // A new organization menu revision starts its own check after the role refresh.
        if (Change.Disconnected in changes || Change.AccessDenied in changes || Change.Registered in changes ||
            Change.AccountChanged in changes || Change.OrganizationProfileChanged in changes) stop()
        else if (Change.Groups in changes || Change.OrganizationPermissions in changes) refresh()
    }

    fun refresh() = check(null, null)

    fun review(panel: PlanPanel, page: PlanPage) {
        if (mutable.value !== panel || panel.loading || panel.review != null || panel.access?.url(page) == null) return
        mutable.value = PlanPanel(panel.access, page)
    }

    fun cancel() {
        val panel = mutable.value
        if (panel.review == null) return
        request?.cancel()
        mutable.value = PlanPanel(panel.access)
    }

    fun confirm(panel: PlanPanel, launch: (String) -> Boolean) {
        if (mutable.value !== panel || panel.loading || panel.review == null || panel.access == null) return
        check(panel, launch)
    }

    private fun check(reviewed: PlanPanel?, launch: ((String) -> Boolean)?) {
        val current = level ?: return
        request?.cancel()
        mutable.value = PlanPanel(reviewed?.access, reviewed?.review, loading = true)
        request = scope.launch {
            val fresh = try {
                load(current)?.takeIf { it.account == account && it.pages.isNotEmpty() }
            } catch (failure: ChatFailure) {
                ensureActive()
                mutable.value = PlanPanel(problem = failure.problem)
                return@launch
            }
            ensureActive()
            val page = reviewed?.review
            val url = page?.let { fresh?.url(it) }
            when {
                reviewed == null -> mutable.value = PlanPanel(fresh)
                fresh != reviewed.access || url == null -> mutable.value = PlanPanel(fresh, changed = true)
                else -> {
                    mutable.value = PlanPanel(fresh)
                    if (launch?.invoke(url) != true) mutable.value = PlanPanel(fresh, page, problem = Problem.NoBrowser)
                }
            }
        }
    }
}
