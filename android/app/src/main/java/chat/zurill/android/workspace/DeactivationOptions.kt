package chat.zurill.android.workspace

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val UserDeletion.label get() = when (this) {
    UserDeletion.Profile -> R.string.delete_user_name_picture
    UserDeletion.PublicMessages -> R.string.delete_public_posts
    UserDeletion.PrivateMessages -> R.string.delete_private_posts
    UserDeletion.DirectMessages -> R.string.delete_direct_posts
}

@Composable
internal fun DeactivationOptions(panel: UsersPanel, input: UserMutation.Deactivate, review: Boolean, enabled: Boolean,
                                update: (UserMutation.Deactivate) -> Unit) {
    Text(stringResource(R.string.deactivate_user_note))
    val comment = input.comment
    if (review) {
        Text(stringResource(if (comment == null) R.string.no_email_notification else R.string.notify_by_email), style = type.titleSmall)
        if (!comment.isNullOrBlank()) Text(comment)
        if (input.delete.isEmpty()) Text(stringResource(R.string.keep_user_data))
        else {
            Text(stringResource(R.string.permanent_deletion), style = type.titleSmall, color = palette.error)
            for (item in input.delete) Text(stringResource(item.label))
        }
        return
    }
    if (panel.canNotify || comment != null) {
        Option(comment != null, R.string.notify_by_email, enabled) { update(input.copy(comment = if (it) "" else null)) }
        if (comment != null) {
            Field(comment, { update(input.copy(comment = it)) }, stringResource(R.string.deactivation_comment), maxLines = 4, enabled = enabled)
            Text("${input.length} / 2000", style = type.bodySmall, color = if (input.length > 2000) palette.error else palette.onSurfaceVariant)
        }
    }
    if (panel.deletions.isNotEmpty() || input.delete.isNotEmpty()) {
        Text(stringResource(R.string.permanent_deletion), style = type.titleSmall)
        for (item in UserDeletion.entries) if (item in panel.deletions || item in input.delete) {
            Option(item in input.delete, item.label, enabled) {
                update(input.copy(delete = if (it) input.delete + item else input.delete - item))
            }
        }
    }
    if (!input.valid(panel) && input.length <= 2000) Text(stringResource(R.string.clear_deactivation_options), color = palette.error)
}
