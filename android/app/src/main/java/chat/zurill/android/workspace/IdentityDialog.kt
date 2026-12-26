package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val IdentityRule.label get() = when (this) {
    IdentityRule.Name -> R.string.identity_name
    IdentityRule.Email -> R.string.identity_email
    IdentityRule.Picture -> R.string.identity_picture
    IdentityRule.UniqueNames -> R.string.identity_unique
}

@Composable
internal fun IdentityDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val ready = !panel.saving && !panel.loading
    var review by remember(panel.revision, ready) { mutableStateOf<IdentityRule?>(null) }
    val rule = review
    val scroll = rememberScrollState()
    fun back() { if (rule != null) review = null else if (!panel.saving) close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.identity_title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (rule == null) scroll else rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (rule == null) {
                Text(stringResource(R.string.identity_scope), style = type.bodyMedium, color = palette.onSurfaceVariant)
                for ((key, policy) in panel.identity) {
                    if (key == IdentityRule.UniqueNames) HorizontalDivider(color = palette.outlineVariant)
                    val locked = policy == IdentityPolicy.ServerRequired
                    Option(policy != IdentityPolicy.Off, key.label, ready && !locked) { review = key }
                    if (locked) Text(stringResource(R.string.identity_locked), style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (key == IdentityRule.UniqueNames) Text(stringResource(R.string.identity_unique_hint),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            } else {
                val enabling = panel.identity[rule] == IdentityPolicy.Off
                Text(stringResource(rule.label), style = type.titleMedium)
                val on = stringResource(R.string.enabled)
                val off = stringResource(R.string.disabled)
                Text(stringResource(R.string.default_transition, if (enabling) off else on, if (enabling) on else off))
                Text(stringResource(when {
                    rule == IdentityRule.UniqueNames -> if (enabling) R.string.identity_unique_hint else R.string.identity_duplicates
                    enabling -> R.string.identity_prevent
                    else -> R.string.identity_allow
                }), style = type.bodyMedium)
            }
        } }, confirmButton = {
            if (rule == null) TextButton(::back, enabled = !panel.saving) { Text(stringResource(R.string.back)) }
            else TextButton({ review = null; settings.changeIdentity(panel, rule) }, enabled = ready) { Text(stringResource(R.string.save)) }
        }, dismissButton = {
            if (rule != null) TextButton(::back) { Text(stringResource(R.string.cancel)) }
        })
}
