package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal data class StatusLine(val presence: String?, val status: UserStatus?)
internal val LocalAccountKinds = compositionLocalOf { emptyMap<Long, AccountKind>() }

@Composable
internal fun Person.accountKind(profile: AccountKind? = null, inHeader: Boolean = false): AccountKind? {
    val directory = LocalGuestDirectory.current ?: return profile
    val kind = profile.combinedWith(directory.authenticatedKind(id))
    if (kind == null) DisposableEffect(directory, id, inHeader) { onDispose(directory.watchPresence(id, inHeader)) }
    return kind.combinedWith(LocalAccountKinds.current[id])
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

internal class StatusChoices(private val index: EmojiIndex) {
    private fun unicode(name: String) = index.choices.firstOrNull {
        it.category != EmojiCategory.Custom && it.emoji.name == name
    }?.emoji

    val quick = listOf("calendar", "headphones", "coffee", "house", "bus", "car", "palm_tree", "zzz").mapNotNull(::unicode)

    // Match the common statuses in Zulip's web/src/user_status_ui.ts.
    val presets = listOf(
        R.string.status_busy to "working_on_it",
        R.string.status_meeting to "calendar",
        R.string.status_commuting to "bus",
        R.string.status_sick to "hurt",
        R.string.status_vacation to "palm_tree",
        R.string.status_remote to "house",
        R.string.status_office to "office",
    ).mapNotNull { (label, name) -> unicode(name)?.let { label to it } }
}

@Composable
private fun StatusPresets(choices: StatusChoices?, input: UserStatus, enabled: Boolean, change: (UserStatus) -> Unit) {
    val focus = LocalFocusManager.current
    var expanded by remember(enabled, choices) { mutableStateOf(false) }
    TextButton({ focus.clearFocus(); expanded = true }, Modifier.heightIn(min = 48.dp),
        enabled = enabled && !choices?.presets.isNullOrEmpty(), shape = control) {
        Text(stringResource(R.string.status_presets), Modifier.weight(1f, fill = false))
        Symbol(R.drawable.ms_chevron_right, Modifier.rotate(90f))
    }
    DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
        for ((label, emoji) in choices?.presets.orEmpty()) {
            val status = UserStatus(stringResource(label), emoji)
            val matches = input == status
            DropdownMenuItem(
                text = { StatusText(StatusLine(null, status), style = type.bodyLarge) },
                modifier = Modifier.semantics { selected = matches },
                trailingIcon = { if (matches) Symbol(R.drawable.ms_check) },
                enabled = enabled, onClick = { expanded = false; change(status) },
            )
        }
    }
}

@Composable
internal fun StatusDialog(editor: StatusEditor, change: (UserStatus) -> Unit, save: () -> Unit, close: () -> Unit,
                          subject: Person? = null, loading: Boolean = false, conflict: Boolean = false, changed: Boolean = true) {
    val input = editor.input
    val enabled = !editor.saving && !loading && !conflict
    val valid = input.length <= 60
    val index = emojiIndex()
    val choices = remember(index) { index?.let(::StatusChoices) }
    val emojiChoices = choices?.quick.orEmpty()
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { StatusPresets(choices, input, enabled, change) }
                Text("${input.length} / 60", style = type.labelSmall, color = if (valid) palette.onSurfaceVariant else palette.error)
            }
            Text(stringResource(R.string.status_emoji), style = type.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (emoji in (listOfNotNull(input.emoji?.takeUnless { it in emojiChoices }) + emojiChoices)) {
                    val selected = input.emoji == emoji
                    Surface(selected = selected, enabled = enabled, shape = control, onClick = {
                        change(input.copy(emoji = if (selected) null else emoji))
                    }, modifier = Modifier.semantics { contentDescription = emoji.name },
                        border = if (selected) BorderStroke(1.dp, palette.primary) else null,
                        color = if (selected) palette.surfaceContainerHigh else palette.surface) {
                        Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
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
