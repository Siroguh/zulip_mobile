package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal data class StatusLine(val presence: String?, val status: UserStatus?)
internal val LocalAccountKinds = compositionLocalOf { emptyMap<Long, AccountKind>() }

@Composable
internal fun Person.accountKind(): AccountKind? {
    val directory = LocalGuestDirectory.current ?: return null
    directory.authenticatedKind(id)?.let { return it }
    DisposableEffect(directory, id) { onDispose(directory.watchPresence(id)) }
    return LocalAccountKinds.current[id]
}

@Composable
internal fun AvailabilityState.description(person: Person, kind: AccountKind? = person.accountKind()): StatusLine? {
    val user = forUser(person.id, kind)
    if (user.bot) return StatusLine(stringResource(R.string.role_bot), null)
    val presence = when (user.presence) {
        Presence.Active -> stringResource(R.string.online)
        Presence.Idle -> stringResource(R.string.idle)
        Presence.Offline -> stringResource(R.string.offline)
        null -> null
    }
    return if (presence == null && user.status == null) null else StatusLine(presence, user.status)
}

@Composable
internal fun StatusText(line: StatusLine?, modifier: Modifier = Modifier, fallback: String = "",
                        style: TextStyle = type.bodySmall, maxLines: Int = Int.MAX_VALUE) {
    if (line == null && fallback.isEmpty()) return
    val status = line?.status
    val emoji = status?.emoji
    val label = emoji?.let { LocalEmojiStyle.current.label(it) }
    val bitmap = emoji?.let { emojiImage(it) }
    val text = buildAnnotatedString {
        if (line == null) append(fallback)
        line?.presence?.let { append(it) }
        if (status != null) {
            if (length > 0) append(" · ")
            if (label != null) {
                if (bitmap == null) append(label) else appendInlineContent("emoji", label)
                if (status.text.isNotBlank()) append(" ")
            }
            append(status.text)
        }
    }
    Text(text, modifier, style = style, color = palette.onSurfaceVariant, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        inlineContent = if (bitmap == null) emptyMap() else mapOf("emoji" to inlineEmoji(bitmap)))
}

private val emojiChoices = listOf(Emoji("calendar", "1f4c6"), Emoji("headphones", "1f3a7"), Emoji("coffee", "2615"),
    Emoji("house", "1f3e0"), Emoji("bus", "1f68c"), Emoji("car", "1f697"), Emoji("palm_tree", "1f334"), Emoji("zzz", "1f4a4"))

@Composable
internal fun StatusDialog(editor: StatusEditor, change: (UserStatus) -> Unit, save: () -> Unit, close: () -> Unit,
                          subject: Person? = null, loading: Boolean = false, conflict: Boolean = false, changed: Boolean = true) {
    val input = editor.input
    val enabled = !editor.saving && !loading && !conflict
    val valid = input.length <= 60
    var choosing by remember { mutableStateOf(false) }
    if (choosing && !conflict) {
        EmojiPicker({ choosing = false }, selected = setOfNotNull(input.emoji?.key)) { choice ->
            choosing = false
            if (enabled) change(input.copy(emoji = choice.emoji))
        }
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.set_status), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            subject?.let { Text(stringResource(R.string.user_identity, it.name, it.id), style = type.titleSmall) }
            if (conflict) Text(stringResource(R.string.status_conflict), color = palette.error)
            if (editor.saving || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            editor.problem?.let { ProblemText(it) }
            Field(input.text, { change(input.copy(text = it)) }, stringResource(if (subject == null) R.string.status_text else R.string.user_status_text), enabled = enabled)
            Text("${input.length} / 60", style = type.labelSmall, color = if (valid) palette.onSurfaceVariant else palette.error)
            Text(stringResource(R.string.status_emoji), style = type.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (emoji in (listOfNotNull(input.emoji?.takeUnless { it in emojiChoices }) + emojiChoices)) {
                    val selected = input.emoji == emoji
                    Surface(selected = selected, enabled = enabled, shape = control, onClick = {
                        change(input.copy(emoji = if (selected) null else emoji))
                    }, modifier = Modifier.semantics { contentDescription = emoji.name },
                        border = if (selected) BorderStroke(1.dp, palette.primary) else null,
                        color = if (selected) palette.surfaceContainerHigh else palette.surface) {
                        Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            EmojiLabel(emoji, large = true)
                        }
                    }
                }
            }
            TextButton({ choosing = true }, enabled = enabled) {
                Text(stringResource(R.string.choose_emoji))
            }
            TextButton({ change(UserStatus()) }, enabled = enabled && input != UserStatus()) {
                Text(stringResource(R.string.clear_status))
            }
        } }, confirmButton = { TextButton(save, enabled = enabled && valid && changed) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(close, enabled = !editor.saving) { Text(stringResource(R.string.cancel)) } })
}
