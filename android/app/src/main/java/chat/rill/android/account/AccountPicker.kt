package chat.rill.android.account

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
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.WorkspaceId

@Composable
internal fun ConfirmSignOut(target: AccountLabel?, cancel: () -> Unit, confirm: () -> Unit) {
    val label = stringResource(if (target == null) R.string.leave_demo else R.string.sign_out)
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(label, style = type.titleLarge) },
        text = { Text(if (target == null) stringResource(R.string.confirm_leave_demo)
            else stringResource(R.string.confirm_sign_out, target.email, target.id.origin)) },
        confirmButton = { TextButton(confirm) { Text(label, color = palette.error) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun AccountPicker(session: Session, select: (WorkspaceId) -> Unit, remove: (WorkspaceId) -> Unit,
                           add: () -> Unit, close: () -> Unit) {
    var pending by remember { mutableStateOf<AccountLabel?>(null) }
    pending?.let { target ->
        ConfirmSignOut(target, { pending = null }) { pending = null; remove(target.id) }
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.switch_account), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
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
