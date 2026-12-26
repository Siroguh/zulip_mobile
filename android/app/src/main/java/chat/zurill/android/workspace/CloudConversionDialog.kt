package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.account.Session
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CloudExpiryNotice(editor: CloudConversion, session: Session) {
    val current by editor.warning.collectAsStateWithLifecycle()
    val warning = current ?: return
    val org = warning.expiry.organization
    if (org.workspace != session.accounts.firstOrNull()?.id) return
    Surface(color = palette.errorContainer, contentColor = palette.onErrorContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(stringResource(if (warning.expired) R.string.cloud_expired else R.string.cloud_expiry,
                    LocalClock.current.exact(org.deadline).replace('\n', ' ')), style = type.labelLarge)
                if (warning.needsEmail) Text(stringResource(R.string.cloud_add_email), style = type.bodySmall)
                if (warning.failed) Text(stringResource(R.string.cloud_check_failed), style = type.bodySmall)
            }
            if (warning.owner) TextButton({ editor.open(warning) }, enabled = !session.busy) { Text(stringResource(R.string.cloud_convert)) }
            else if (warning.failed) TextButton(editor::refresh, enabled = !session.busy) { Text(stringResource(R.string.retry)) }
        }
    }
}

@Composable
internal fun CloudConversionDialog(editor: CloudConversion, session: Session, signOut: () -> Unit) {
    val current by editor.panel.collectAsStateWithLifecycle()
    val panel = current ?: return
    val org = panel.organization
    val account = session.accounts.firstOrNull()?.takeIf { it.id == org.workspace } ?: return
    val stage = panel.stage
    val busy = session.busy || stage in setOf(ConversionStage.Checking, ConversionStage.Verifying, ConversionStage.Sending)
    AlertDialog(onDismissRequest = editor::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (stage == ConversionStage.Done) R.string.cloud_permanent else R.string.cloud_convert_title),
            style = type.titleLarge) },
        text = { key(stage) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OrganizationProfile.loginName(org.name)?.let { Text(it, style = type.titleMedium) }
                Text(account.email, style = type.bodyMedium, color = palette.onSurfaceVariant)
                Text(org.workspace.origin, style = type.bodyMedium)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                when (stage) {
                    ConversionStage.Done -> {
                        Text(stringResource(R.string.cloud_sign_in, panel.destination.orEmpty()))
                        session.problem?.let { ProblemText(it) }
                    }
                    ConversionStage.Unconfirmed -> Text(stringResource(R.string.cloud_unconfirmed, panel.destination.orEmpty()), color = palette.error)
                    ConversionStage.Changed -> Text(stringResource(R.string.organization_changed), color = palette.error)
                    else -> {
                        Text(stringResource(R.string.cloud_expiry, LocalClock.current.exact(org.deadline)), color = palette.error)
                        if (stage == ConversionStage.Edit || stage == ConversionStage.Checking) {
                            val label = stringResource(R.string.cloud_subdomain)
                            Field(panel.label, editor::edit, label, label = label, enabled = !busy,
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                            Text(stringResource(R.string.cloud_label_rules), style = type.bodySmall,
                                color = if (panel.label.isNotEmpty() && panel.destination == null) palette.error else palette.onSurfaceVariant)
                            if (panel.unavailable) Text(stringResource(R.string.cloud_taken), color = palette.error)
                            panel.problem?.let { ProblemText(it) }
                        } else Text(stringResource(R.string.cloud_consequences))
                        panel.destination?.let { Text(stringResource(R.string.cloud_new_address, it), style = type.titleMedium) }
                    }
                }
            }
        } }, confirmButton = {
            when (stage) {
                ConversionStage.Edit -> TextButton({ editor.review(panel) }, enabled = !busy && panel.destination != null && !panel.unavailable) {
                    Text(stringResource(R.string.cloud_review))
                }
                ConversionStage.Review -> TextButton({ editor.convert(panel) }, enabled = !busy) { Text(stringResource(R.string.cloud_convert)) }
                ConversionStage.Done -> TextButton(signOut, enabled = !busy) { Text(stringResource(R.string.sign_out)) }
                else -> Unit
            }
        }, dismissButton = {
            if (stage != ConversionStage.Done && stage != ConversionStage.Sending) TextButton(editor::back) {
                Text(stringResource(when (stage) {
                    ConversionStage.Review -> R.string.back
                    ConversionStage.Changed, ConversionStage.Unconfirmed -> R.string.close
                    else -> R.string.cancel
                }))
            }
        })
}
