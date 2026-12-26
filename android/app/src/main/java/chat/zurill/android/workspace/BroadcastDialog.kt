package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun BroadcastDialog(checks: BroadcastChecks) {
    val current by checks.state.collectAsStateWithLifecycle()
    val review = current ?: return
    val title = when (review.step) {
        BroadcastStep.Checking -> R.string.broadcast_checking
        BroadcastStep.Confirm -> R.string.broadcast_confirm
        BroadcastStep.Denied -> if (review.mention == "@topic") R.string.broadcast_topic_denied else R.string.broadcast_denied
        BroadcastStep.Failed -> R.string.broadcast_failed
        BroadcastStep.Changed -> R.string.broadcast_changed
    }
    AlertDialog(onDismissRequest = checks::close, containerColor = palette.surface,
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(destinationLabel(review.chat), style = type.titleSmall)
            when (review.step) {
                BroadcastStep.Checking -> LinearProgressIndicator(Modifier.fillMaxWidth())
                BroadcastStep.Confirm -> {
                    if (review.changed) Text(stringResource(R.string.broadcast_audience_changed), style = type.bodySmall)
                    Text(stringResource(R.string.broadcast_audience, requireNotNull(review.mention), review.subscribers))
                    if (review.action == BroadcastAction.Schedule) Text(stringResource(R.string.broadcast_later), style = type.bodySmall)
                }
                BroadcastStep.Denied -> Text(stringResource(if (review.mention == "@topic") R.string.broadcast_topic_remove
                    else R.string.broadcast_remove, requireNotNull(review.mention)))
                BroadcastStep.Failed, BroadcastStep.Changed -> Text(stringResource(R.string.broadcast_review_again))
            }
        } }, confirmButton = {
            if (review.step == BroadcastStep.Confirm) TextButton({ checks.confirm(review) }) {
                Text(stringResource(when (review.action) {
                    BroadcastAction.Send -> R.string.send
                    BroadcastAction.Schedule -> R.string.schedule
                    BroadcastAction.Edit -> R.string.save
                }))
            }
        }, dismissButton = { TextButton(checks::close) { Text(stringResource(R.string.cancel)) } })
}
