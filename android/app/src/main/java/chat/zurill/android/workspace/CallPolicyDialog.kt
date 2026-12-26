package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CallPolicyDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, close: () -> Unit) {
    val current = panel.calls ?: return
    val ready = !panel.saving && !panel.loading
    var provider by remember(current) { mutableStateOf(current.provider) }
    var custom by remember(current) { mutableStateOf(current.customJitsi != null || current.defaultJitsi == null) }
    var address by remember(current) { mutableStateOf(current.customJitsi.orEmpty()) }
    var review by remember(panel.revision, ready) { mutableStateOf(false) }
    var discard by remember(current) { mutableStateOf(false) }
    val jitsi = provider == CallProvider.Jitsi
    val next = current.copy(provider = provider, customJitsi = when {
        !jitsi || !current.canCustomize -> current.customJitsi
        custom -> address.takeUnless { it.isEmpty() && current.defaultJitsi == null }
        else -> null
    })
    val canSave = ready && current.allows(next)
    fun back() {
        when {
            panel.saving -> return
            discard -> discard = false
            review -> review = false
            next != current -> discard = true
            else -> close()
        }
    }
    val scroll = rememberScrollState()
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(when {
            discard -> R.string.call_discard
            review -> R.string.call_review_title
            else -> R.string.call_provider
        }), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(if (review || discard) rememberScrollState() else scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            if (!discard) {
                Text(stringResource(R.string.call_scope), style = type.bodyMedium, color = palette.onSurfaceVariant)
                if (review) {
                    ProviderSummary(stringResource(R.string.call_before), current)
                    HorizontalDivider(color = palette.outlineVariant)
                    ProviderSummary(stringResource(R.string.call_after), next)
                } else {
                    Column(Modifier.selectableGroup()) {
                        for (choice in current.available.sortedBy { it?.label.orEmpty() }) {
                            val selected = provider == choice
                            val disabled = choice == CallProvider.Jitsi && current.jitsiUnavailable
                            HorizontalDivider(color = palette.outlineVariant)
                            Row(Modifier.fillMaxWidth().selectable(selected, ready && !disabled, Role.RadioButton) { provider = choice }
                                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                RadioButton(selected, onClick = null, enabled = ready && !disabled)
                                Column {
                                    Text(choice?.label ?: stringResource(R.string.call_none), style = type.bodyLarge)
                                    if (disabled) Text(stringResource(R.string.call_unavailable), style = type.bodySmall)
                                }
                            }
                        }
                    }
                    if (jitsi && !current.canCustomize) {
                        current.defaultJitsi?.let { Text(stringResource(R.string.call_default, it), style = type.bodyMedium) }
                    } else if (jitsi) {
                        HorizontalDivider(color = palette.outlineVariant)
                        val default = current.defaultJitsi
                        if (default == null) Text(stringResource(R.string.call_missing), style = type.bodyMedium)
                        else Row(Modifier.fillMaxWidth().toggleable(custom, ready, Role.Checkbox) { custom = it }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Checkbox(custom, onCheckedChange = null, enabled = ready)
                            Text(stringResource(R.string.call_custom), style = type.bodyLarge)
                        }
                        if (custom) {
                            Field(address, { address = it }, stringResource(R.string.call_example), label = stringResource(R.string.call_server),
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = ready)
                            if (address.isNotEmpty() && !CallPolicy.validJitsi(address)) {
                                // The keyboard can leave only the first line of the error visible.
                                LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                                Text(stringResource(R.string.call_invalid), style = type.bodySmall, color = palette.error)
                            }
                        } else Text(stringResource(R.string.call_default, default.orEmpty()), style = type.bodyMedium)
                    }
                }
                if (provider == null) Text(stringResource(R.string.call_disabled), style = type.bodyMedium)
            }
        } }, confirmButton = {
            when {
                discard -> TextButton(close) { Text(stringResource(R.string.discard)) }
                review -> TextButton({ settings.changeCalls(panel, next) }, enabled = canSave) { Text(stringResource(R.string.save)) }
                else -> TextButton({ review = true }, enabled = canSave) { Text(stringResource(R.string.review_changes)) }
            }
        }, dismissButton = {
            TextButton(::back, enabled = !panel.saving) { Text(stringResource(if (discard) R.string.keep_editing else R.string.back)) }
        })
}

@Composable
private fun ProviderSummary(label: String, policy: CallPolicy) {
    Text(label, style = type.titleSmall, color = palette.onSurfaceVariant)
    Text(policy.provider?.label ?: stringResource(R.string.call_none), style = type.titleMedium)
    if (policy.provider == CallProvider.Jitsi) {
        val url = policy.jitsi
        Text(if (url == null) stringResource(if (policy.canCustomize) R.string.call_missing else R.string.call_unavailable) else stringResource(
            if (policy.customJitsi == null) R.string.call_default else R.string.call_custom_address, url), style = type.bodyMedium)
    }
}
