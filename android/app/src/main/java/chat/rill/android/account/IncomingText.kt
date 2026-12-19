package chat.rill.android.account

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*

/** Identity matters: two shares with the same text are independent requests. */
internal class IncomingText(val text: String?)

// Only accept literal text. Never coerce a URI, open a provider, or dispatch a nested intent.
internal fun Intent.sharedText(): String? = try {
    val clip = clipData
    val item = if (clip?.itemCount == 1) clip.getItemAt(0) else null
    if (type !in setOf("text/plain", "text/markdown") || hasExtra(Intent.EXTRA_STREAM) ||
        clip != null && (item == null || item.uri != null || item.intent != null)) null
    else (getCharSequenceExtra(Intent.EXTRA_TEXT) ?: item?.text)?.toString()?.takeIf {
        it.isNotBlank() && it.length <= 65_536 && '\u0000' !in it
    }
} catch (_: RuntimeException) { null }

@Composable
internal fun ShareAccount(session: Session, model: SessionModel) {
    val pending by model.incoming.collectAsStateWithLifecycle()
    val share = pending ?: return
    val text = share.text
    if (text != null && (session.workspace == null || session.adding || session.choosing)) return
    fun cancel() = model.dismiss(share)
    AlertDialog(onDismissRequest = ::cancel, containerColor = palette.surface,
        title = { Text(stringResource(R.string.share_to_rill), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (text == null) Text(stringResource(R.string.share_invalid)) else {
                Text(text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.share_choose_account), style = type.bodySmall, color = palette.onSurfaceVariant)
                if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                session.problem?.let { ProblemText(it) }
                val accounts = if (session.demo) listOf(null) else session.accounts
                for (account in accounts) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().clickable(!session.busy) { model.shareTo(share, account) }
                        .heightIn(min = 56.dp).padding(vertical = 8.dp)) {
                        Text(account?.id?.origin?.removePrefix("https://") ?: session.workspace?.client?.organization.orEmpty(), style = type.titleSmall)
                        Text(account?.email ?: session.workspace?.client?.me?.name.orEmpty(), style = type.bodyMedium)
                    }
                }
            }
        } }, confirmButton = { TextButton(::cancel) { Text(stringResource(if (text == null) R.string.close else R.string.cancel)) } })
}
