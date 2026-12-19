package chat.rill.android.workspace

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
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

private val BotKind.label get() = when (this) {
    BotKind.Incoming -> R.string.incoming_bot
    BotKind.Outgoing -> R.string.outgoing_bot
    else -> R.string.generic_bot
}

@Composable
internal fun CreateBotDialog(state: BotSetup, panel: UsersPanel, users: OrganizationUsers, view: (Long) -> Unit) {
    val bots = users.bots
    val input = state.input
    val outgoing = input.kind == BotKind.Outgoing
    val busy = state.loading || state.saving || panel.loading
    val created = state.created
    val error = panel.problem ?: state.problem
    val allowed = state.kinds.isNotEmpty() && state.domain == panel.botDomain
    AlertDialog(onDismissRequest = bots::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false,
            securePolicy = if (outgoing) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text(stringResource(if (created != null) R.string.bot_added else R.string.add_bot), style = type.titleLarge) },
        text = { key(created) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                created != null -> {
                    Text(stringResource(R.string.user_identity, input.name.trim(), created), style = type.titleSmall)
                    Text(input.email(state.domain))
                    Text(stringResource(when {
                        outgoing -> R.string.bot_added_outgoing
                        panel.level >= 463 -> R.string.bot_added_note
                        else -> R.string.bot_added_legacy
                    }))
                }
                error != null -> {
                    ProblemText(error)
                    TextButton({ if (panel.problem != null) users.open() else bots.reload() }) { Text(stringResource(R.string.retry)) }
                }
                !allowed -> if (!busy) Text(stringResource(if (state.domain == panel.botDomain) R.string.no_bot_permission else R.string.user_changed))
                else -> {
                    state.failed?.let { ProblemText(it) }
                    SelectSetting(R.string.bot_type, input.kind, state.kinds, !busy && (state.kinds.size > 1 || input.kind !in state.kinds),
                        { stringResource(it.label) }) { if (it != input.kind) bots.edit(input.copy(kind = it, url = "")) }
                    val note = when {
                        input.kind !in state.kinds -> R.string.bot_type_unavailable
                        outgoing -> R.string.outgoing_note
                        input.kind == BotKind.Incoming -> R.string.incoming_note
                        else -> R.string.generic_note
                    }
                    Text(stringResource(note), style = type.bodyMedium)
                    Field(input.name, { bots.edit(input.copy(name = it)) }, stringResource(R.string.bot_name_hint),
                        label = stringResource(R.string.bot_name), enabled = !busy)
                    if (input.name.isNotEmpty()) {
                        if (!validFullName(input.name)) Text(stringResource(R.string.name_invalid), style = type.bodySmall, color = palette.error)
                        else if (state.nameUsed(panel.users)) Text(stringResource(R.string.bot_name_taken), style = type.bodySmall, color = palette.error)
                    }
                    BotUsernameField(input.username, state.domain, !busy) { bots.edit(input.copy(username = it)) }
                    if (state.emailUsed(panel.users)) Text(stringResource(R.string.bot_address_taken), style = type.bodySmall, color = palette.error)
                    if (outgoing) {
                        SelectSetting(R.string.webhook_format, input.format, WebhookFormat.entries, !busy,
                            { stringResource(if (it == WebhookFormat.Zulip) R.string.zulip_format else R.string.slack_format) }) {
                            bots.edit(input.copy(format = it))
                        }
                        Field(input.url, { bots.edit(input.copy(url = it)) }, stringResource(R.string.webhook_url_hint),
                            label = stringResource(R.string.webhook_url), enabled = !busy,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                        if (input.url.isNotEmpty() && !input.validUrl) Text(stringResource(R.string.webhook_invalid), style = type.bodySmall, color = palette.error)
                    }
                }
            }
        } } }, confirmButton = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            if (created != null) TextButton({ view(created) }) { Text(stringResource(R.string.view_bot)) }
            else if (allowed && error == null) TextButton({
                keyboard?.hide()
                focus.clearFocus()
                bots.create()
            }, enabled = state.ready(panel)) { Text(stringResource(R.string.add_bot)) }
        }, dismissButton = { TextButton(bots::close, enabled = !state.saving) {
            Text(stringResource(if (created == null) R.string.cancel else R.string.close))
        } })
}
