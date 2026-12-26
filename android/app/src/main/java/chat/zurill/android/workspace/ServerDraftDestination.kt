package chat.zurill.android.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun DraftDestinationStatus(notice: DraftDestinationNotice) {
    val label = when (notice) {
        DraftDestinationNotice.Saving -> R.string.server_draft_destination_saving
        DraftDestinationNotice.Saved -> R.string.server_draft_destination_saved
        DraftDestinationNotice.Changed -> R.string.server_draft_destination_changed
        DraftDestinationNotice.Blocked -> R.string.server_draft_destination_blocked
        DraftDestinationNotice.Unconfirmed -> R.string.server_draft_destination_unconfirmed
    }
    Text(stringResource(label), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium,
        color = if (notice == DraftDestinationNotice.Saved || notice == DraftDestinationNotice.Saving) palette.onSurface else palette.error)
}

@Composable
internal fun ServerDraftReview(draft: SavedText.Draft, panel: QuotePanel) {
    val to = panel.destination ?: return
    val channel = (to as? Conversation.Thread)?.channel
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.draft_from, reviewedAudience(draft.to)), style = type.labelLarge, color = palette.onSurfaceVariant)
        Text(stringResource(R.string.draft_to, reviewedAudience(to)), style = type.titleMedium)
        if (panel.sameDestination) {
            Text(stringResource(R.string.server_draft_destination_same), style = type.bodyMedium)
            return@Column
        }
        if (channel == null || channel.id != (draft.to as? Conversation.Thread)?.channel?.id) Text(stringResource(when {
            channel == null -> R.string.move_draft_dm
            channel.private -> R.string.move_draft_private
            else -> R.string.move_draft_public
        }), style = type.bodyMedium)
        Text(stringResource(R.string.server_draft_destination_note), style = type.bodyMedium)
        HorizontalDivider(color = palette.outlineVariant)
        MarkdownReview(draft.text, sourceToggle = true, destination = to)
    }
}

@Composable
private fun reviewedAudience(chat: Conversation?): String {
    if (chat !is Conversation.Direct) return destinationLabel(chat)
    val muted = LocalMutedUsers.current
    val hidden = stringResource(R.string.muted_user)
    return chat.people.map { if (it.id in muted) hidden else "${it.displayName()} (#${it.id})" }.joinToString()
}
