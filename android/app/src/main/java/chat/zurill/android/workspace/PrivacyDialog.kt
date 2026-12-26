package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val Setting.EmailAudience.label get() = when (this) {
    Setting.EmailAudience.Nobody -> R.string.audience_nobody
    Setting.EmailAudience.Admins -> R.string.audience_admins
    Setting.EmailAudience.Moderators -> R.string.audience_moderators
    Setting.EmailAudience.Members -> R.string.audience_members
    Setting.EmailAudience.Everyone -> R.string.audience_everyone
}

@Composable
internal fun PrivacyDialog(typing: Typing, preferences: PreferenceState, rules: MessagePolicy,
                           account: String, settings: Preferences, close: () -> Unit) {
    val set = settings::set
    val state by typing.privacy.collectAsStateWithLifecycle()
    val audience = preferences.emailAudience
    val enabled = state.saving == null && preferences.saving == null
    var pending by remember(audience) { mutableStateOf<Setting.EmailAudience?>(null) }
    var disabling by remember(preferences) { mutableStateOf(false) }
    var consenting by remember(settings, preferences) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    if (consenting && preferences.privateExport == false) {
        AlertDialog(onDismissRequest = { consenting = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.confirm_private_export), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(account, style = type.titleMedium)
                Text(stringResource(R.string.private_export_scope))
                Text(stringResource(R.string.private_export_revoke))
            } }, confirmButton = { TextButton({ consenting = false; settings.allowPrivateExport(preferences) }, enabled = enabled) {
                Text(stringResource(R.string.allow_private_export))
            } }, dismissButton = { TextButton({ consenting = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    if (disabling && preferences.draftSync == true) {
        AlertDialog(onDismissRequest = { disabling = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.stop_draft_sync), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(account, style = type.titleMedium)
                Text(stringResource(R.string.stop_draft_sync_detail))
            } }, confirmButton = { TextButton({ disabling = false; settings.disableDraftSync(preferences) }, enabled = enabled) {
                Text(stringResource(R.string.delete_server_drafts), color = palette.error)
            } }, dismissButton = { TextButton({ disabling = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    pending?.let { choice ->
        AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.share_email), style = type.titleLarge) },
            text = { Text(stringResource(R.string.confirm_email_audience, stringResource(choice.label))) },
            confirmButton = { TextButton({ pending = null; set(Preference.EmailVisibility, choice) }, enabled = enabled) {
                Text(stringResource(R.string.save))
            } }, dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = { if (enabled) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.privacy), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(scroll)) {
            if (state.settings.isEmpty() && audience == null && preferences.draftSync == null && preferences.privateExport == null && !preferences.available(Preference.HideAI))
                Text(stringResource(R.string.settings_unavailable))
            else Text(stringResource(R.string.account_settings_hint), style = type.bodySmall,
                modifier = Modifier.padding(bottom = 10.dp))
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (audience != null) {
                SelectSetting(R.string.email_audience, audience, Setting.EmailAudience.entries, enabled, { stringResource(it.label) }) {
                    if (it > audience) pending = it else set(Preference.EmailVisibility, it)
                }
                if (preferences.failed == Preference.EmailVisibility) preferences.problem?.let { ProblemText(it) }
                HorizontalDivider(color = palette.outlineVariant)
            }
            preferences.privateExport?.let { allowed ->
                Option(allowed, R.string.private_export, enabled) {
                    if (it) consenting = true else set(Preference.PrivateExport, Setting.Toggle(false))
                }
                Text(stringResource(R.string.private_export_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (preferences.failed == Preference.PrivateExport) preferences.problem?.let { ProblemText(it) }
                HorizontalDivider(Modifier.padding(top = 12.dp), color = palette.outlineVariant)
            }
            for (setting in Privacy.entries) {
                val value = state.settings[setting] ?: continue
                val label = when (setting) {
                    Privacy.ChannelTyping -> R.string.channel_typing
                    Privacy.DirectTyping -> R.string.direct_typing
                    Privacy.ReceiveTyping -> R.string.receive_typing
                    Privacy.ReadReceipts -> R.string.share_read_receipts
                    Privacy.Presence -> R.string.share_presence
                }
                Option(value, label, enabled) { typing.setPrivacy(setting, it) }
                if (setting == Privacy.ReadReceipts && rules.level >= 137 && !rules.receipts)
                    Text(stringResource(R.string.receipt_access_off), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            if (preferences.available(Preference.HideAI)) {
                Option(preferences.enabled(Preference.HideAI) == true, R.string.hide_ai, enabled) {
                    set(Preference.HideAI, Setting.Toggle(it))
                }
                if (preferences.failed == Preference.HideAI) preferences.problem?.let { ProblemText(it) }
            }
            preferences.draftSync?.let { sync ->
                HorizontalDivider(color = palette.outlineVariant)
                Option(sync, R.string.draft_sync, enabled) {
                    if (it) set(Preference.DraftSync, Setting.Toggle(true)) else disabling = true
                }
                Text(stringResource(R.string.draft_sync_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (preferences.failed == Preference.DraftSync) preferences.problem?.let { ProblemText(it) }
            }
        } }, confirmButton = { TextButton(close, enabled = enabled) { Text(stringResource(R.string.back)) } })
}
