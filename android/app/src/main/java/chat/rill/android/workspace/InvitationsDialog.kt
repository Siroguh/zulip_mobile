package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.account.LOCAL_WORKSPACES
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.Instant
import java.time.ZoneId

private val InviteAction.label get() = when (this) {
    InviteAction.Copy -> R.string.copy_link
    InviteAction.Resend -> R.string.resend_invitation
    InviteAction.Revoke -> R.string.revoke_invitation
}

@Composable
internal fun InvitationsDialog(panel: InvitePanel, invitations: Invitations, me: Long, muted: Set<Long>, demo: Boolean) {
    val clipboard = LocalClipboard.current
    val list = rememberLazyListState()
    var query by remember { mutableStateOf("") }
    val review = panel.review
    val link = stringResource(R.string.reusable_invite)
    val rows = remember(panel.items, panel.names, muted, query, link) {
        val search = query.trim()
        panel.items.filter { item ->
            (item.email ?: link).contains(search, true) || item.key.id.toString() == search.removePrefix("#") ||
                item.creator !in muted && panel.names[item.creator]?.contains(search, true) == true
        }
    }
    LaunchedEffect(query) { list.scrollToItem(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { invitations.close() }
    val creation by invitations.creation.state.collectAsStateWithLifecycle()
    creation?.let {
        InviteCreationDialog(it, invitations.creation, demo)
        return
    }
    @Composable fun details(item: Invitation) {
        val creator = when (item.creator) {
            me -> stringResource(R.string.you)
            in muted -> stringResource(R.string.muted_user)
            else -> panel.names[item.creator] ?: "#${item.creator}"
        }
        val role = item.role.label?.let { stringResource(it) } ?: stringResource(R.string.unknown_invite_role)
        val clock = LocalClock.current
        fun date(seconds: Long) = clock.global(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))
        Text(item.email ?: stringResource(R.string.user_identity, link, item.key.id), style = type.titleSmall, color = palette.onSurface)
        Text(stringResource(R.string.invite_role_creator, role, creator), style = type.bodyMedium)
        Text(stringResource(R.string.invite_created, date(item.created)), style = type.bodySmall)
        Text(item.expires?.let { stringResource(R.string.invite_expires, date(it)) } ?: stringResource(R.string.invite_no_expiry), style = type.bodySmall)
        if (review != null) Text(stringResource(if (item.notify) R.string.invite_notify_on else R.string.invite_notify_off, creator), style = type.bodyMedium)
    }
    AlertDialog(onDismissRequest = invitations::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(review?.action?.label ?: R.string.invitations), Modifier.weight(1f), style = type.titleLarge)
            if (review == null && !panel.busy && panel.problem == null)
                Tool(R.drawable.ms_add, stringResource(R.string.new_invitation), invitations.creation::open)
        } },
        text = {
            val focus = LocalFocusManager.current
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (review != null) Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    details(review.item)
                    Text(stringResource(when (review.action) {
                        InviteAction.Copy -> R.string.invite_copy_note
                        InviteAction.Resend -> if (LOCAL_WORKSPACES && demo) R.string.invite_demo_note else R.string.invite_resend_note
                        InviteAction.Revoke -> if (review.item.key.reusable) R.string.invite_revoke_link else R.string.invite_revoke_email
                    }))
                } else {
                    panel.notice?.let {
                        Text(stringResource(when (it) {
                            InviteNotice.Copied -> R.string.url_copied
                            InviteNotice.Resent -> if (LOCAL_WORKSPACES && demo) R.string.invite_demo_resent else R.string.invite_resent
                            InviteNotice.Revoked -> R.string.invite_revoked
                            InviteNotice.Changed -> R.string.invite_changed
                            InviteNotice.Unconfirmed -> R.string.invite_unconfirmed
                        }), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodyMedium)
                    }
                    panel.problem?.let { ProblemText(it) }
                    LazyColumn(state = list) {
                        item {
                            Field(query, { query = it }, stringResource(R.string.invite_search), icon = R.drawable.ms_search) {
                                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                            }
                        }
                        if (rows.isEmpty() && !panel.busy && panel.problem == null) item {
                            Text(stringResource(if (query.isBlank()) R.string.no_invitations else R.string.no_matches), Modifier.padding(vertical = 14.dp))
                        }
                        items(rows, key = { "${it.key.reusable}:${it.key.id}" }) { item ->
                            Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                details(item)
                                FlowRow {
                                    val primary = if (item.key.reusable) InviteAction.Copy else InviteAction.Resend
                                    for (action in listOf(primary, InviteAction.Revoke)) TextButton({
                                        focus.clearFocus()
                                        invitations.review(item, action)
                                    }, enabled = !panel.busy) { Text(stringResource(action.label)) }
                                }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        }, confirmButton = {
            if (review == null) TextButton(invitations::back) { Text(stringResource(R.string.close)) }
            else TextButton({ invitations.confirm { clipboard.copySensitive(it) } }, enabled = !panel.busy) {
                Text(stringResource(review.action.label), color = if (review.action == InviteAction.Revoke) palette.error else LocalContentColor.current)
            }
        }, dismissButton = {
            if (review == null) TextButton(invitations::open, enabled = !panel.busy) { Text(stringResource(R.string.refresh)) }
            else TextButton(invitations::back, enabled = !panel.saving) { Text(stringResource(R.string.cancel)) }
        })
}
