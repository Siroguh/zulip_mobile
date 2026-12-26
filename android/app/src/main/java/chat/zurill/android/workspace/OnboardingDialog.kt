package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun WelcomeSummary(settings: WelcomeSettings, showText: Boolean = false) {
    settings.emails?.let { Text(stringResource(if (it) R.string.welcome_emails_on else R.string.welcome_emails_off), style = type.bodyMedium) }
    settings.message?.let {
        Text(stringResource(if (it.isEmpty()) R.string.welcome_message_off else R.string.welcome_message_on), style = type.bodyMedium)
        if (showText && it.isNotEmpty()) MarkdownReview(it, widgets = false, sourceToggle = true)
    }
}

@Composable
internal fun OnboardingDialog(panel: WelcomeEditor, store: Onboarding, organization: String) {
    val preview = panel.preview
    val title = when {
        preview != null -> R.string.welcome_test
        panel.reviewing -> R.string.review_onboarding
        else -> R.string.onboarding
    }
    val editorScroll = rememberScrollState()
    LaunchedEffect(panel.problem, panel.conflict) {
        if (panel.problem != null || panel.conflict != null) editorScroll.scrollTo(0)
    }
    AlertDialog(onDismissRequest = store::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = {
            val focus = LocalFocusManager.current
            val scroll = if (panel.reviewing || preview != null) rememberScrollState() else editorScroll
            Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.problem?.let { ProblemText(it) }
                if (panel.conflict != null) {
                    Text(stringResource(R.string.welcome_conflict), color = palette.error)
                    TextButton(store::reload, enabled = !panel.busy) { Text(stringResource(R.string.welcome_reload)) }
                }
                when {
                    preview != null -> ReviewBody(preview, LocalConversationLinks.current.origin.removePrefix("https://"), images = true)
                    panel.reviewing -> {
                        Text(organization, style = type.titleMedium)
                        WelcomeSummary(panel.changes, showText = true)
                        if (panel.changes.emails != null) Text(stringResource(R.string.welcome_email_note), style = type.bodySmall)
                        if (panel.changes.message != null) Text(stringResource(R.string.welcome_scope), style = type.bodySmall)
                    }
                    else -> {
                        panel.emails?.let { emails ->
                            Option(emails, R.string.welcome_emails, panel.editable) { store.edit(emails = it) }
                            Text(stringResource(R.string.welcome_email_note), style = type.bodySmall)
                        }
                        if (panel.original.message != null) {
                            Option(panel.custom, R.string.welcome_enable, panel.editable) { store.edit(custom = it) }
                            Text(stringResource(R.string.welcome_scope), style = type.bodySmall)
                            if (panel.custom) {
                                Field(panel.text, { store.edit(text = it) }, stringResource(R.string.invite_welcome_hint),
                                    label = stringResource(R.string.invite_welcome), maxLines = 7, enabled = panel.editable)
                                if (panel.length > 8000) LengthError(8000)
                                DraftPreview(panel.text, widgets = false)
                                if (panel.uncertain) Text(stringResource(R.string.welcome_uncertain), color = palette.error)
                                if (panel.test == null) {
                                    ActionButton(stringResource(R.string.welcome_send_test), panel.editable && panel.validText, secondary = true) {
                                        focus.clearFocus()
                                        store.sendTest()
                                    }
                                } else {
                                    Text(stringResource(R.string.welcome_sent), style = type.bodySmall)
                                    ActionButton(stringResource(R.string.welcome_view), panel.editable, secondary = true, onClick = store::viewTest)
                                }
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            val focus = LocalFocusManager.current
            when {
                preview != null -> TextButton(store::back, enabled = !panel.busy) { Text(stringResource(R.string.back)) }
                panel.reviewing -> TextButton(store::save, enabled = panel.ready) { Text(stringResource(R.string.save)) }
                else -> TextButton({ focus.clearFocus(); store.review() }, enabled = panel.ready) { Text(stringResource(R.string.review_changes)) }
            }
        }, dismissButton = {
            if (preview == null) TextButton(store::back, enabled = !panel.busy) {
                Text(stringResource(if (panel.reviewing) R.string.back else R.string.cancel))
            }
        })
}
