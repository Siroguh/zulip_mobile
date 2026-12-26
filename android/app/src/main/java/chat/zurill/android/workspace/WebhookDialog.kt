package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val WebhookFormat.label get() = if (this == WebhookFormat.Zulip) R.string.zulip_format else R.string.slack_format

@Composable
internal fun WebhookFields(input: WebhookConfig, enabled: Boolean, change: (WebhookConfig) -> Unit) {
    SelectSetting(R.string.webhook_format, input.format, WebhookFormat.entries, enabled, { stringResource(it.label) }) {
        change(input.copy(format = it))
    }
    Field(input.url, { change(input.copy(url = it)) }, stringResource(R.string.webhook_url_hint),
        label = stringResource(R.string.webhook_url), enabled = enabled,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
    if (input.url.isNotEmpty() && !input.valid) Text(stringResource(R.string.webhook_invalid), style = type.bodySmall, color = palette.error)
}

@Composable
internal fun WebhookDialog(panel: UsersPanel, editor: UserEdit, allowed: Boolean, users: OrganizationUsers) {
    val person = editor.target.person
    val webhook = editor.webhook
    val busy = panel.loading || editor.saving
    val enabled = allowed && !busy && webhook?.conflict == false && panel.problem == null
    var reviewing by remember(webhook?.service?.config) { mutableStateOf(false) }
    fun back() {
        if (editor.saving) return
        if (reviewing) reviewing = false else users.dismissWebhook()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { users.dismissWebhook() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(if (reviewing) R.string.review_webhook else R.string.webhook_settings), style = type.titleLarge) },
        text = { key(reviewing) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.user_identity, person.name, person.id), style = type.titleSmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val error = panel.problem
            when {
                error != null -> {
                    ProblemText(error)
                    TextButton(users::open) { Text(stringResource(R.string.retry)) }
                }
                !allowed -> Text(stringResource(R.string.user_changed), color = palette.error)
                webhook == null -> Unit
                webhook.conflict -> Text(stringResource(R.string.webhook_conflict), color = palette.error)
                reviewing -> {
                    Text(stringResource(R.string.review_webhook_note, stringResource(webhook.input.format.label)))
                    Text(webhook.change.updated.url, style = type.bodyMedium.copy(fontFamily = mono))
                    if (webhook.change.updated.url != webhook.change.original.url) Text(stringResource(R.string.webhook_token_warning))
                }
                else -> {
                    WebhookFields(webhook.input, enabled, users::changeWebhook)
                    HorizontalDivider(color = palette.outlineVariant)
                    Text(stringResource(R.string.webhook_token), style = type.titleSmall)
                    Text(stringResource(R.string.webhook_token_note), style = type.bodyMedium)
                    if (enabled) SensitiveValue(webhook.service.token, false, R.string.show_token, R.string.hide_token, R.string.copy_token, R.string.token_copied)
                }
            }
            editor.problem?.let { ProblemText(it) }
        } } }, confirmButton = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            if (webhook != null && webhook.input.normalized != webhook.service.config && !webhook.conflict && allowed) TextButton({
                keyboard?.hide()
                focus.clearFocus()
                if (reviewing) users.save(webhook.change) else reviewing = true
            }, enabled = enabled && webhook.input.valid) { Text(stringResource(if (reviewing) R.string.save else R.string.review_webhook)) }
        }, dismissButton = { TextButton(::back, enabled = !editor.saving) {
            Text(stringResource(if (reviewing) R.string.back else R.string.close))
        } })
}
