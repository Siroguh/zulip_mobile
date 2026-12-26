package chat.zurill.android.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import chat.zurill.android.R
import chat.zurill.core.Problem

@Composable
fun ProblemText(problem: Problem, modifier: Modifier = Modifier) {
    val message = when (problem) {
        Problem.Address -> R.string.address_error
        Problem.Credentials -> R.string.credentials_error
        Problem.BrowserLogin -> R.string.browser_login_error
        Problem.NoBrowser -> R.string.no_browser
        Problem.Forbidden -> R.string.forbidden_error
        Problem.RateLimit -> R.string.rate_error
        Problem.Network -> R.string.network_error
        Problem.Server -> R.string.server_error
        Problem.Storage -> R.string.storage_error
        Problem.UploadSize -> R.string.upload_size_error
        Problem.UploadAccess -> R.string.upload_access_error
        Problem.UploadLost -> R.string.upload_lost_error
        Problem.Send -> R.string.send_error
        Problem.Rejected -> R.string.send_rejected
        Problem.BroadcastDenied -> R.string.send_broadcast_denied
        Problem.MissingChannel -> R.string.send_missing_channel
        Problem.SendPending -> R.string.send_pending
        Problem.QuoteUnavailable -> R.string.quote_unavailable
        Problem.EditChanged -> R.string.edit_changed
        Problem.DirectoryChanged -> R.string.directory_changed
        Problem.EditInterrupted -> R.string.edit_interrupted
        Problem.TopicDeletion -> R.string.topic_deletion_uncertain
        Problem.ChatDeletion -> R.string.chat_deletion_uncertain
        Problem.Unstar -> R.string.unstar_uncertain
        Problem.Unsubscribed -> R.string.unsubscribed_error
        Problem.LastOwner -> R.string.last_owner_error
        Problem.LastUser -> R.string.last_user_error
        Problem.PartialDeactivation -> R.string.partial_deactivation
    }
    Text(stringResource(message), modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = type.bodyMedium, color = palette.error)
}
