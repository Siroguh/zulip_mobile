package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.AlertWords

@Composable
internal fun AlertWordsDialog(alerts: AlertWords) {
    val state by alerts.panel.collectAsStateWithLifecycle()
    val panel = state ?: return
    val words by alerts.words.collectAsStateWithLifecycle()
    val busy = panel.loading || panel.saving
    val duplicate = words.any { it.equals(panel.input.trim(), ignoreCase = true) }
    val canAdd = !busy && !duplicate && panel.input.isNotBlank()
    AlertDialog(onDismissRequest = alerts::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.alert_words), Modifier.weight(1f), style = type.titleLarge)
            if (!busy) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), alerts::refresh)
        } },
        text = { RefreshList(Modifier.fillMaxWidth(), rememberLazyListState(), busy, alerts::refresh) {
            item {
                Text(stringResource(R.string.alert_explanation), style = type.bodyMedium, color = palette.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Field(panel.input, alerts::edit, stringResource(R.string.alert_prompt), Modifier.weight(1f),
                        keyboard = KeyboardOptions(imeAction = ImeAction.Done),
                        actions = KeyboardActions(onDone = { if (canAdd) alerts.add() }), enabled = !panel.loading)
                    TextButton(alerts::add, enabled = canAdd) { Text(stringResource(R.string.add_alert)) }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (duplicate && !busy) Text(stringResource(R.string.alert_exists), style = type.bodySmall, color = palette.onSurfaceVariant)
                panel.problem?.let { ProblemText(it) }
                Spacer(Modifier.height(12.dp))
                if (words.isEmpty() && !busy && panel.problem == null) Text(stringResource(R.string.no_alerts), style = type.bodyMedium)
            }
            items(words, key = { it }) { word ->
                HorizontalDivider(color = palette.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(word, Modifier.weight(1f), style = type.bodyLarge)
                    if (!busy) Tool(R.drawable.ms_close, stringResource(R.string.remove_alert, word)) { alerts.remove(word) }
                    else Spacer(Modifier.size(48.dp))
                }
            }
        } }, confirmButton = {
            TextButton(alerts::close, enabled = !panel.saving) { Text(stringResource(R.string.done)) }
        })
}
