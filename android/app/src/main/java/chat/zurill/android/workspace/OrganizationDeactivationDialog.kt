package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.Session
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun OrganizationDeactivationDialog(panel: ClosurePanel, editor: OrganizationDeactivation, session: Session, signOut: () -> Unit) {
    val stage = panel.stage
    val done = stage == ClosureStage.Done
    val busy = stage == ClosureStage.Submitting || stage == ClosureStage.Loading || session.busy
    AlertDialog(onDismissRequest = editor::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (done) R.string.org_deactivated else R.string.org_deactivate), style = type.titleLarge) },
        text = { key(stage) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(panel.name, style = type.titleMedium)
                Text(panel.host, style = type.bodyMedium, color = palette.onSurfaceVariant)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                when (stage) {
                    ClosureStage.Loading -> Unit
                    ClosureStage.Changed -> panel.problem?.let { ProblemText(it) }
                        ?: Text(stringResource(R.string.organization_changed), color = palette.error)
                    ClosureStage.Unconfirmed -> Text(stringResource(R.string.org_deactivate_uncertain), color = palette.error)
                    ClosureStage.Done -> session.problem?.let { ProblemText(it) }
                    else -> {
                        Text(stringResource(if (session.demo) R.string.deactivate_demo else R.string.org_deactivate_warning))
                        if (stage == ClosureStage.Choose) DeletionChoices(panel, editor)
                        else {
                            val days = panel.days
                            Text(when (days) {
                                null -> stringResource(R.string.org_review_keep)
                                0 -> stringResource(R.string.org_review_now)
                                else -> pluralStringResource(R.plurals.org_review_days, days, days)
                            }, color = if (days == 0) palette.error else palette.onSurface)
                            if (stage == ClosureStage.Review) {
                                Field(panel.confirmation, editor::confirm, panel.host, label = stringResource(R.string.org_confirm_host, panel.host),
                                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                                if (panel.confirmation.isNotEmpty() && !panel.confirmed)
                                    Text(stringResource(R.string.org_host_mismatch), color = palette.error, style = type.bodySmall)
                            }
                        }
                    }
                }
            }
        } }, confirmButton = {
            when (stage) {
                ClosureStage.Choose -> TextButton(editor::review, enabled = !busy && panel.valid) { Text(stringResource(R.string.review_deactivation)) }
                ClosureStage.Review -> TextButton({ editor.submit(panel, signOut) }, enabled = !busy && panel.confirmed,
                    colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) {
                    Text(stringResource(if (panel.days == 0) R.string.org_delete_confirm else R.string.org_deactivate))
                }
                ClosureStage.Done -> TextButton(signOut, enabled = !busy) { Text(stringResource(R.string.sign_out)) }
                else -> Unit
            }
        }, dismissButton = {
            if (!panel.locked) TextButton(editor::back) {
                Text(stringResource(if (stage == ClosureStage.Choose || stage == ClosureStage.Loading) R.string.cancel else R.string.back))
            }
        })
}

@Composable
private fun DeletionChoices(panel: ClosurePanel, editor: OrganizationDeactivation) {
    val limits = panel.policy ?: return
    val min = limits.minimum ?: 1
    val max = limits.maximum
    Text(stringResource(R.string.org_deletion_prompt), style = type.titleSmall)
    if (limits.demoDeadline != null) Text(stringResource(R.string.org_demo_deadline), style = type.bodySmall)
    @Composable fun choice(value: DeletionChoice, label: Int) {
        RuleChoice(stringResource(label), panel.choice == value, true) { editor.choose(value) }
    }
    if (limits.allows(null)) choice(DeletionChoice.Keep, R.string.org_keep_data)
    if (limits.allows(min)) choice(DeletionChoice.Later, R.string.org_delete_later)
    if (panel.choice == DeletionChoice.Later) {
        val label = stringResource(R.string.org_delete_days)
        Field(panel.input, { editor.choose(DeletionChoice.Later, it) }, label, label = label,
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
        Text(if (max == null) stringResource(R.string.org_delete_min, min) else stringResource(R.string.org_delete_range, min, max),
            style = type.bodySmall, color = if (panel.input.isNotEmpty() && !panel.valid) palette.error else palette.onSurfaceVariant)
    }
    if (limits.allows(0)) choice(DeletionChoice.Immediately, R.string.org_delete_now)
}
