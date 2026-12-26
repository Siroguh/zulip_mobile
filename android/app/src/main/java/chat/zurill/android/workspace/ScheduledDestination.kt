package chat.zurill.android.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun scheduledAudience(chat: Conversation): String {
    if (chat !is Conversation.Direct) return destinationLabel(chat)
    val muted = LocalMutedUsers.current
    val hidden = stringResource(R.string.muted_user)
    return chat.people.map { person ->
        if (person.id in muted) hidden else "${person.displayName()} (#${person.id})"
    }.joinToString()
}

@Composable
internal fun ScheduledDestinationReview(item: Delivery, panel: QuotePanel) {
    val from = (item.target as? DeliveryTarget.Message)?.chat ?: return
    val to = panel.destination ?: return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.draft_from, scheduledAudience(from)), style = type.labelLarge, color = palette.onSurfaceVariant)
        Text(stringResource(R.string.draft_to, scheduledAudience(to)), style = type.titleMedium)
        if (panel.sameDestination) {
            Text(stringResource(R.string.schedule_destination_same))
            return@Column
        }
        val channel = (to as? Conversation.Thread)?.channel
        if (channel == null || channel.id != (from as? Conversation.Thread)?.channel?.id) {
            Text(stringResource(when {
                channel == null -> R.string.move_draft_dm
                channel.private -> R.string.move_draft_private
                else -> R.string.move_draft_public
            }), style = type.bodyMedium)
        }
        Text(LocalClock.current.exact(item.at), style = type.labelLarge)
        Text(stringResource(R.string.schedule_destination_note), style = type.bodyMedium)
        HorizontalDivider(color = palette.outlineVariant)
        MarkdownReview(item.content, sourceToggle = true, destination = to)
    }
}
