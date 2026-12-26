package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CreateUserDialog(creation: UserCreation, setup: MemberSetup, panel: UsersPanel, demo: Boolean, find: (Long) -> Unit) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    fun clear() { password = ""; repeat = "" }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        clear()
        if (setup.review != null && !setup.finished) creation.back()
    }
    val focus = LocalFocusManager.current
    val review = setup.review
    val rules = setup.rules
    val input = NewMember(name, email)
    val valid = input.valid && password.isNotBlank() && rules.validPassword(password) && password == repeat
    val ready = !setup.saving && creation.available(panel)
    val title = when {
        setup.created -> R.string.create_user_success
        setup.uncertain -> R.string.create_user_uncertain
        review != null -> R.string.create_user_review
        else -> R.string.create_user
    }
    AlertDialog(onDismissRequest = creation::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { key(title) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(creation.origin, style = type.bodySmall, color = palette.onSurfaceVariant)
                if (setup.saving || panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (review != null) {
                    Text(review.name, style = type.titleMedium)
                    Text(review.email, style = type.bodyLarge)
                    setup.id?.let { Text(stringResource(R.string.create_user_id, it)) }
                    if (setup.uncertain) Text(stringResource(R.string.create_user_check))
                    else if (!setup.finished) Text(stringResource(R.string.create_user_confirm))
                } else {
                    Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.create_user_demo else R.string.create_user_permission), style = type.bodyMedium)
                    Field(name, { name = it }, stringResource(R.string.full_name), label = stringResource(R.string.full_name),
                        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next))
                    if (name.isNotEmpty() && !validFullName(name)) Text(stringResource(R.string.name_invalid), color = palette.error, style = type.bodySmall)
                    Field(email, { email = it }, stringResource(R.string.email_hint), label = stringResource(R.string.email),
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next))
                    if (email.isNotEmpty() && !input.validEmail) Text(stringResource(R.string.email_invalid), color = palette.error, style = type.bodySmall)
                    @Composable fun secret(label: Int, hint: Int, value: String, change: (String) -> Unit) {
                        Field(value, change, stringResource(hint), label = stringResource(label), transformation = PasswordVisualTransformation(),
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false,
                                imeAction = if (label == R.string.repeat_password) ImeAction.Done else ImeAction.Next))
                    }
                    secret(R.string.new_password, R.string.new_password_hint, password) { password = it }
                    Text(rules.maximum?.let { stringResource(R.string.password_range, rules.minimum, it) }
                        ?: stringResource(R.string.password_minimum, rules.minimum), style = type.bodySmall,
                        color = if (password.isNotEmpty() && !rules.validPassword(password)) palette.error else palette.onSurfaceVariant)
                    secret(R.string.repeat_password, R.string.repeat_password_hint, repeat) { repeat = it }
                    if (repeat.isNotEmpty() && repeat != password) Text(stringResource(R.string.password_mismatch), color = palette.error, style = type.bodySmall)
                }
                if (!rules.password && !setup.finished) Text(stringResource(R.string.create_user_login), style = type.bodySmall)
                if (!setup.finished && !setup.saving && !panel.loading) {
                    val problem = panel.problem ?: if (!ready) Problem.Forbidden else setup.problem
                    if (problem == Problem.Rejected) Text(stringResource(R.string.create_user_rejected), color = palette.error)
                    else problem?.let { ProblemText(it) }
                }
            }
        } }, confirmButton = {
            val id = setup.id
            when {
                id != null -> TextButton({ find(id) }) { Text(stringResource(R.string.create_user_find)) }
                setup.finished -> Unit
                review == null -> TextButton({ focus.clearFocus(); creation.review(input) }, enabled = ready && valid) {
                    Text(stringResource(R.string.create_user_review))
                }
                else -> TextButton({ creation.create(setup, password); clear() }, enabled = ready && valid && review == input.normalized) {
                    Text(stringResource(R.string.create_user))
                }
            }
        }, dismissButton = {
            TextButton(creation::back, enabled = !setup.saving) {
                Text(stringResource(if (setup.finished) R.string.close else if (review == null) R.string.cancel else R.string.back))
            }
        })
}
