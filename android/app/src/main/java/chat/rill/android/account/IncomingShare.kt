package chat.rill.android.account

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.core.content.IntentCompat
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
import chat.rill.android.workspace.document
import chat.rill.core.Upload
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Identity matters: two shares with the same text are independent requests. */
internal class IncomingShare(val text: String? = null, val files: List<Upload> = emptyList(),
                             val loading: Boolean = false, val denied: Boolean = false)

// Read metadata only after checking the whole batch. Never coerce a URI into text or
// use general provider access in place of a read grant from the sharing app.
internal suspend fun Intent.readShare(context: Context): IncomingShare = try {
    val multiple = action == Intent.ACTION_SEND_MULTIPLE
    val clip = clipData
    val count = clip?.itemCount ?: 0
    require(count <= 20 && (multiple || count <= 1))
    val items = List(count) { requireNotNull(clip).getItemAt(it) }
    require(items.none { it.intent != null })
    val streams = when {
        !hasExtra(Intent.EXTRA_STREAM) -> emptyList()
        multiple -> requireNotNull(IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java))
        else -> listOf(requireNotNull(IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)))
    }
    val clipped = items.mapNotNull { it.uri }
    val uris = streams.ifEmpty { clipped }
    // EXTRA_TEXT may be a single caption or a parallel list for SEND_MULTIPLE.
    @Suppress("DEPRECATION") val caption = extras?.get(Intent.EXTRA_TEXT)
    val text = when (caption) {
        null -> items.mapNotNull { it.text }.joinToString("\n")
        is CharSequence -> caption.toString()
        is List<*> -> {
            require(multiple && caption.size == uris.size && caption.all { it == null || it is CharSequence })
            caption.filterNotNull().joinToString("\n")
        }
        else -> throw IllegalArgumentException()
    }
    require(text.length <= 65_536 && '\u0000' !in text)
    if (uris.isEmpty()) {
        require(!multiple && !hasExtra(Intent.EXTRA_STREAM) && type in setOf("text/plain", "text/markdown") && text.isNotBlank())
        IncomingShare(text)
    } else {
        require(uris.size <= 20 && uris.distinct().size == uris.size && clipped == uris && items.size == uris.size)
        require(uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() })
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (flags and read == 0 || uris.any {
                context.checkUriPermission(it, Process.myPid(), Process.myUid(), read) != PackageManager.PERMISSION_GRANTED
            }) throw SecurityException()
        val files = uris.map { uri ->
            currentCoroutineContext().ensureActive()
            context.contentResolver.document(uri)
        }
        IncomingShare(text, files)
    }
} catch (_: IllegalArgumentException) { IncomingShare() }
catch (_: Exception) { currentCoroutineContext().ensureActive(); IncomingShare(denied = true) }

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
            if (share.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (text == null) Text(stringResource(if (share.denied) R.string.upload_access_error else R.string.share_invalid)) else {
                if (share.files.isNotEmpty()) Text(stringResource(R.string.share_files_count, share.files.size), style = type.titleSmall)
                if (text.isNotEmpty()) Text(text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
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
        } }, confirmButton = { TextButton(::cancel) { Text(stringResource(if (text == null && !share.loading) R.string.close else R.string.cancel)) } })
}
