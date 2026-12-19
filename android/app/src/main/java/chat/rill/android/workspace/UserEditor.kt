package chat.rill.android.workspace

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
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val UserAction.label get() = when (this) {
    UserAction.Rename -> R.string.change_name
    UserAction.ChangeRole -> R.string.change_role
}

@Composable
internal fun UserEditor(panel: UsersPanel, editor: UserEdit, me: Long, users: OrganizationUsers) {
    val target = editor.target
    val person = target.person
    val allowed = editor.action in panel.actions(me, target)
    val enabled = allowed && !panel.loading && !editor.saving
    val roles = panel.roles(me, target)
    var role by remember { mutableStateOf(target.role) }
    var name by remember { mutableStateOf(person.name) }
    val change = when (editor.action) {
        UserAction.Rename -> UserMutation.Rename(name.trim()).takeIf { validFullName(it.name) && it.name != person.name }
        UserAction.ChangeRole -> UserMutation.ChangeRole(role).takeIf { role != target.role && role in roles }
    }
    AlertDialog(onDismissRequest = users::cancel, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(editor.action.label), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.user_identity, person.name, person.id), style = type.titleSmall)
            if (panel.loading || editor.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!allowed) Text(stringResource(R.string.user_changed), color = palette.error)
            else when (editor.action) {
                UserAction.Rename -> {
                    Field(name, { name = it }, stringResource(R.string.full_name), label = stringResource(R.string.full_name), enabled = enabled)
                    if (!validFullName(name)) Text(stringResource(R.string.name_invalid), color = palette.error, style = type.bodySmall)
                }
                UserAction.ChangeRole -> {
                    Text(stringResource(R.string.current_role, stringResource(requireNotNull(target.role.label))), style = type.bodyMedium)
                    SelectSetting(R.string.new_role, role, roles, enabled, { stringResource(requireNotNull(it.label)) }) { role = it }
                    if (role != target.role) {
                        val note = when {
                            role !in roles -> R.string.user_changed
                            person.id == me -> R.string.self_role_note
                            role == UserRole.Owner -> R.string.owner_role_note
                            role == UserRole.Administrator -> R.string.admin_role_note
                            target.role == UserRole.Guest -> R.string.guest_upgrade_note
                            else -> R.string.role_note
                        }
                        Text(stringResource(note), style = type.bodyMedium)
                    }
                }
            }
            editor.problem?.let { ProblemText(it) }
        } }, confirmButton = {
            val focus = LocalFocusManager.current
            TextButton({ focus.clearFocus(); change?.let(users::save) }, enabled = enabled && change != null) {
                Text(stringResource(R.string.save))
            }
        }, dismissButton = { TextButton(users::cancel, enabled = !editor.saving) { Text(stringResource(R.string.cancel)) } })
}
