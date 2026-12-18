package chat.rill.android.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.launch

@Composable
internal fun ColumnScope.Transcript(state: Workspace, client: ChatClient, dispatch: (Action) -> Unit) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val messages = state.messages
    LaunchedEffect(owner, list, messages) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long } }.collect { ids ->
                dispatch(Action.Seen(ids))
            }
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.Bottom)) {
            items(messages.asReversed(), key = { it.id }) { message ->
                MessageRow(message, client)
            }
            if (state.more) item { Older(state.loading, dispatch) }
        }
        if (messages.isEmpty() && !state.loading && state.problem == null) {
            Text(stringResource(R.string.empty), Modifier.align(Alignment.Center), color = palette.onSurfaceVariant)
        }
        val away by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
        if (away) Surface(Modifier.align(Alignment.BottomEnd).padding(12.dp), shape = control, color = palette.surfaceContainerHigh) {
            Tool(R.drawable.ms_arrow_downward, stringResource(R.string.latest)) { scope.launch { list.scrollToItem(0) } }
        }
    }
    Composer(state) { action ->
        if (action == Action.Send && messages.isNotEmpty()) scope.launch { list.scrollToItem(0) }
        dispatch(action)
    }
}

@Composable
private fun MessageRow(message: Message, client: ChatClient) {
    val own = message.sender.id == client.me.id
    val fill = if (own) Modifier.background(palette.surfaceContainerHigh, MaterialTheme.shapes.large).padding(12.dp) else Modifier
    Column(Modifier.fillMaxWidth().then(fill), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (own) stringResource(R.string.you) else message.sender.name,
                Modifier.weight(1f, fill = false), style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(timeLabel(message.timestamp, full = true), style = type.labelSmall, color = palette.onSurfaceVariant)
        }
        SelectionContainer { MessageText(message.html, client.organization) }
    }
}
