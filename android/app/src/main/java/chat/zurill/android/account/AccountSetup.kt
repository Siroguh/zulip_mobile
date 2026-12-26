package chat.zurill.android.account

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.server.AccountPage
import chat.zurill.server.LoginServer

internal enum class Setup(val title: Int, val note: Int) {
    Invite(R.string.setup_invite, R.string.setup_invite_note),
    Join(R.string.setup_join, R.string.setup_join_note),
    Find(R.string.setup_find, R.string.setup_find_note),
    Create(R.string.setup_create, R.string.setup_create_note),
    Register(R.string.setup_signup, R.string.setup_join_note),
    Reset(R.string.setup_reset, R.string.setup_reset_note),
}

internal class SetupRequest(val initial: Setup? = null, val invitation: AccountPage? = null)

@Composable
internal fun AccountSetup(server: LoginServer?, address: String, request: SetupRequest,
                          close: () -> Unit, open: (AccountPage, Boolean) -> Unit) {
    val initial = request.initial
    val invitation = request.invitation
    var selected by remember { mutableStateOf(initial) }
    val action = selected
    if (action == null) {
        AlertDialog(onDismissRequest = close, containerColor = palette.surface,
            title = { Text(stringResource(R.string.setup_title), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (choice in listOf(Setup.Invite, Setup.Join, Setup.Find, Setup.Create)) {
                    ActionButton(stringResource(choice.title), secondary = true) { selected = choice }
                }
            } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
        return
    }
    val invite = action == Setup.Invite
    val chooseHost = action == Setup.Find || action == Setup.Create
    var custom by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf<AccountPage?>(null) }
    var input by remember { mutableStateOf(if (action == Setup.Join && !AccountPage.resemblesInvitation(address)) address else "") }
    var failed by remember { mutableStateOf(false) }
    if (invite) LifecycleEventEffect(Lifecycle.Event.ON_STOP) { close() }
    val host = if (chooseHost && !custom) AccountPage.cloud else input
    val target = when (action) {
        Setup.Invite -> invitation ?: AccountPage.invitation(input)
        Setup.Join -> AccountPage.join(input)
        Setup.Find -> AccountPage.find(host)
        Setup.Create -> AccountPage.create(host)
        Setup.Register -> provider ?: server?.registration
        Setup.Reset -> server?.resetPassword
    }
    fun back() { if (initial == null) selected = null else close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false,
            securePolicy = if (invite) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text(stringResource(action.title), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            target?.takeIf { server != null }?.let { Text(it.origin, style = type.titleMedium) }
            if (action == Setup.Register && server != null && server.providers.any { it.signup != null }) {
                Column(Modifier.selectableGroup()) {
                    SetupChoice(stringResource(R.string.setup_default), provider == null) { provider = null; failed = false }
                    for (method in server.providers) method.signup?.let { page ->
                        SetupChoice(stringResource(R.string.setup_provider, method.label), provider === page) {
                            provider = page
                            failed = false
                        }
                    }
                }
            }
            if (chooseHost) Column(Modifier.selectableGroup()) {
                for (selfHosted in listOf(false, true)) {
                    SetupChoice(stringResource(if (selfHosted) R.string.setup_host else R.string.setup_cloud), custom == selfHosted) {
                        custom = selfHosted
                        failed = false
                    }
                }
            }
            if ((invite && invitation == null) || action == Setup.Join || custom) {
                val label = when {
                    invite -> R.string.setup_link
                    custom -> R.string.setup_server
                    else -> R.string.address
                }
                val sensitive = invite || AccountPage.resemblesInvitation(input)
                Field(input, { input = it; failed = false }, stringResource(if (invite) R.string.setup_link_hint else R.string.address_hint),
                    label = stringResource(label), keyboard = KeyboardOptions(keyboardType = if (sensitive) KeyboardType.Password else KeyboardType.Uri),
                    transformation = if (sensitive) PasswordVisualTransformation() else VisualTransformation.None)
                if (input.isNotBlank() && target == null) Text(stringResource(if (invite) R.string.setup_link_error else R.string.address_error),
                    color = palette.error, style = type.bodyMedium)
            }
            target?.takeIf { server == null }?.let { Text(it.origin, style = type.titleMedium) }
            Text(stringResource(action.note), style = type.bodyMedium, color = palette.onSurfaceVariant)
            if (failed) Text(stringResource(R.string.no_browser), color = palette.error)
        } }, confirmButton = { TextButton({
            if (target != null) try {
                open(target, action == Setup.Join || invite)
            } catch (_: RuntimeException) { failed = true }
        }, enabled = target != null) { Text(stringResource(R.string.setup_browser)) } },
        dismissButton = { TextButton(::back) { Text(stringResource(if (initial == null) R.string.back else R.string.cancel)) } })
}

@Composable
private fun SetupChoice(label: String, checked: Boolean, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(checked, role = Role.RadioButton, onClick = select),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(checked, onClick = null)
        Text(label)
    }
}
