package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun AudienceNotice(store: WorkspaceStore, state: Workspace, chat: Conversation, text: String, visible: Boolean = true) {
    if (chat is Conversation.Direct) {
        GuestNotice(chat, store.client.me.id)
        return
    }
    val level = LocalSavedFeatures.current.level
    val query = remember(chat, text, state.permissionVersion, state.mutedUsers, state.mutesLoaded, state.subscriptions, level) {
        state.audienceQuery(chat, text, store.client.webOrigin, level)
    } ?: return
    val audience = store.audience
    DisposableEffect(audience, query) {
        audience.show(query)
        onDispose { audience.show(null) }
    }
    // Observe the result even on the first frame, before DisposableEffect installs the query.
    val hints = audience.state.collectAsStateWithLifecycle().value
    var dismissed by remember(query) { mutableStateOf(false) }
    var expanded by remember(query) { mutableStateOf(false) }
    if (!visible || dismissed || !audience.current(query) || hints.count == 0 && hints.problem == null && !hints.expired) return
    val channel = query.chat.channel.name
    val summary = when {
        hints.count > 1 -> stringResource(R.string.audience_multiple, hints.count)
        hints.people.isNotEmpty() -> stringResource(R.string.audience_person, hints.people.first().displayName(), channel)
        hints.groups.isNotEmpty() -> stringResource(R.string.audience_group, hints.groups.first(), channel)
        hints.privateLinks.isNotEmpty() -> stringResource(R.string.audience_private, hints.privateLinks.first().name)
        hints.expired -> stringResource(R.string.subscription_changed)
        else -> stringResource(R.string.audience_failed)
    }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(summary, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodySmall,
            color = palette.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        TextButton({ expanded = true }) { Text(stringResource(R.string.audience_review)) }
        Tool(R.drawable.ms_close, stringResource(R.string.dismiss_audience)) { dismissed = true }
    }
    if (!expanded) return
    val person = hints.review
    val info = hints.addition
    if (person != null && info != null) {
        SubscriberReview(person, info, true, query.canNotify, !hints.saving, { audience.review(null) }, confirm = audience::confirm)
        return
    }
    AlertDialog(onDismissRequest = { expanded = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.audience_title), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(destinationLabel(chat), style = type.titleSmall)
            if (hints.expired) Text(stringResource(R.string.subscription_changed), style = type.bodySmall)
            if (hints.problem != null) {
                ProblemText(requireNotNull(hints.problem))
                TextButton(audience::refresh) { Text(stringResource(R.string.retry)) }
            }
            if (hints.people.isNotEmpty() || hints.groups.isNotEmpty()) Text(stringResource(R.string.audience_unsubscribed), style = type.bodySmall)
            hints.people.forEach { user ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.user_identity, user.displayName(), user.id), Modifier.weight(1f), style = type.bodyMedium)
                    if (info != null) TextButton({ audience.review(user) }) { Text(stringResource(R.string.add_subscriber)) }
                }
            }
            hints.groups.forEach { Text(stringResource(R.string.audience_group, it, channel), style = type.bodyMedium) }
            hints.privateLinks.forEach { Text(stringResource(R.string.audience_private_detail, it.name), style = type.bodyMedium) }
        } }, confirmButton = { TextButton({ expanded = false }) { Text(stringResource(R.string.done)) } })
}
