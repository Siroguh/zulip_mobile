package chat.zurill.android.account

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ConfirmSignOut(target: AccountLabel?, cancel: () -> Unit, confirm: () -> Unit) {
    if (!LOCAL_WORKSPACES && target == null) return
    val label = stringResource(if (LOCAL_WORKSPACES && target == null) R.string.leave_demo else R.string.sign_out)
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(label, style = type.titleLarge) },
        text = { Text(if (LOCAL_WORKSPACES && target == null) stringResource(R.string.confirm_leave_demo)
            else stringResource(R.string.confirm_sign_out, requireNotNull(target).email, target.id.origin)) },
        confirmButton = { TextButton(confirm) { Text(label, color = palette.error) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun AccountPicker(session: Session, counts: Map<WorkspaceId, AccountCount>, refresh: () -> Unit,
                           select: (WorkspaceId) -> Unit, remove: (WorkspaceId) -> Unit,
                           add: () -> Unit, close: () -> Unit) {
    var pending by remember { mutableStateOf<AccountLabel?>(null) }
    pending?.let { target ->
        ConfirmSignOut(target, { pending = null }) { pending = null; remove(target.id) }
        return
    }
    val active = session.workspace?.let { store ->
        val state by store.state.collectAsStateWithLifecycle()
        val disconnected by store.disconnected.collectAsStateWithLifecycle()
        val total = remember(state.unreads, state.subscriptions, state.policies, state.mutedUsers) {
            state.inbox(store.client.me)?.let { UnreadTotal(it.total, it.incomplete) }
        }
        AccountCount(total, failed = disconnected)
    }
    val checking = counts.values.any { it.loading }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.switch_account), Modifier.weight(1f), style = type.titleLarge)
            if (session.workspace != null && session.accounts.size > 1 && !checking && !session.busy)
                Tool(R.drawable.ms_refresh, stringResource(R.string.refresh_other_accounts), refresh)
        } },
        text = { Column(Modifier.fillMaxWidth()) {
            if (session.busy || checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            session.problem?.let { ProblemText(it) }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                session.accounts.forEachIndexed { index, account ->
                    if (index > 0) HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).then(if (index == 0) Modifier else Modifier.clickable(!session.busy) {
                            select(account.id)
                        }).heightIn(min = 60.dp).padding(vertical = 10.dp)) {
                            Text(account.id.origin.removePrefix("https://"), style = type.titleSmall, color = palette.onSurface)
                            Text(account.email, style = type.bodyMedium)
                            if (index == 0) Text(stringResource(R.string.current_account), style = type.labelSmall)
                            if (session.workspace != null) CountLabel(if (index == 0) active else counts[account.id])
                        }
                        if (index != 0 && !session.busy) Tool(R.drawable.ms_close,
                            stringResource(R.string.sign_out_account, account.email, account.id.origin)) { pending = account }
                    }
                }
            }
        } }, confirmButton = {
            if (session.workspace != null) TextButton(add, enabled = !session.busy) { Text(stringResource(R.string.add_account)) }
        }, dismissButton = { TextButton(close, enabled = !session.busy) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun CountLabel(value: AccountCount?) {
    val total = value?.total
    val text = when {
        total == null && value?.loading == true -> stringResource(R.string.checking_unreads)
        total == null -> stringResource(R.string.count_unavailable)
        else -> {
            val count = stringResource(if (total.incomplete) R.string.partial_account_unread else R.string.unread_count, total.count)
            if (value.failed) stringResource(R.string.last_account_unread, count) else count
        }
    }
    Text(text, style = type.labelMedium, color = if (total != null && total.count > 0 && !value.failed)
        palette.onSurface else palette.onSurfaceVariant)
}
