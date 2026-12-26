package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.launch

@Composable
internal fun SummaryMenuItem(summaries: TopicSummaries, target: SummaryTarget, show: () -> Unit) {
    var allowed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        try { allowed = summaries.available(target) }
        catch (e: ChatFailure) { failed = e.problem != Problem.Forbidden }
    }
    if (failed) Text(stringResource(R.string.topic_check_failed), Modifier.padding(12.dp), style = type.bodySmall)
    if (allowed) DropdownMenuItem(text = { Text(stringResource(R.string.summarize_topic)) }, onClick = show)
}

@Composable
internal fun TopicSummaryDialog(summaries: TopicSummaries, target: SummaryTarget, demo: Boolean, unread: Boolean,
                               markRead: () -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<MessageBody?>(null) }
    var problem by remember { mutableStateOf<Problem?>(null) }
    val body = result
    val failure = problem
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.topic_summary), style = type.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(destinationLabel(target.thread), style = type.titleSmall)
                if (LOCAL_WORKSPACES && demo) Text(stringResource(R.string.summary_demo), style = type.bodySmall)
                when {
                    loading -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.summary_wait))
                    }
                    body != null -> LocalReading { SelectionContainer { MessageText(body, "") } }
                    failure == Problem.Server -> Text(stringResource(R.string.summary_failed), color = palette.error)
                    failure != null -> ProblemText(failure)
                    !demo -> Text(stringResource(R.string.summary_review))
                }
                Text(stringResource(R.string.summary_accuracy), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        }, confirmButton = {
            if (body != null && unread) TextButton(markRead) { Text(stringResource(R.string.mark_topic_read)) }
            else if (body == null && !loading && failure != Problem.Forbidden && failure != Problem.Credentials) {
                TextButton({
                    if (!loading) {
                        loading = true
                        problem = null
                        scope.launch {
                            try { result = summaries.generate(target) }
                            catch (e: ChatFailure) { problem = e.problem }
                            finally { loading = false }
                        }
                    }
                }) { Text(stringResource(if (failure == null) R.string.summarize_topic else R.string.retry)) }
            }
        }, dismissButton = {
            TextButton(close) { Text(stringResource(if (body == null && failure == null) R.string.cancel else R.string.close)) }
        })
}
