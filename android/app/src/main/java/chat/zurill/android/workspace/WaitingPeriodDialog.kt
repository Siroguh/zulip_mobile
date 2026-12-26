package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*

@Composable
internal fun waitingLabel(days: Int) = if (days == 0) stringResource(R.string.no_wait)
    else pluralStringResource(R.plurals.message_days, days, days)

@Composable
internal fun WaitingPeriodDialog(organization: String, before: Int, close: () -> Unit, save: (Int) -> Unit) {
    val initial = before.takeIf { it == 0 || it == 3 }
    var preset by remember { mutableStateOf(initial) }
    var input by remember { mutableStateOf(if (initial == null) before.toString() else "") }
    val next = preset ?: input.toIntOrNull()?.takeIf { it > 0 && input.all(Char::isDigit) }
    var review by remember { mutableStateOf(false) }
    fun back() { if (review) review = false else close() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.waiting_period), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(organization, style = type.titleMedium)
            if (review && next != null) {
                Text(stringResource(R.string.default_transition, waitingLabel(before), waitingLabel(next)), style = type.titleMedium)
                Text(stringResource(if (next > before) R.string.wait_longer else R.string.wait_shorter), style = type.bodyMedium)
            } else {
                Column(Modifier.selectableGroup()) {
                    RuleChoice(waitingLabel(0), preset == 0, true) { preset = 0 }
                    RuleChoice(waitingLabel(3), preset == 3, true) { preset = 3 }
                    RuleChoice(stringResource(R.string.retention_custom), preset == null, true) { preset = null }
                }
                if (preset == null) {
                    Field(input, { input = it }, stringResource(R.string.retention_count), keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (next == null && input.isNotEmpty()) Text(stringResource(R.string.retention_invalid), color = palette.error, style = type.bodySmall)
                }
            }
            Text(stringResource(R.string.wait_scope), style = type.bodyMedium)
        } }, confirmButton = {
            TextButton({ if (review) save(requireNotNull(next)) else review = true }, enabled = next != null && next != before) {
                Text(stringResource(if (review) R.string.save else R.string.channel_rule_review))
            }
        }, dismissButton = { TextButton(::back) { Text(stringResource(if (review) R.string.back else R.string.cancel)) } })
}
