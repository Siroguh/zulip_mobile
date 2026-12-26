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

@Composable
internal fun SignInMethodsDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, back: () -> Unit) {
    val methods = panel.signIn ?: return
    val ready = !panel.saving && !panel.loading
    val scroll = rememberScrollState()
    var selected by remember(methods, panel.owner) { mutableStateOf(methods.enabled) }
    var review by remember(panel) { mutableStateOf(false) }
    val email = stringResource(R.string.method_email)
    fun label(key: String) = if (key == "Email") email else key
    val canSave = ready && panel.owner && methods.changes(selected) != null
    if (review && canSave) {
        val disabled = methods.enabled - selected
        val enabled = selected - methods.enabled
        AlertDialog(onDismissRequest = { review = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.method_review), style = type.titleLarge) },
            text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                for (key in enabled) Text(stringResource(R.string.method_enable, label(key)))
                for (key in disabled) Text(stringResource(R.string.method_disable, label(key)))
                HorizontalDivider(color = palette.outlineVariant)
                Text(stringResource(R.string.method_remain, selected.joinToString(transform = ::label)))
                if (disabled.isNotEmpty()) Text(stringResource(R.string.method_lockout), color = palette.error)
                if (disabled.any { !methods.providers.getValue(it).available })
                    Text(stringResource(R.string.method_cannot_restore), color = palette.error)
            } }, confirmButton = { TextButton({
                review = false
                settings.changeSignInMethods(panel, selected)
            }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ review = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = { if (!panel.saving) back() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.sign_in_methods), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(organization, style = type.titleMedium)
            Text(stringResource(if (panel.owner) R.string.method_scope else R.string.method_owner_only),
                style = type.bodyMedium, color = palette.onSurfaceVariant)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (panel.signInSaved && ready && selected == methods.enabled) Text(stringResource(R.string.method_saved))
            for ((key, method) in methods.providers) {
                Option(key in selected, label(key), ready && panel.owner && (method.available || method.enabled)) { checked ->
                    selected = if (checked) selected + key else selected - key
                }
                if (!method.available) {
                    Text(method.reason ?: stringResource(R.string.method_unavailable), style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (method.enabled && panel.owner) Text(stringResource(R.string.method_cannot_restore), style = type.bodySmall)
                }
            }
            if (selected.isEmpty()) Text(stringResource(R.string.method_last), color = palette.error)
            TextButton(settings::open, enabled = ready) { Text(stringResource(R.string.refresh)) }
        } }, confirmButton = {
            if (panel.owner) TextButton({ review = true }, enabled = canSave) { Text(stringResource(R.string.joining_review)) }
        }, dismissButton = { TextButton(back, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}
