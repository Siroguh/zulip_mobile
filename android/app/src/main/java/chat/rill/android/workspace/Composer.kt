package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun Composer(state: Workspace, dispatch: (Action) -> Unit) {
    val ready = state.draft.isNotBlank() && !state.sending
    Field(state.draft, { dispatch(Action.Edit(it)); dispatch(Action.Typing()) }, stringResource(R.string.message),
        Modifier.fillMaxWidth().padding(start = 2.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), maxLines = 6) {
        IconButton({ dispatch(Action.Send) }, enabled = ready, modifier = Modifier.size(48.dp)) {
            Surface(shape = control, color = if (ready) palette.primary else palette.surfaceContainerHigh) {
                if (state.sending) CircularProgressIndicator(Modifier.padding(8.dp).size(16.dp), strokeWidth = 2.dp)
                else Icon(painterResource(R.drawable.ms_arrow_upward), stringResource(R.string.send),
                    Modifier.padding(6.dp).size(20.dp), tint = if (ready) palette.onPrimary else palette.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun NewTopic(channel: Channel, allowEmpty: Boolean, close: () -> Unit, open: (Conversation.Thread) -> Unit) {
    var title by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.new_in, channel.name), style = type.titleLarge) },
        text = {
            Field(title, { title = it }, stringResource(R.string.topic_name), Modifier.focusRequester(focus))
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton({ open(Conversation.Thread(channel, title.trim())) }, enabled = allowEmpty || title.isNotBlank()) {
                Text(stringResource(if (allowEmpty && title.isBlank()) R.string.no_topic else R.string.continue_label))
            }
        },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
