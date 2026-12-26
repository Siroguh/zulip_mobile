package chat.zurill.android.workspace

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun SenderHeader(message: Message, label: String?, sender: SenderDetails, modifier: Modifier, showFlags: Boolean) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val picture = sender.avatar?.let { smallImage(it) }
        // /me already prints the name in the body. Keep the profile control identifiable.
        val avatar = Modifier.size(32.dp).then(if (label == null) Modifier.semantics { text = AnnotatedString(message.sender.name) } else Modifier)
        if (picture == null) Symbol(R.drawable.ms_account_circle, avatar, palette.onSurfaceVariant)
        else Image(picture, null, avatar.clip(control), contentScale = ContentScale.Crop)
        Column(Modifier.weight(1f)) {
            if (label != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label, Modifier.weight(1f, fill = false), style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                sender.emoji?.let { SenderStatus(it) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (label == null) sender.emoji?.let { SenderStatus(it) }
                Text(timeLabel(message.timestamp, full = true), Modifier.weight(1f, fill = false), style = type.labelSmall,
                    color = palette.onSurfaceVariant)
                if (showFlags && message.unread) UnreadDot(spokenLabel(stringResource(R.string.unread)))
                if (showFlags && message.starred) Text("★", spokenLabel(stringResource(R.string.starred)), color = palette.secondary)
            }
        }
    }
}

// Merge these labels with the sender and timestamp in the same accessible profile control.
private fun spokenLabel(label: String) = Modifier.clearAndSetSemantics { text = AnnotatedString(label) }

@Composable
private fun SenderStatus(emoji: Emoji) {
    val bitmap = emojiImage(emoji)
    val modifier = spokenLabel(stringResource(R.string.sender_status_emoji, emoji.name))
    if (bitmap != null) Image(bitmap, null, modifier.size(18.dp))
    else Text(LocalEmojiStyle.current.label(emoji), modifier.widthIn(max = 88.dp), style = type.bodySmall,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}
