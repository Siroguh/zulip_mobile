package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val UserAction.label get() = when (this) {
    UserAction.Rename -> R.string.change_name
    UserAction.ChangeRole -> R.string.change_role
    UserAction.Profile -> R.string.edit_profile
    UserAction.Status -> R.string.set_status
    UserAction.Deactivate -> R.string.deactivate_user
    UserAction.Reactivate -> R.string.reactivate_user
    UserAction.DeactivateBot -> R.string.deactivate_bot
    UserAction.ReactivateBot -> R.string.reactivate_bot
    UserAction.BotKey -> R.string.bot_key
    UserAction.BotAddress -> R.string.change_email
    UserAction.BotOwner -> R.string.change_bot_owner
    UserAction.BotPicture -> R.string.profile_picture
    UserAction.Webhook -> R.string.webhook_settings
}

@Composable
internal fun UserEditor(panel: UsersPanel, editor: UserEdit, me: Long, users: OrganizationUsers) {
    val target = editor.target
    val person = target.person
    val allowed = editor.action in panel.actions(me, target)
    if (editor.action == UserAction.BotPicture && allowed) {
        PictureEditor(target.botAvatar, panel.avatarMiB, true, panel.loading || editor.saving, editor.problem,
            { users.previewBotAvatar(target) }, { png -> if (png != null) users.save(BotEdit.Picture(png)) }, users::cancel, person)
        return
    }
    if (editor.action == UserAction.Webhook) {
        WebhookDialog(panel, editor, allowed, users)
        return
    }
    if (editor.action == UserAction.BotOwner) {
        BotOwnerDialog(panel, editor, allowed, users)
        return
    }
    if (editor.action == UserAction.BotKey) {
        BotKeyDialog(panel, editor, allowed, users)
        return
    }
    val status = editor.status
    if (allowed && status != null) {
        StatusDialog(StatusEditor(status.input, editor.saving, editor.problem), users::changeStatus,
            { users.save(UserMutation.Status(status.original, status.value)) }, users::cancel,
            person, panel.loading, status.conflict, status.valid)
        return
    }
    if (allowed && editor.profile != null) {
        val profile = requireNotNull(editor.profile)
        EditProfileDialog(profile.copy(saving = editor.saving), panel.loading || editor.saving, editor.problem, users::changeField,
            { users.save(UserMutation.ProfileData(profile.changes)) }, users::cancel, person, editor.conflict)
        return
    }
    val enabled = allowed && !panel.loading && !editor.saving && editor.problem != Problem.PartialDeactivation
    val roles = panel.roles(me, target)
    val bot = target.role == UserRole.Bot
    val currentRole = target.botRole ?: target.role
    var role by remember { mutableStateOf(currentRole) }
    var username by remember { mutableStateOf(target.botUsername) }
    val domain = remember { panel.botDomain.orEmpty() }
    var name by remember { mutableStateOf(person.name) }
    var removal by remember { mutableStateOf(UserMutation.Deactivate()) }
    var review by remember { mutableStateOf(false) }
    val owner = remember { panel.ownerState(target) }
    val reviewing = review && removal.valid(panel) && allowed
    fun back() {
        if (!editor.saving && reviewing && editor.problem == null) review = false else users.cancel()
    }
    val change = when (editor.action) {
        UserAction.Rename -> if (bot) BotEdit.Name(name.trim()).takeIf { it.valid(panel, me, target, editor.action) }
            else UserMutation.Rename(name.trim()).takeIf { validFullName(it.name) && it.name != person.name }
        UserAction.ChangeRole -> if (bot) BotEdit.Role(role).takeIf { it.valid(panel, me, target, editor.action) }
            else UserMutation.ChangeRole(role).takeIf { role != currentRole && role in roles }
        UserAction.BotAddress -> BotEdit.Address(username.trim(), domain).takeIf { it.valid(panel, me, target, editor.action) }
        UserAction.Deactivate -> removal.takeIf { it.valid(panel) }
        UserAction.Reactivate -> UserMutation.Reactivate
        UserAction.DeactivateBot -> UserMutation.DeactivateBot
        UserAction.ReactivateBot -> UserMutation.ReactivateBot(owner).takeIf { panel.canRestoreBot && panel.ownerState(target) == owner }
        UserAction.Profile, UserAction.Status, UserAction.BotKey, UserAction.BotOwner, UserAction.Webhook, UserAction.BotPicture -> null
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(editor.action.label), style = type.titleLarge) },
        text = { key(reviewing) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.user_identity, person.name, person.id), style = type.titleSmall)
            if (panel.loading || editor.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            val loadError = panel.problem
            if (loadError != null) {
                ProblemText(loadError)
                TextButton(users::open) { Text(stringResource(R.string.retry)) }
            } else if (editor.problem == Problem.PartialDeactivation) Unit
            else if (!allowed) Text(stringResource(R.string.user_changed), color = palette.error)
            else when (editor.action) {
                UserAction.Rename -> {
                    Field(name, { name = it }, stringResource(R.string.full_name), label = stringResource(R.string.full_name), enabled = enabled)
                    if (!validFullName(name)) Text(stringResource(R.string.name_invalid), color = palette.error, style = type.bodySmall)
                }
                UserAction.ChangeRole -> {
                    Text(stringResource(R.string.current_role, stringResource(requireNotNull(currentRole.label))), style = type.bodyMedium)
                    SelectSetting(R.string.new_role, role, roles, enabled, { stringResource(requireNotNull(it.label)) }) { role = it }
                    if (role != currentRole) {
                        if (bot) Text(stringResource(R.string.bot_role_note), style = type.bodyMedium)
                        val note = when {
                            role !in roles -> R.string.user_changed
                            person.id == me -> R.string.self_role_note
                            role == UserRole.Owner -> R.string.owner_role_note
                            role == UserRole.Administrator -> R.string.admin_role_note
                            currentRole == UserRole.Guest -> R.string.guest_upgrade_note
                            else -> R.string.role_note
                        }
                        Text(stringResource(note), style = type.bodyMedium)
                    }
                }
                UserAction.BotAddress -> {
                    Text(target.botEmail.orEmpty(), style = type.bodyMedium)
                    if (domain != panel.botDomain) Text(stringResource(R.string.user_changed), color = palette.error)
                    else BotUsernameField(username, domain, enabled) { username = it }
                    Text(stringResource(R.string.bot_address_note), style = type.bodyMedium)
                }
                UserAction.Deactivate -> DeactivationOptions(panel, removal, reviewing, enabled) { removal = it; review = false }
                UserAction.Reactivate -> Text(stringResource(R.string.reactivate_note, stringResource(requireNotNull(target.role.label))))
                UserAction.DeactivateBot, UserAction.ReactivateBot -> {
                    Text(botOwnerLabel(panel, target), style = type.bodyMedium)
                    if (!panel.loading) Text(stringResource(when {
                        target.active -> R.string.deactivate_bot_note
                        !panel.canRestoreBot -> R.string.cannot_restore_bot
                        panel.ownerState(target) != owner -> R.string.user_changed
                        owner == BotOwnerState.Unknown -> R.string.unknown_owner_restore
                        owner == BotOwnerState.Unchanged -> R.string.reactivate_bot_note
                        panel.level >= 516 || panel.level == 501 -> R.string.transfer_bot_note
                        else -> R.string.transfer_bot_legacy
                    }))
                }
                UserAction.Profile -> if (editor.conflict) Text(stringResource(R.string.user_changed), color = palette.error)
                UserAction.Status, UserAction.BotKey, UserAction.BotOwner, UserAction.Webhook, UserAction.BotPicture -> Unit
            }
            editor.problem?.let { ProblemText(it) }
        } } }, confirmButton = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            val next = editor.action == UserAction.Deactivate && !reviewing
            val label = when (editor.action) {
                UserAction.Deactivate -> if (next) R.string.review_deactivation else R.string.deactivate_user
                UserAction.Reactivate -> R.string.reactivate_user
                UserAction.DeactivateBot, UserAction.ReactivateBot -> editor.action.label
                else -> R.string.save
            }
            if (allowed && editor.problem != Problem.PartialDeactivation) TextButton({
                keyboard?.hide()
                focus.clearFocus()
                if (next) review = true else change?.let(users::save)
            }, enabled = enabled && change != null) {
                Text(stringResource(label), color = if ((reviewing || editor.action == UserAction.DeactivateBot) && enabled) palette.error else LocalContentColor.current)
            }
        }, dismissButton = { TextButton(::back, enabled = !editor.saving) {
            Text(stringResource(when {
                !allowed || editor.problem == Problem.PartialDeactivation -> R.string.close
                reviewing && editor.problem == null -> R.string.back
                else -> R.string.cancel
            }))
        } })
}
