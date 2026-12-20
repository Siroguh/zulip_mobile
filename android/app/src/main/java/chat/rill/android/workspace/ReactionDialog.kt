package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun ReactionDialog(message: Message?, names: TranscriptNames, me: Person, retry: () -> Unit, dispatch: (Action) -> Unit) {
    val muted = LocalMutedUsers.current
    val groups = remember(message, muted) { message?.reactors(muted).orEmpty() }
    var query by remember { mutableStateOf("") }
    val you = stringResource(R.string.you)
    fun close() = dispatch(Action.CloseInspection)
    val results = remember(groups, names, query, you) {
        val term = query.trim()
        groups.mapValues { (emoji, ids) -> ids.filter { id ->
            term.isEmpty() || emoji.name.contains(term, true) || emoji.label.contains(term, true) ||
                names.people[id]?.name?.contains(term, true) == true || id == me.id && you.contains(term, true) || term == "#$id"
        } }.filterValues { it.isNotEmpty() }
    }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.see_reactions), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (groups.isNotEmpty()) Field(query, { query = it }, stringResource(R.string.filter_reactions), icon = R.drawable.ms_search)
            if (names.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            names.problem?.let {
                ProblemText(it)
                TextButton(retry) { Text(stringResource(R.string.retry)) }
            }
            if (results.isEmpty() && !names.loading) Text(stringResource(if (groups.isEmpty()) R.string.no_reactions else R.string.no_matches))
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                for ((emoji, ids) in results) {
                    item {
                        HorizontalDivider(color = palette.outlineVariant)
                        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (!LocalEmojiStyle.current.plain) EmojiLabel(emoji, large = true)
                            Text(":${emoji.name}:", style = type.titleSmall, modifier = Modifier.weight(1f))
                            Text(ids.size.toString(), style = type.labelLarge, color = palette.onSurfaceVariant)
                        }
                    }
                    items(ids) { id ->
                        val person = names.people[id] ?: Person(id, "#$id")
                        ParticipantRow(person, me, dispatch)
                    }
                }
            }
        } }, confirmButton = { TextButton(::close) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun EmojiSettings(state: PreferenceState, set: (Preference, Setting) -> Unit, close: () -> Unit) {
    val enabled = state.saving == null
    AlertDialog(onDismissRequest = { if (enabled) close() }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.emoji_settings), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.canChooseEmoji) state.emojiSet?.let { current ->
                SelectSetting(R.string.emoji_theme, current, state.emojiChoices, enabled, { choice ->
                    stringResource(when (choice) {
                        Setting.EmojiSet.Google -> R.string.emoji_google
                        Setting.EmojiSet.Twitter -> R.string.emoji_twitter
                        Setting.EmojiSet.Text -> R.string.emoji_text
                    })
                }) { set(Preference.EmojiSet, it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    EmojiLabel(Emoji("tada", "1f389"), large = true)
                    EmojiLabel(Emoji("heart", "2764"), large = true)
                    EmojiLabel(Emoji("rocket", "1f680"), large = true)
                }
                Text(stringResource(R.string.emoji_theme_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                HorizontalDivider(color = palette.outlineVariant)
            }
            state.emoticons?.let { value ->
                Option(value, R.string.translate_emoticons, enabled) { set(Preference.Emoticons, Setting.Toggle(it)) }
                Text(stringResource(R.string.translate_emoticons_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            state.reactionNames?.let { value ->
                Option(value, R.string.reaction_names, enabled) { set(Preference.ReactionNames, Setting.Toggle(it)) }
                Text(stringResource(R.string.reaction_names_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
            if (state.failed in listOf(Preference.EmojiSet, Preference.ReactionNames, Preference.Emoticons)) state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton(close, enabled = enabled) { Text(stringResource(R.string.close)) } })
}
