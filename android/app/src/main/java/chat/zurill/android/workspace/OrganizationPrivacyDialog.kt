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

private val OrganizationPrivacy.label get() = when (this) {
    OrganizationPrivacy.ReceiptAccess -> R.string.receipt_access
    OrganizationPrivacy.ShareReceipts -> R.string.share_read_receipts
    OrganizationPrivacy.Presence -> R.string.default_presence
    OrganizationPrivacy.ChannelTyping -> R.string.default_channel_typing
    OrganizationPrivacy.DirectTyping -> R.string.default_direct_typing
    OrganizationPrivacy.ReceiveTyping -> R.string.receive_typing
}

@Composable
internal fun OrganizationPrivacyDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String, back: () -> Unit) {
    val ready = !panel.saving && !panel.loading
    val scroll = rememberScrollState()
    var review by remember(panel) { mutableStateOf<OrganizationPrivacy?>(null) }
    val access = OrganizationPrivacy.ReceiptAccess
    review?.let { setting ->
        val next = !panel.privacy.getValue(setting)
        AlertDialog(onDismissRequest = { review = null }, containerColor = palette.surface,
            title = { Text(stringResource(if (setting == access) R.string.organization_privacy else R.string.new_user_defaults), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(R.string.privacy_review, stringResource(setting.label),
                    stringResource(if (next) R.string.enabled else R.string.disabled)), style = type.bodyLarge)
                Text(stringResource(when {
                    setting != access -> R.string.new_user_defaults_hint
                    next -> R.string.receipt_access_on
                    else -> R.string.receipt_access_off
                }))
            } }, confirmButton = { TextButton({ review = null; settings.changePrivacy(panel, setting) }, enabled = ready) {
                Text(stringResource(R.string.save))
            } }, dismissButton = { TextButton({ review = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = { if (!panel.saving) back() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.organization_privacy), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            panel.privacy[access]?.let { enabled ->
                Option(enabled, access.label, ready) { review = access }
                Text(stringResource(if (enabled) R.string.receipt_access_on else R.string.receipt_access_off),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = palette.outlineVariant)
            }
            if (panel.privacy.keys.any { it != access }) {
                Text(stringResource(R.string.new_user_defaults), style = type.titleMedium)
                Text(stringResource(R.string.new_user_defaults_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                for (key in OrganizationPrivacy.entries) {
                    if (key == access) continue
                    val value = panel.privacy[key] ?: continue
                    Option(value, key.label, ready) { review = key }
                }
            }
        } }, confirmButton = { TextButton(back, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}
