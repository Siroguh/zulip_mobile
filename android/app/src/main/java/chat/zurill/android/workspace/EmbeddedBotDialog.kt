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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun EmbeddedBotDialog(store: EmbeddedBots, panel: EmbeddedPanel, refreshing: Boolean) {
    val person = panel.bot.person
    val options = store.options(panel)
    var field by remember(panel) { mutableStateOf(options?.fields?.firstOrNull().orEmpty()) }
    var input by remember(panel, field) { mutableStateOf("") }
    var blank by remember(panel, field) { mutableStateOf(false) }
    var reviewing by remember(panel, field) { mutableStateOf(false) }
    val saving = panel.step == EmbeddedStep.Saving
    fun back() {
        if (reviewing) reviewing = false
        else if (!saving) { input = ""; store.close() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { input = ""; store.close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(if (reviewing) R.string.review_changes else R.string.embedded_settings), style = type.titleLarge) },
        text = { key(reviewing) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.user_identity, person.name, person.id), style = type.titleSmall)
            if (refreshing || saving || panel.step == EmbeddedStep.Loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            when (panel.step) {
                EmbeddedStep.Unavailable -> Text(stringResource(R.string.embedded_unavailable))
                EmbeddedStep.Changed -> Text(stringResource(R.string.embedded_changed), color = palette.error)
                EmbeddedStep.Saved -> Text(stringResource(R.string.embedded_saved))
                EmbeddedStep.Unconfirmed -> Text(stringResource(R.string.embedded_unconfirmed))
                EmbeddedStep.Editing -> if (options != null) {
                    Text(stringResource(R.string.embedded_service, options.name))
                    if (reviewing) {
                        Text(stringResource(if (blank) R.string.embedded_confirm_empty else R.string.embedded_confirm, field))
                    } else {
                        Text(stringResource(R.string.embedded_note), style = type.bodyMedium)
                        SelectSetting(R.string.embedded_field, field, options.fields, options.fields.size > 1 && !refreshing,
                            { it }) { field = it }
                        if (!blank) Field(input, { input = it }, stringResource(R.string.embedded_new_value), label = field,
                            transformation = PasswordVisualTransformation(), enabled = !refreshing,
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                        Option(blank, R.string.embedded_empty, !refreshing) { blank = it; input = "" }
                    }
                }
                else -> Unit
            }
        } } }, confirmButton = {
            val focus = LocalFocusManager.current
            if (options != null) TextButton({
                focus.clearFocus()
                if (!reviewing) reviewing = true else {
                    store.save(panel, field, if (blank) "" else input)
                    input = ""
                }
            }, enabled = !refreshing && (blank || input.isNotEmpty() && '\u0000' !in input)) {
                Text(stringResource(if (reviewing) R.string.save else R.string.review_changes))
            }
        }, dismissButton = { TextButton(::back, enabled = !saving) {
            Text(stringResource(if (reviewing) R.string.back else R.string.close))
        } })
}
