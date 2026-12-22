package chat.rill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.account.LOCAL_WORKSPACES
import chat.rill.android.account.Session
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun AccountDetailsDialog(panel: AccountPanel, account: AccountDetails, organization: String, session: Session,
                                  signOut: () -> Unit, signInAgain: () -> Unit) {
    val demo = LOCAL_WORKSPACES && session.demo
    val rules by account.rules.collectAsStateWithLifecycle()
    val keys by account.keys.state.collectAsStateWithLifecycle()
    val storage by account.botStorage.state.collectAsStateWithLifecycle()
    storage?.let {
        BotStorageDialog(it, account.botStorage, panel.profile?.person?.name.orEmpty(), organization)
        return
    }
    val notice by account.keys.notice.collectAsStateWithLifecycle()
    keys?.let {
        PersonalKeyDialog(it, account.keys, organization, rules, demo)
        return
    }
    val profile = panel.profile
    val field = panel.field
    if (panel.deactivation != null && profile != null) {
        val done = panel.deactivation == Deactivation.Done
        val busy = panel.busy || session.busy
        AlertDialog(onDismissRequest = account::back, containerColor = palette.surface,
            title = { Text(stringResource(if (done) R.string.account_deactivated else R.string.deactivate_account), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(profile.email ?: profile.person.name, style = type.titleSmall)
                Text(organization, style = type.bodyMedium)
                if (!done) Text(stringResource(if (demo) R.string.deactivate_demo else R.string.confirm_deactivate_account))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                (if (done) session.problem else panel.problem)?.let { ProblemText(it) }
            } },
            confirmButton = { TextButton({ if (done) signOut() else account.deactivate(signOut) },
                enabled = !busy && panel.problem !in listOf(Problem.LastOwner, Problem.LastUser),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) {
                Text(stringResource(if (done) R.string.sign_out else R.string.deactivate_account))
            } }, dismissButton = {
                if (!done) TextButton(account::back, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            })
        return
    }
    if (profile != null && field != null) {
        key(field) { AccountEdit(panel, profile, field, account, rules, demo) }
        return
    }
    AlertDialog(onDismissRequest = account::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.account_details), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!demo && (notice == KeyNotice.Unconfirmed || notice == KeyNotice.NotSaved ||
                    panel.problem == Problem.Credentials)) {
                ActionButton(stringResource(R.string.sign_in_again), !session.busy, secondary = true, onClick = signInAgain)
            }
            notice?.let {
                val message = when (it) {
                    KeyNotice.Unconfirmed -> R.string.personal_key_unconfirmed
                    KeyNotice.NotSaved -> R.string.personal_key_storage
                    KeyNotice.Replaced -> if (demo) R.string.personal_key_demo_done else R.string.personal_key_done
                }
                Text(stringResource(message), color = if (it == KeyNotice.Replaced) palette.onSurface else palette.error)
                TextButton(account.keys::dismissNotice) { Text(stringResource(R.string.dismiss)) }
            }
            panel.problem?.let {
                ProblemText(it)
                TextButton(account::open) { Text(stringResource(R.string.retry)) }
            }
            panel.completed?.let { saved ->
                val message = when (saved) {
                    AccountField.Name -> R.string.name_changed
                    AccountField.Email -> if (demo) R.string.demo_email_requested else R.string.email_requested
                    AccountField.Password -> if (demo) R.string.demo_password_changed else R.string.password_changed
                }
                Text(stringResource(message), Modifier.padding(bottom = 12.dp), style = type.bodyMedium, color = palette.onSurface)
            }
            if (profile != null) {
                @Composable fun row(label: Int, value: String?, item: AccountField) {
                    val allowed = rules.allows(profile, item)
                    Row(Modifier.fillMaxWidth().then(if (allowed) Modifier.clickable(!panel.busy) { account.edit(item) } else Modifier)
                        .heightIn(min = 56.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(label), style = type.titleSmall, color = palette.onSurface)
                            value?.let { Text(it, style = type.bodyMedium) }
                            if (!allowed) Text(stringResource(R.string.managed_field), style = type.bodySmall, color = palette.onSurfaceVariant)
                        }
                        if (allowed) Symbol(R.drawable.ms_chevron_right)
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                }
                row(R.string.full_name, profile.person.name, AccountField.Name)
                profile.email?.let { row(R.string.email, it, AccountField.Email) }
                if (rules.password) row(R.string.change_password, null, AccountField.Password)
                if (profile.active && profile.role == UserRole.Bot) {
                    ActionButton(stringResource(R.string.bot_storage), !panel.busy && !session.busy && panel.problem == null,
                        secondary = true, onClick = account::openBotStorage)
                } else if (profile.active) {
                    Row(Modifier.fillMaxWidth().clickable(!panel.busy && !session.busy && panel.problem == null, onClick = account::openKeys)
                        .heightIn(min = 56.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.personal_key), Modifier.weight(1f), style = type.titleSmall)
                        Symbol(R.drawable.ms_chevron_right)
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                }
                if (profile.active) TextButton(account::confirmDeactivation, enabled = !panel.busy && !session.busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = palette.error), contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.deactivate_account))
                }
            }
            if (rules.featureLevel > 0) {
                Text(stringResource(R.string.server_version, rules.version ?: if (demo) stringResource(R.string.demo_server) else "—",
                    rules.featureLevel), Modifier.padding(top = 16.dp), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        } }, confirmButton = { TextButton(account::back) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun AccountEdit(panel: AccountPanel, profile: Profile, field: AccountField, account: AccountDetails,
                        rules: AccountRules, demo: Boolean) {
    val password = field == AccountField.Password
    val allowed = rules.allows(profile, field)
    val enabled = allowed && !panel.busy
    var input by remember { mutableStateOf(if (field == AccountField.Name) profile.person.name else "") }
    var old by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    if (password) LifecycleEventEffect(Lifecycle.Event.ON_STOP) { old = ""; input = ""; repeat = "" }
    val title = when (field) {
        AccountField.Name -> R.string.change_name
        AccountField.Email -> R.string.change_email
        AccountField.Password -> R.string.change_password
    }
    val invalid = when (field) {
        AccountField.Name -> if (validFullName(input)) null else R.string.name_invalid
        AccountField.Email -> if (input.isBlank() || validNewEmail(input)) null else R.string.email_invalid
        AccountField.Password -> when {
            input.isNotEmpty() && input == old -> R.string.password_same
            repeat.isNotEmpty() && input != repeat -> R.string.password_mismatch
            else -> null
        }
    }
    val ready = enabled && invalid == null && when (field) {
        AccountField.Name -> input.trim() != profile.person.name
        AccountField.Email -> input.isNotBlank() && !input.trim().equals(profile.email, true)
        AccountField.Password -> old.isNotEmpty() && input == repeat && rules.validPassword(input)
    }
    AlertDialog(onDismissRequest = account::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false,
            securePolicy = if (password) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!allowed) Text(stringResource(R.string.managed_field), color = palette.error)
            else when (field) {
                AccountField.Name -> Field(input, { input = it }, stringResource(R.string.full_name), label = stringResource(R.string.full_name),
                    enabled = enabled, keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Words))
                AccountField.Email -> {
                    Text(stringResource(R.string.email_change_hint, profile.email.orEmpty()), style = type.bodyMedium)
                    Field(input, { input = it }, stringResource(R.string.email_hint), label = stringResource(R.string.new_email),
                        enabled = enabled, keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false))
                    if (LOCAL_WORKSPACES && demo) Text(stringResource(R.string.demo_email_hint), style = type.bodySmall)
                }
                AccountField.Password -> {
                    if (LOCAL_WORKSPACES && demo) Text(stringResource(R.string.demo_password_hint), style = type.bodySmall)
                    @Composable fun secret(label: Int, hint: Int, value: String, change: (String) -> Unit) {
                        Field(value, change, stringResource(hint), label = stringResource(label), enabled = enabled,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false,
                                imeAction = if (label == R.string.repeat_password) ImeAction.Done else ImeAction.Next),
                            transformation = PasswordVisualTransformation())
                    }
                    secret(R.string.current_password, R.string.password_hint, old) { old = it }
                    secret(R.string.new_password, R.string.new_password_hint, input) { input = it }
                    val maximum = rules.maximum
                    Text(if (maximum == null) stringResource(R.string.password_minimum, rules.minimum)
                        else stringResource(R.string.password_range, rules.minimum, maximum), style = type.bodySmall,
                        color = if (input.isNotEmpty() && !rules.validPassword(input)) palette.error else palette.onSurfaceVariant)
                    secret(R.string.repeat_password, R.string.repeat_password_hint, repeat) { repeat = it }
                }
            }
            invalid?.let { Text(stringResource(it), style = type.bodySmall, color = palette.error) }
            panel.problem?.let { problem ->
                if (problem == Problem.Server) Text(stringResource(when (field) {
                    AccountField.Name -> R.string.name_rejected
                    AccountField.Email -> R.string.email_rejected
                    AccountField.Password -> R.string.password_rejected
                }), color = palette.error, style = type.bodyMedium) else ProblemText(problem)
            }
        } }, confirmButton = {
            val focus = LocalFocusManager.current
            TextButton({
                focus.clearFocus()
                when (field) {
                    AccountField.Name -> account.saveName(input)
                    AccountField.Email -> account.requestEmail(input)
                    AccountField.Password -> account.savePassword(old, input)
                }
            }, enabled = ready) { Text(stringResource(if (field == AccountField.Email) R.string.send_confirmation else R.string.save)) }
        },
        dismissButton = { TextButton(account::back, enabled = !panel.busy) { Text(stringResource(R.string.cancel)) } })
}
