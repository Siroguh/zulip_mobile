package chat.rill.android.workspace

import android.print.PrintManager
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun PrintDialog(state: Workspace, close: () -> Unit) {
    val activity = LocalActivity.current
    val clock = LocalClock.current
    val empty = LocalEmptyTopic.current
    val muted = stringResource(R.string.muted_user)
    // Drop the previous selection immediately if visibility or the loaded window changes.
    val result = remember(state.screen, state.messages, state.mutedUsers, state.mutesLoaded, state.policies, state.subscriptions,
        state.topicMoves, state.loading, state.changing, state.problem, empty, muted) { mutableStateOf<PrintSelection?>(null) }
    key(result) {
        var selection by result
        LaunchedEffect(Unit) { selection = state.printSelection(empty, muted) }
        val rows = (selection as? PrintSelection.Ready)?.messages
        AlertDialog(onDismissRequest = close, containerColor = palette.surface,
            title = { Text(stringResource(R.string.print_messages), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(state.screen.rangeLabel(), style = type.titleMedium)
                when {
                    rows != null -> {
                        Text(pluralStringResource(R.plurals.print_count, rows.size, rows.size), style = type.labelLarge)
                        if (state.more || state.newer || state.historyLimited) Text(stringResource(R.string.print_scope))
                        Text(stringResource(R.string.print_text))
                    }
                    selection == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> Text(stringResource(if (selection == PrintSelection.Empty) R.string.print_empty else R.string.print_large))
                }
            } },
            confirmButton = { if (rows != null && activity != null) TextButton(onClick = {
                val title = activity.getString(R.string.print_job)
                val job = try {
                    activity.getSystemService(PrintManager::class.java)?.print(title,
                        MessageDocument(activity.applicationContext, rows, clock, title), null)
                } catch (_: RuntimeException) { null }
                if (job == null) Toast.makeText(activity, R.string.print_unavailable, Toast.LENGTH_LONG).show()
                else close()
            }) { Text(stringResource(R.string.print_preview)) } },
            dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
    }
}
