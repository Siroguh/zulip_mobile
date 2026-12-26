package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.openBrowser
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val PlanPage.label get() = when (this) {
    PlanPage.Manage -> R.string.plan_management
    PlanPage.Pricing -> R.string.plan_pricing
    PlanPage.Billing -> R.string.org_billing_section
    PlanPage.Upgrade -> R.string.plan_upgrade
    PlanPage.Sponsorship -> R.string.plan_sponsorship
    PlanPage.Education -> R.string.plan_education
    PlanPage.Pending -> R.string.plan_pending
}

@Composable
internal fun PlanActions(plans: PlanManagement, level: Int, revision: Long) {
    LifecycleResumeEffect(plans, level, revision) {
        plans.start(level)
        onPauseOrDispose { plans.stop() }
    }
    val current = plans.state.collectAsStateWithLifecycle().value
    if (current.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
    val access = current.access
    if (access == null) {
        if (current.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        current.problem?.let {
            Text(stringResource(R.string.plan_check_failed), style = type.bodyMedium, color = palette.error)
            TextButton(plans::refresh) { Text(stringResource(R.string.retry)) }
        }
        return
    }
    HorizontalDivider(color = palette.outlineVariant)
    Text(stringResource(when (access.plan) {
        OrganizationPlan.SelfHosted -> R.string.setup_host
        OrganizationPlan.Free -> R.string.plan_free
        OrganizationPlan.Standard -> R.string.plan_standard
        OrganizationPlan.Plus -> R.string.plan_plus
    }), style = type.titleSmall)
    for (page in access.pages) {
        ActionButton(stringResource(page.label), !current.loading, secondary = true) { plans.review(current, page) }
    }
    HorizontalDivider(color = palette.outlineVariant)
    val page = current.review ?: return
    val destination = access.url(page) ?: return
    val context = LocalContext.current
    AlertDialog(onDismissRequest = plans::cancel, containerColor = palette.surface,
        title = { Text(stringResource(page.label), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(destination, style = type.titleSmall)
            Text(stringResource(R.string.plan_browser_note))
            if (page == PlanPage.Manage) Text(stringResource(R.string.plan_remote_note))
            if (current.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            current.problem?.let { ProblemText(it) }
        } },
        confirmButton = { TextButton({
            plans.confirm(current) { url -> runCatching { context.openBrowser(url) }.isSuccess }
        }, enabled = !current.loading) { Text(stringResource(R.string.setup_browser)) } },
        dismissButton = { TextButton(plans::cancel) { Text(stringResource(R.string.cancel)) } })
}
