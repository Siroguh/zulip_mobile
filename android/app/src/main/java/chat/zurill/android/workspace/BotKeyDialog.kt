package chat.zurill.android.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.launch

internal suspend fun Clipboard.copySensitive(value: String) {
    val data = ClipData.newPlainText(null, value)
    data.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    setClipEntry(ClipEntry(data))
}

@Composable
internal fun SensitiveValue(value: String, initiallyVisible: Boolean, show: Int, hide: Int, copy: Int, copiedLabel: Int) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var visible by remember(value) { mutableStateOf(initiallyVisible) }
    var copied by remember(value) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = false }
    Text(if (visible) value else "••••••••••••••••", style = type.bodyLarge.copy(fontFamily = mono))
    ActionButton(stringResource(if (visible) hide else show), secondary = true) { visible = !visible }
    ActionButton(stringResource(if (copied) copiedLabel else copy)) {
        scope.launch {
            clipboard.copySensitive(value)
            copied = true
        }
    }
}

@Composable
internal fun BotKeyDialog(panel: UsersPanel, editor: UserEdit, allowed: Boolean, users: OrganizationUsers) {
    val state = editor.keyPanel ?: return
    val person = editor.target.person
    val key = state.key
    val busy = editor.saving || panel.loading
    val canFetch = panel.level >= 463
    fun back() {
        if (state.confirming) users.confirmKeyReplacement(false) else users.cancel()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        users.forgetBotKey()
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(if (state.confirming) R.string.replace_bot_key else R.string.bot_key), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.user_identity, person.name, person.id), style = type.titleSmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            editor.problem?.let { ProblemText(it) }
            val error = panel.problem
            when {
                error != null -> {
                    ProblemText(error)
                    TextButton(users::open) { Text(stringResource(R.string.retry)) }
                }
                !allowed -> Text(stringResource(R.string.user_changed), color = palette.error)
                state.confirming -> Text(stringResource(R.string.replace_bot_key_note))
                !busy -> {
                    if (state.uncertain) Text(stringResource(if (canFetch) R.string.key_uncertain else R.string.key_check_web), color = palette.error)
                    if (state.replaced) Text(stringResource(R.string.bot_key_replaced), style = type.titleSmall)
                    Text(stringResource(R.string.bot_key_note), style = type.bodyMedium)
                    if (key != null) {
                        SensitiveValue(key.value, !state.replaced, R.string.show_key, R.string.hide_key, R.string.copy_key, R.string.key_copied)
                    } else if (canFetch) ActionButton(stringResource(R.string.show_key), secondary = true) { users.requestBotKey(false) }
                    else Text(stringResource(R.string.bot_key_legacy), style = type.bodySmall)
                    if (!state.uncertain && !state.replaced) TextButton({ users.confirmKeyReplacement(true) }) {
                        Text(stringResource(R.string.replace_bot_key), color = palette.error)
                    }
                }
            }
        } }, confirmButton = {
            if (state.confirming && allowed) TextButton({ users.requestBotKey(true) }, enabled = !busy) {
                Text(stringResource(R.string.replace_bot_key), color = palette.error)
            }
        }, dismissButton = { TextButton(::back, enabled = !editor.saving) {
            Text(stringResource(if (state.confirming) R.string.cancel else R.string.close))
        } })
}
