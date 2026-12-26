package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val LocalMutedUsers = compositionLocalOf { emptySet<Long>() }

@Composable
internal fun Conversation.displayTitle(labelBots: Boolean = true): String {
    if (this !is Conversation.Direct) return title.ifEmpty { LocalEmptyTopic.current }
    val ids = LocalMutedUsers.current
    val hidden = stringResource(R.string.muted_user)
    return people.map { person ->
        if (person.id in ids) return@map hidden
        val name = person.displayName()
        if (labelBots && person.accountKind() == AccountKind.Bot) stringResource(R.string.bot_label, name) else name
    }.joinToString()
}

/** One-to-one DMs already identify the bot in the status line. */
@Composable
internal fun Conversation.titleWithStatus() = displayTitle(labelBots = this is Conversation.Direct && people.size > 1)

@Composable
internal fun MuteDialog(panel: MutePanel, ids: Set<Long>, mutes: UserMutes) {
    val person = panel.target
    val action = if (panel.mute) R.string.mute_user else R.string.unmute_user
    AlertDialog(onDismissRequest = mutes::back, containerColor = palette.surface,
        title = { Text(stringResource(if (person == null) R.string.muted_users else action), style = type.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            if (person != null) Text(stringResource(if (panel.mute) R.string.confirm_mute_user else R.string.confirm_unmute_user, person.name))
            else if (!panel.busy) {
                if (ids.isEmpty()) Text(stringResource(R.string.no_muted_users))
                else LazyColumn {
                    items(ids.map { panel.directory?.get(it) ?: Person(it, "#$it") }.sortedBy { it.name.lowercase() }, key = Person::id) { user ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(user.name, Modifier.weight(1f))
                            TextButton({ mutes.ask(user) }) { Text(stringResource(R.string.unmute_user)) }
                        }
                    }
                }
            }
        } }, confirmButton = {
            if (person != null) TextButton(mutes::confirm, enabled = !panel.busy) { Text(stringResource(action)) }
            else TextButton(mutes::back) { Text(stringResource(R.string.close)) }
        }, dismissButton = {
            if (person != null) TextButton(mutes::back, enabled = !panel.busy) { Text(stringResource(R.string.cancel)) }
        })
}
