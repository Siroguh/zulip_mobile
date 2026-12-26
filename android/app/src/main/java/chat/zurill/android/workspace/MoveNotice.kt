package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun MoveNotice(from: Conversation.Thread, move: TopicMove, review: MoveReview?, store: WorkspaceStore) {
    val title = stringResource(if (move.range == MoveRange.FromHere) R.string.replies_moved else R.string.topic_moved)
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = type.titleSmall)
        TextButton({ store.dispatch(Action.ReviewMove(move)) }) { Text(stringResource(R.string.review_move)) }
    }
    if (review == null) return
    val drafts by store.localDrafts.collectAsStateWithLifecycle()
    val draft = drafts.find { it.key == from.key }
    val busy = drafts.any { it.sending && (it.chat.key == from.key || it.chat.key == move.to) }
    fun close() = store.dispatch(Action.CloseMoveReview)
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(destinationLabel(from), style = type.bodyMedium, color = palette.onSurfaceVariant)
            if (review.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            review.problem?.let {
                ProblemText(it)
                ActionButton(stringResource(R.string.retry), secondary = true) { store.dispatch(Action.ReviewMove(move)) }
            }
            review.destination?.let { to ->
                Text(stringResource(R.string.moved_to, destinationLabel(to)), style = type.titleSmall)
                if (from.channel.id != to.channel.id) Text(stringResource(R.string.changed_audience), style = type.bodyMedium)
                if (draft != null) {
                    Text(stringResource(if (draft.movable) R.string.draft_stays else R.string.attempt_stays), style = type.bodyMedium)
                    if (draft.movable) ActionButton(stringResource(R.string.transfer_draft), enabled = !busy) {
                        store.dispatch(Action.FollowMove(review, transfer = true))
                    }
                }
                ActionButton(stringResource(R.string.open_moved), secondary = draft != null) {
                    store.dispatch(Action.FollowMove(review, transfer = false))
                }
            }
        } }, confirmButton = { TextButton({ store.dispatch(Action.StayHere(move)) }) { Text(stringResource(R.string.stay_here)) } },
        dismissButton = { TextButton(::close) { Text(stringResource(R.string.cancel)) } })
}
