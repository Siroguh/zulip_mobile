package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun MentionSuggestions(groups: UserGroups, query: MentionQuery, me: Long, channel: Boolean,
                                dismiss: () -> Unit, change: (Selection) -> Unit) {
    val state by groups.state.collectAsStateWithLifecycle()
    val hidden = LocalMutedUsers.current
    LaunchedEffect(groups, state.path, state.profile) {
        groups.suggest()
    }
    val matches = remember(state.directory, state.mentionAliases, query, me, hidden, channel) {
        val aliases = state.mentionAliases
        if (aliases == null) emptyList() else state.directory?.let { query.matches(it, me, hidden, channel, aliases) }.orEmpty()
    }
    if (matches.isEmpty() && !state.loading && query.query.contains(' ')) return
    BackHandler(onBack = dismiss)
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.mentions), Modifier.weight(1f), style = type.titleSmall)
        FilterChip(selected = query.silent, onClick = { change(query.toggle()) },
            label = { Text(stringResource(R.string.silent_mention)) })
        Tool(R.drawable.ms_close, stringResource(R.string.close), dismiss)
    }
    if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (state.problem != null && matches.isEmpty()) Row(Modifier.padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ProblemText(state.problem!!, Modifier.weight(1f))
        TextButton(groups::load) { Text(stringResource(R.string.retry)) }
    } else if (matches.isEmpty()) Text(stringResource(R.string.no_mentions), Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = type.bodySmall)
    else key(query.query) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 154.dp)) {
            items(matches, key = { "${it.kind}:${it.id}" }) { mention ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { change(query.complete(mention)) }
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        val person = mention.id?.takeIf { mention.kind == MentionKind.Person }?.let { Person(it, mention.name) }
                        Text(person?.displayName() ?: mention.name, style = type.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        mention.matchedAlias?.let { Text(it, style = type.bodySmall, color = palette.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    val label = when (mention.kind) {
                        MentionKind.Person -> "#${mention.id}"
                        MentionKind.Group -> stringResource(R.string.mention_group)
                        MentionKind.Topic -> stringResource(R.string.mention_topic)
                        MentionKind.Channel -> stringResource(R.string.mention_channel)
                    }
                    Text(label, style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
        }
    }
}
